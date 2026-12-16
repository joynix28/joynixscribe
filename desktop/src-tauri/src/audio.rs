//! Capture micro (cpal) : Windows WASAPI, Linux ALSA/PipeWire-alsa.
//!
//! Choix importants, appris des retours utilisateurs :
//! - configuration **par défaut** du périphérique (imposer 16 kHz fait
//!   refuser beaucoup de pilotes Windows) ; les fournisseurs acceptent le
//!   WAV à la fréquence native ;
//! - formats f32 / i16 / u16 gérés (WASAPI n'est pas toujours en f32) ;
//! - le flux cpal n'est pas `Send` sous Windows : il vit dans un thread
//!   dédié et les erreurs d'ouverture remontent de façon synchrone, pour
//!   que l'interface affiche tout de suite un message utile ;
//! - le premier accès micro sous Windows déclenche la demande système
//!   d'autorisation. Si elle est refusée, l'erreur le dit et l'interface
//!   propose d'ouvrir les réglages de confidentialité.

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use serde::Serialize;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex};
use std::time::Duration;

#[derive(Clone, Serialize)]
pub struct MicDevice {
    pub name: String,
    pub is_default: bool,
}

/// Liste les micros d'entrée. Ne démarre aucune capture (donc ne déclenche
/// pas la demande d'autorisation Windows : c'est le test micro qui le fait).
pub fn list_devices() -> Vec<MicDevice> {
    let host = cpal::default_host();
    let default_name = host
        .default_input_device()
        .and_then(|d| d.name().ok())
        .unwrap_or_default();
    let mut out: Vec<MicDevice> = Vec::new();
    if let Ok(devices) = host.input_devices() {
        for device in devices {
            if let Ok(name) = device.name() {
                if !out.iter().any(|d: &MicDevice| d.name == name) {
                    out.push(MicDevice {
                        is_default: name == default_name,
                        name,
                    });
                }
            }
        }
    }
    out
}

fn pick_device(wanted: &str) -> Result<cpal::Device, String> {
    let host = cpal::default_host();
    if !wanted.trim().is_empty() {
        if let Ok(devices) = host.input_devices() {
            for device in devices {
                if device.name().map(|n| n == wanted).unwrap_or(false) {
                    return Ok(device);
                }
            }
        }
        // Micro choisi débranché depuis : repli sur le défaut plutôt que
        // de bloquer la dictée. L'interface peut le signaler via la liste.
    }
    host.default_input_device().ok_or_else(|| {
        "Aucun microphone détecté. Branche un micro (ou active celui de \
         l'ordinateur), puis réessaie."
            .to_string()
    })
}

/// Traduit une erreur cpal en message humain avec l'action à faire.
fn human_error(context: &str, err: &dyn std::fmt::Display) -> String {
    let raw = err.to_string();
    let lower = raw.to_lowercase();
    if lower.contains("access")
        || lower.contains("denied")
        || lower.contains("permission")
        || lower.contains("0x80070005")
    {
        return format!(
            "Accès au micro refusé par le système. Autorise JoynixScribe dans \
             les réglages de confidentialité du micro, puis réessaie. ({raw})"
        );
    }
    if lower.contains("not available") || lower.contains("no device") || lower.contains("invalid device") {
        return format!(
            "Micro introuvable ou déjà utilisé par une autre application. \
             Ferme l'application qui l'utilise, ou choisis un autre micro. ({raw})"
        );
    }
    format!("{context} : {raw}")
}

pub struct Capture {
    samples: Arc<Mutex<Vec<f32>>>,
    rate: Arc<AtomicU32>,
    level: Arc<AtomicU32>,
    stop: Arc<AtomicBool>,
    running: Arc<AtomicBool>,
    committed: Arc<Mutex<usize>>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl Default for Capture {
    fn default() -> Self {
        Self::new()
    }
}

impl Capture {
    pub fn new() -> Self {
        Self {
            samples: Arc::new(Mutex::new(Vec::new())),
            rate: Arc::new(AtomicU32::new(16_000)),
            level: Arc::new(AtomicU32::new(0f32.to_bits())),
            stop: Arc::new(AtomicBool::new(false)),
            running: Arc::new(AtomicBool::new(false)),
            committed: Arc::new(Mutex::new(0)),
            thread: None,
        }
    }

    pub fn is_running(&self) -> bool {
        self.running.load(Ordering::Relaxed)
    }

    /// Niveau RMS instantané (0.0 → ~1.0) : waveform et jauge de test.
    pub fn level(&self) -> f32 {
        f32::from_bits(self.level.load(Ordering::Relaxed))
    }

    pub fn sample_rate(&self) -> u32 {
        self.rate.load(Ordering::Relaxed).max(8_000)
    }

    pub fn duration_secs(&self) -> f32 {
        let rate = self.rate.load(Ordering::Relaxed).max(1) as f32;
        self.samples
            .lock()
            .map(|s| s.len() as f32 / rate)
            .unwrap_or(0.0)
    }

    /// Démarre la capture sur le micro nommé (vide = défaut système).
    /// Erreur synchrone si le micro refuse : l'appelant l'affiche telle
    /// quelle, elle est déjà rédigée pour l'utilisateur.
    pub fn start(&mut self, device_name: &str) -> Result<(), String> {
        self.shutdown();
        if let Ok(mut s) = self.samples.lock() {
            s.clear();
        }
        if let Ok(mut c) = self.committed.lock() {
            *c = 0;
        }
        self.stop.store(false, Ordering::SeqCst);
        self.running.store(false, Ordering::SeqCst);
        self.level.store(0f32.to_bits(), Ordering::Relaxed);

        let samples = self.samples.clone();
        let rate = self.rate.clone();
        let level = self.level.clone();
        let stop = self.stop.clone();
        let running = self.running.clone();
        let wanted = device_name.to_string();
        let (tx, rx) = mpsc::channel::<Result<(), String>>();

        let handle = std::thread::Builder::new()
            .name("joynixscribe-capture".into())
            .spawn(move || match build_stream(&wanted, samples, level) {
                Ok((stream, device_rate)) => {
                    if let Err(e) = stream.play() {
                        let _ = tx.send(Err(human_error("Impossible de démarrer le micro", &e)));
                        return;
                    }
                    rate.store(device_rate, Ordering::Relaxed);
                    running.store(true, Ordering::SeqCst);
                    let _ = tx.send(Ok(()));
                    while !stop.load(Ordering::SeqCst) {
                        std::thread::sleep(Duration::from_millis(25));
                    }
                    running.store(false, Ordering::SeqCst);
                    drop(stream);
                }
                Err(e) => {
                    let _ = tx.send(Err(e));
                }
            })
            .map_err(|e| format!("Impossible de créer le thread audio : {e}"))?;

        match rx.recv_timeout(Duration::from_secs(8)) {
            Ok(Ok(())) => {
                self.thread = Some(handle);
                Ok(())
            }
            Ok(Err(e)) => {
                let _ = handle.join();
                Err(e)
            }
            Err(_) => {
                self.stop.store(true, Ordering::SeqCst);
                let _ = handle.join();
                Err("Le micro n'a pas répondu. Si Windows affiche une demande \
                     d'autorisation, accepte-la ; sinon vérifie les réglages \
                     de confidentialité du micro."
                    .into())
            }
        }
    }

    /// Arrête et renvoie les échantillons mono capturés.
    pub fn stop(&mut self) -> Vec<f32> {
        self.shutdown();
        self.samples.lock().map(|s| s.clone()).unwrap_or_default()
    }

    pub fn cancel(&mut self) {
        self.shutdown();
        if let Ok(mut s) = self.samples.lock() {
            s.clear();
        }
    }

    fn shutdown(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(h) = self.thread.take() {
            let _ = h.join();
        }
        self.running.store(false, Ordering::SeqCst);
        self.level.store(0f32.to_bits(), Ordering::Relaxed);
    }

    /// Audio non encore transcrit (streaming), SANS le marquer : l'appelant
    /// appelle `commit(end)` après une transcription réussie, donc un échec
    /// réseau ne perd aucun mot. `overlap_secs` retient la fin du segment
    /// (un mot peut être en cours d'articulation).
    pub fn snapshot(&self, overlap_secs: f32) -> (Vec<f32>, f32, usize) {
        let rate = self.rate.load(Ordering::Relaxed).max(1) as usize;
        let overlap = (rate as f32 * overlap_secs.clamp(0.0, 2.0)) as usize;
        let samples = match self.samples.lock() {
            Ok(s) => s,
            Err(_) => return (Vec::new(), 0.0, 0),
        };
        let committed = self.committed.lock().map(|c| *c).unwrap_or(0);
        let start = committed.min(samples.len());
        let end = samples.len().saturating_sub(overlap);
        if end <= start {
            return (Vec::new(), 0.0, committed);
        }
        let chunk = samples[start..end].to_vec();
        let level = rms(&chunk);
        (chunk, level, end)
    }

    pub fn committed(&self) -> usize {
        self.committed.lock().map(|c| *c).unwrap_or(0)
    }

    pub fn commit(&self, up_to: usize) {
        if let Ok(mut c) = self.committed.lock() {
            if up_to > *c {
                *c = up_to;
            }
        }
    }
}

pub fn rms(samples: &[f32]) -> f32 {
    if samples.is_empty() {
        return 0.0;
    }
    let sum: f64 = samples.iter().map(|v| (*v as f64) * (*v as f64)).sum();
    (sum / samples.len() as f64).sqrt() as f32
}

#[derive(Clone)]
struct Sink {
    samples: Arc<Mutex<Vec<f32>>>,
    level: Arc<AtomicU32>,
    channels: usize,
}

impl Sink {
    fn push<I: Iterator<Item = f32>>(&self, it: I) {
        let ch = self.channels.max(1);
        let mut mono: Vec<f32> = Vec::with_capacity(1024);
        let mut acc = 0f32;
        let mut n = 0usize;
        let mut sum_sq = 0f64;
        let mut count = 0usize;
        for v in it {
            acc += v;
            n += 1;
            sum_sq += (v as f64) * (v as f64);
            count += 1;
            if n == ch {
                mono.push(acc / ch as f32);
                acc = 0.0;
                n = 0;
            }
        }
        if let Ok(mut s) = self.samples.lock() {
            s.extend_from_slice(&mono);
        }
        let level = if count > 0 {
            (sum_sq / count as f64).sqrt() as f32
        } else {
            0.0
        };
        self.level.store(level.to_bits(), Ordering::Relaxed);
    }
}

fn build_stream(
    device_name: &str,
    samples: Arc<Mutex<Vec<f32>>>,
    level: Arc<AtomicU32>,
) -> Result<(cpal::Stream, u32), String> {
    let device = pick_device(device_name)?;
    let supported = device
        .default_input_config()
        .map_err(|e| human_error("Configuration du micro illisible", &e))?;
    let sample_format = supported.sample_format();
    let config: cpal::StreamConfig = supported.into();
    let device_rate = config.sample_rate.0;
    let channels = config.channels as usize;
    let sink = Sink {
        samples,
        level,
        channels,
    };
    let on_error = |e: cpal::StreamError| eprintln!("[audio] {e}");

    let stream = match sample_format {
        cpal::SampleFormat::F32 => {
            let sink = sink.clone();
            device.build_input_stream(
                &config,
                move |data: &[f32], _| sink.push(data.iter().copied()),
                on_error,
                None,
            )
        }
        cpal::SampleFormat::I16 => {
            let sink = sink.clone();
            device.build_input_stream(
                &config,
                move |data: &[i16], _| sink.push(data.iter().map(|v| *v as f32 / 32768.0)),
                on_error,
                None,
            )
        }
        cpal::SampleFormat::U16 => {
            let sink = sink.clone();
            device.build_input_stream(
                &config,
                move |data: &[u16], _| {
                    sink.push(data.iter().map(|v| (*v as f32 - 32768.0) / 32768.0))
                },
                on_error,
                None,
            )
        }
        other => {
            return Err(format!(
                "Format audio non pris en charge ({other:?}). Choisis un autre \
                 micro dans les réglages."
            ))
        }
    }
    .map_err(|e| {
        human_error(
            &format!("Le micro refuse la configuration ({device_rate} Hz, {channels} canaux)"),
            &e,
        )
    })?;

    Ok((stream, device_rate))
}

/// Encode en WAV PCM 16 bits mono, le format accepté par tous les
/// fournisseurs.
pub fn encode_wav(samples: &[f32], rate: u32) -> Vec<u8> {
    let mut cursor = std::io::Cursor::new(Vec::new());
    let spec = hound::WavSpec {
        channels: 1,
        sample_rate: rate.max(8_000),
        bits_per_sample: 16,
        sample_format: hound::SampleFormat::Int,
    };
    let Ok(mut writer) = hound::WavWriter::new(&mut cursor, spec) else {
        return Vec::new();
    };
    for &s in samples {
        let v = (s.clamp(-1.0, 1.0) * 32767.0) as i16;
        let _ = writer.write_sample(v);
    }
    let _ = writer.finalize();
    cursor.into_inner()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rms_silence_et_signal() {
        assert_eq!(rms(&[]), 0.0);
        assert_eq!(rms(&[0.0, 0.0]), 0.0);
        assert!((rms(&[0.5, -0.5]) - 0.5).abs() < 1e-6);
    }

    #[test]
    fn wav_entete_valide() {
        let wav = encode_wav(&[0.0, 0.5, -0.5, 1.0], 16_000);
        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(&wav[8..12], b"WAVE");
        assert_eq!(wav.len(), 44 + 4 * 2);
    }

    #[test]
    fn erreur_acces_refuse_traduite() {
        let msg = human_error("Micro", &"Access is denied. (0x80070005)");
        assert!(msg.contains("refusé"));
        assert!(msg.contains("confidentialité"));
    }
}
