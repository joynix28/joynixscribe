#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

//! JoynixScribe desktop (Windows + Linux) — Tauri v2.
//!
//! Deux fenêtres :
//! - `main`   : l'application complète, elle pilote la dictée (micro,
//!   transcription par segments, historique, réglages) ;
//! - `bubble` : la bulle flottante façon Android (transparente, toujours
//!   au-dessus, déplaçable). Elle ne dicte pas elle-même : elle envoie des
//!   commandes (`bubble_toggle_dictation`, …) et reçoit l'état via
//!   l'événement `dictation-state` émis par la fenêtre principale à travers
//!   la commande `dictation_state`. Un seul moteur de dictée, deux vues.

mod audio;
mod providers;
mod store;

use audio::{encode_wav, Capture};
use providers::{Settings, Transcription};
use serde::Serialize;
use std::sync::atomic::{AtomicBool, AtomicIsize, AtomicU64, Ordering};
use std::sync::Mutex;
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{Emitter, LogicalSize, Manager, PhysicalPosition, State};
use tauri_plugin_global_shortcut::{Code, GlobalShortcutExt, Modifiers, Shortcut, ShortcutState};

struct AppState {
    capture: Mutex<Capture>,
    settings: Mutex<Settings>,
}

static HOTKEY_OK: AtomicBool = AtomicBool::new(false);
/// Dernière fenêtre d'une autre application au premier plan : sert à réinsérer
/// le texte là où l'utilisateur travaillait, pas dans JoynixScribe (Windows).
#[allow(dead_code)] // Windows uniquement
static LAST_FOREIGN_WINDOW: AtomicIsize = AtomicIsize::new(0);
/// La bulle est-elle déployée en panneau ? (évite de mémoriser la position
/// du panneau à la place de celle du cercle)
static BUBBLE_EXPANDED: AtomicBool = AtomicBool::new(false);
/// Génération du dernier déplacement de la bulle (sauvegarde différée).
static BUBBLE_MOVE_GEN: AtomicU64 = AtomicU64::new(0);

const BUBBLE_COLLAPSED: (f64, f64) = (84.0, 84.0);
const BUBBLE_EXPANDED_SIZE: (f64, f64) = (348.0, 330.0);

#[cfg(target_os = "windows")]
fn track_foreground_window() {
    use windows_sys::Win32::System::Threading::GetCurrentProcessId;
    use windows_sys::Win32::UI::WindowsAndMessaging::{GetForegroundWindow, GetWindowThreadProcessId};

    std::thread::spawn(|| loop {
        unsafe {
            let hwnd = GetForegroundWindow();
            if !hwnd.is_null() {
                let mut pid: u32 = 0;
                GetWindowThreadProcessId(hwnd, &mut pid);
                if pid != GetCurrentProcessId() {
                    LAST_FOREIGN_WINDOW.store(hwnd as isize, Ordering::Relaxed);
                }
            }
        }
        std::thread::sleep(std::time::Duration::from_millis(350));
    });
}

#[cfg(not(target_os = "windows"))]
fn track_foreground_window() {}

fn focus_previous_window() {
    #[cfg(target_os = "windows")]
    {
        use windows_sys::Win32::UI::WindowsAndMessaging::{IsWindow, SetForegroundWindow};
        let raw = LAST_FOREIGN_WINDOW.load(Ordering::Relaxed);
        if raw != 0 {
            let hwnd = raw as *mut core::ffi::c_void;
            unsafe {
                if IsWindow(hwnd) != 0 {
                    SetForegroundWindow(hwnd);
                    std::thread::sleep(std::time::Duration::from_millis(180));
                }
            }
        }
    }
    // Linux : pas d'équivalent fiable (Wayland interdit de voler le focus).
    // La bulle est non-focusable et le raccourci ne montre pas la fenêtre
    // principale quand la bulle est active, donc le focus reste là où
    // l'utilisateur travaillait : c'est ce qui rend l'insertion possible.
}

/// Type de session graphique, pour adapter insertion et messages d'aide.
#[allow(unreachable_code)] // chaque plateforme retourne dans son bloc cfg
fn session_type() -> &'static str {
    #[cfg(target_os = "windows")]
    {
        return "windows";
    }
    #[cfg(target_os = "linux")]
    {
        return if std::env::var_os("WAYLAND_DISPLAY").is_some() {
            "wayland"
        } else if std::env::var_os("DISPLAY").is_some() {
            "x11"
        } else {
            "linux"
        };
    }
    #[cfg(not(any(target_os = "windows", target_os = "linux")))]
    {
        return std::env::consts::OS;
    }
    ""
}

#[derive(Serialize)]
struct MicInfo {
    has_mic: bool,
    devices: Vec<String>,
    platform: String,
    /// "windows" | "wayland" | "x11" | "linux" — pilote les notes d'aide UI.
    session: String,
    hotkey_ok: bool,
}

#[derive(Serialize)]
struct RecordStatus {
    level: f32,
    seconds: f32,
    running: bool,
}

#[derive(Serialize)]
struct Snapshot {
    wav_b64: String,
    rms: f32,
    seconds: f32,
    /// Position de fin du segment : à passer à `record_commit` une fois la
    /// transcription réussie (sinon l'audio reste à transcrire).
    end: usize,
}

#[derive(Serialize)]
struct TranscribeResult {
    text: String,
    provider: String,
    model: String,
    latency_ms: u64,
    fallback: bool,
    history: Vec<store::HistoryEntry>,
    used_today: u32,
    daily_limit: u32,
}

#[derive(Serialize)]
struct HistoryResult {
    history: Vec<store::HistoryEntry>,
    used_today: u32,
    daily_limit: u32,
}

#[derive(Serialize)]
struct Stopped {
    wav_b64: String,
    seconds: f32,
    total_seconds: f32,
}

/// Résultat d'une insertion de texte : la méthode réellement utilisée, pour
/// que l'interface dise la vérité (tapé / copié faute de mieux).
#[derive(Serialize)]
struct InsertResult {
    /// "typed" (clavier synthétique) ou "clipboard" (repli presse-papiers).
    method: String,
    message: String,
}

fn normalize(settings: &mut Settings) {
    let today = store::today();
    if settings.usage_day != today {
        settings.usage_day = today;
        settings.used_today = 0;
    }
    if settings.provider.is_empty() {
        settings.provider = "Gemini".into();
    }
    providers::migrate_gemini_model(settings);
}

#[tauri::command]
fn mic_info() -> MicInfo {
    use cpal::traits::{DeviceTrait, HostTrait};
    let host = cpal::default_host();
    let has_mic = host.default_input_device().is_some();
    let devices = host
        .input_devices()
        .map(|it| it.filter_map(|d| d.name().ok()).collect())
        .unwrap_or_default();
    MicInfo {
        has_mic,
        devices,
        platform: std::env::consts::OS.to_string(),
        session: session_type().to_string(),
        hotkey_ok: HOTKEY_OK.load(Ordering::Relaxed),
    }
}

#[tauri::command]
fn record_start(state: State<AppState>) -> Result<(), String> {
    let mut settings = state.settings.lock().map_err(|e| e.to_string())?.clone();
    normalize(&mut settings);
    if settings.daily_limit > 0 && settings.used_today >= settings.daily_limit {
        return Err(format!(
            "Limite journalière atteinte ({} dictées). Modifie la limite dans les réglages.",
            settings.daily_limit
        ));
    }
    let mut capture = state.capture.lock().map_err(|e| e.to_string())?;
    capture.start()
}

#[tauri::command]
fn record_status(state: State<AppState>) -> RecordStatus {
    let capture = match state.capture.lock() {
        Ok(c) => c,
        Err(_) => return RecordStatus { level: 0.0, seconds: 0.0, running: false },
    };
    RecordStatus {
        level: capture.level(),
        seconds: capture.duration_secs(),
        running: capture.is_running(),
    }
}

#[tauri::command]
fn record_stop(state: State<AppState>) -> Result<Stopped, String> {
    use base64::Engine;
    let mut capture = state.capture.lock().map_err(|e| e.to_string())?;
    let rate = capture.sample_rate();
    let committed = capture.committed();
    let samples = capture.stop();
    // Trop court seulement si rien n'a déjà été transcrit en streaming :
    // sinon la queue (même brève) complète les segments déjà obtenus.
    if committed == 0 && samples.len() < (rate as usize / 5) {
        return Err("Enregistrement trop court : parle au moins une seconde.".into());
    }
    let total_seconds = samples.len() as f32 / rate as f32;
    // En streaming, l'audio déjà transcrit ne doit pas être renvoyé une 2e fois.
    let tail = samples.get(committed.min(samples.len())..).unwrap_or(&[]);
    let wav = encode_wav(tail, rate);
    Ok(Stopped {
        wav_b64: base64::engine::general_purpose::STANDARD.encode(&wav),
        seconds: tail.len() as f32 / rate as f32,
        total_seconds,
    })
}

#[tauri::command]
fn record_cancel(state: State<AppState>) -> Result<(), String> {
    let mut capture = state.capture.lock().map_err(|e| e.to_string())?;
    let _ = capture.stop();
    Ok(())
}

/// Audio non encore transcrit (streaming par segments). `overlap_secs` est la
/// retenue en fin de segment (on ne transcrit pas les derniers instants, un
/// mot peut être en cours) : ~0,25 s en régime normal, moins quand une pause
/// nette a été détectée côté interface.
#[tauri::command]
fn record_snapshot(state: State<AppState>, overlap_secs: Option<f32>) -> Result<Snapshot, String> {
    use base64::Engine;
    let capture = state.capture.lock().map_err(|e| e.to_string())?;
    let rate = capture.sample_rate();
    let (samples, level, end) = capture.snapshot(overlap_secs.unwrap_or(0.25).clamp(0.0, 1.0));
    if samples.len() < (rate as usize / 2) {
        return Ok(Snapshot { wav_b64: String::new(), rms: level, seconds: 0.0, end });
    }
    let seconds = samples.len() as f32 / rate as f32;
    let wav = encode_wav(&samples, rate);
    Ok(Snapshot {
        wav_b64: base64::engine::general_purpose::STANDARD.encode(&wav),
        rms: level,
        seconds,
        end,
    })
}

/// Marque un segment comme transcrit (après succès uniquement : en cas
/// d'échec réseau, l'audio du segment est réessayé puis inclus dans la
/// queue finale, aucun mot n'est perdu).
#[tauri::command]
fn record_commit(state: State<AppState>, up_to: usize) {
    if let Ok(capture) = state.capture.lock() {
        capture.commit(up_to);
    }
}

/// Transcrit un bloc audio. En streaming, les segments intermédiaires passent
/// `count_usage=false, record_history=false` : une dictée = 1 au compteur et
/// 1 entrée d'historique (le texte complet, via `history_add` à la fin),
/// pas une par segment.
#[tauri::command]
async fn transcribe(
    state: State<'_, AppState>,
    settings: Settings,
    wav_b64: String,
    duration_secs: f32,
    app_hint: String,
    count_usage: Option<bool>,
    record_history: Option<bool>,
) -> Result<TranscribeResult, String> {
    use base64::Engine;
    if wav_b64.is_empty() {
        return Err("Audio vide.".into());
    }
    let wav = base64::engine::general_purpose::STANDARD
        .decode(&wav_b64)
        .map_err(|e| format!("Audio illisible : {e}"))?;

    let mut settings = settings;
    // Le compteur du serveur fait foi : le formulaire peut être en retard.
    if let Ok(guard) = state.settings.lock() {
        settings.used_today = guard.used_today;
        settings.usage_day = guard.usage_day.clone();
    }
    normalize(&mut settings);

    let result: Transcription = providers::transcribe(&settings, &wav).await?;

    if count_usage.unwrap_or(true) {
        settings.used_today = settings.used_today.saturating_add(1);
    }
    if let Ok(mut guard) = state.settings.lock() {
        *guard = settings.clone();
    }
    let _ = store::save_settings(&settings);

    let history = if record_history.unwrap_or(true) {
        let entry = store::HistoryEntry {
            id: format!("{}-{}", store::now_millis(), settings.used_today),
            text: result.text.clone(),
            provider: result.provider.clone(),
            model: result.model.clone(),
            duration_secs,
            created_at: store::now_millis(),
            app_hint,
        };
        store::add_history(entry)
    } else {
        store::load_history()
    };

    Ok(TranscribeResult {
        text: result.text,
        provider: result.provider,
        model: result.model,
        latency_ms: result.latency_ms,
        fallback: result.fallback,
        history,
        used_today: settings.used_today,
        daily_limit: settings.daily_limit,
    })
}

/// Enregistre le texte complet d'une dictée streamée (et compte la dictée).
#[tauri::command]
fn history_add(
    state: State<AppState>,
    text: String,
    provider: String,
    model: String,
    duration_secs: f32,
    app_hint: String,
) -> HistoryResult {
    let mut settings = state
        .settings
        .lock()
        .map(|s| s.clone())
        .unwrap_or_default();
    normalize(&mut settings);
    settings.used_today = settings.used_today.saturating_add(1);
    if let Ok(mut guard) = state.settings.lock() {
        *guard = settings.clone();
    }
    let _ = store::save_settings(&settings);

    let history = if text.trim().is_empty() {
        store::load_history()
    } else {
        store::add_history(store::HistoryEntry {
            id: format!("{}-{}", store::now_millis(), settings.used_today),
            text,
            provider,
            model,
            duration_secs,
            created_at: store::now_millis(),
            app_hint,
        })
    };
    HistoryResult {
        history,
        used_today: settings.used_today,
        daily_limit: settings.daily_limit,
    }
}

#[tauri::command]
async fn test_key(settings: Settings) -> Result<String, String> {
    providers::test_key(&settings).await
}

#[tauri::command]
fn load_settings(state: State<AppState>) -> Settings {
    let mut s = store::load_settings();
    normalize(&mut s);
    if let Ok(mut guard) = state.settings.lock() {
        *guard = s.clone();
    }
    s
}

#[tauri::command]
fn save_settings(state: State<AppState>, settings: Settings) -> Result<Settings, String> {
    let mut s = settings;
    if let Ok(guard) = state.settings.lock() {
        s.used_today = guard.used_today;
        s.usage_day = guard.usage_day.clone();
    }
    normalize(&mut s);
    store::save_settings(&s)?;
    if let Ok(mut guard) = state.settings.lock() {
        *guard = s.clone();
    }
    Ok(s)
}

#[tauri::command]
fn reset_usage(state: State<AppState>) -> Result<Settings, String> {
    let mut s = state.settings.lock().map_err(|e| e.to_string())?.clone();
    s.used_today = 0;
    s.usage_day = store::today();
    store::save_settings(&s)?;
    if let Ok(mut guard) = state.settings.lock() {
        *guard = s.clone();
    }
    Ok(s)
}

#[tauri::command]
fn history_list() -> Vec<store::HistoryEntry> {
    store::load_history()
}

#[tauri::command]
fn history_delete(id: String) -> Vec<store::HistoryEntry> {
    store::delete_history(&id)
}

#[tauri::command]
fn history_clear() -> Vec<store::HistoryEntry> {
    store::clear_history()
}

// ── Presse-papiers & insertion clavier ─────────────────────────────────────

/// Cherche un exécutable dans le PATH (outils optionnels Linux).
#[cfg(target_os = "linux")]
fn which(program: &str) -> Option<std::path::PathBuf> {
    let path = std::env::var_os("PATH")?;
    std::env::split_paths(&path)
        .map(|dir| dir.join(program))
        .find(|candidate| candidate.is_file())
}

/// Lance un outil en lui passant le texte sur stdin ; vrai si succès.
#[cfg(target_os = "linux")]
fn run_with_stdin(program: &str, args: &[&str], text: &str) -> bool {
    use std::io::Write;
    let Some(exe) = which(program) else { return false };
    let child = std::process::Command::new(exe)
        .args(args)
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .spawn();
    let Ok(mut child) = child else { return false };
    if let Some(mut stdin) = child.stdin.take() {
        if stdin.write_all(text.as_bytes()).is_err() {
            let _ = child.kill();
            return false;
        }
    }
    matches!(child.wait(), Ok(status) if status.success())
}

fn copy_to_clipboard(text: &str) -> Result<(), String> {
    // arboard : Windows, X11 (et XWayland). Sous Wayland natif sans XWayland,
    // il échoue : on tente alors les outils système s'ils sont installés.
    let arboard_result = arboard::Clipboard::new()
        .and_then(|mut cb| cb.set_text(text.to_string()))
        .map_err(|e| e.to_string());
    if arboard_result.is_ok() {
        return Ok(());
    }
    #[cfg(target_os = "linux")]
    {
        if run_with_stdin("wl-copy", &[], text)
            || run_with_stdin("xclip", &["-selection", "clipboard"], text)
            || run_with_stdin("xsel", &["--clipboard", "--input"], text)
        {
            return Ok(());
        }
    }
    Err(format!(
        "Presse-papiers indisponible : {}",
        arboard_result.unwrap_err()
    ))
}

#[tauri::command]
fn copy_text(text: String) -> Result<(), String> {
    copy_to_clipboard(&text)
}

/// Tape le texte dans l'application active, ou le copie à défaut.
/// L'interface reçoit la méthode réellement utilisée : jamais de silence
/// quand le texte n'a pas pu être écrit directement.
#[tauri::command]
fn type_text(text: String) -> Result<InsertResult, String> {
    if text.is_empty() {
        return Err("Rien à insérer.".into());
    }
    match type_text_inner(&text) {
        Ok(()) => Ok(InsertResult {
            method: "typed".into(),
            message: "Texte inséré dans la fenêtre active.".into(),
        }),
        Err(reason) => {
            copy_to_clipboard(&text).map_err(|e| format!("{reason} Et la copie a échoué : {e}"))?;
            Ok(InsertResult {
                method: "clipboard".into(),
                message: format!(
                    "Insertion directe impossible ({reason}) — texte copié, colle-le avec Ctrl+V."
                ),
            })
        }
    }
}

fn type_text_inner(text: &str) -> Result<(), String> {
    #[cfg(target_os = "linux")]
    {
        if session_type() == "wayland" {
            // Wayland n'autorise pas la frappe synthétique générique :
            // - wtype (protocole virtual-keyboard : sway, Hyprland… pas GNOME)
            // - ydotool (uinput : partout, si le démon ydotoold tourne)
            // enigo passerait par XWayland et le texte serait perdu dans les
            // applications Wayland natives tout en paraissant réussir : on ne
            // l'essaie donc pas ici, le repli presse-papiers est plus honnête.
            if run_with_stdin("wtype", &["-"], text) {
                return Ok(());
            }
            if run_with_stdin("ydotool", &["type", "--file", "-"], text) {
                return Ok(());
            }
            return Err(
                "session Wayland sans wtype ni ydotool utilisable".into(),
            );
        }
    }
    // Windows et X11 : enigo tape directement.
    focus_previous_window();
    use enigo::{Enigo, Keyboard, Settings as EnigoSettings};
    let mut enigo = Enigo::new(&EnigoSettings::default())
        .map_err(|e| format!("clavier indisponible : {e}"))?;
    enigo.text(text).map_err(|e| format!("frappe impossible : {e}"))
}

// ── Système ────────────────────────────────────────────────────────────────

#[tauri::command]
fn open_url(url: String) -> Result<(), String> {
    if !(url.starts_with("https://") || url.starts_with("http://")) {
        return Err("Lien non autorisé.".into());
    }
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("cmd")
            .args(["/C", "start", "", &url])
            .spawn()
            .map_err(|e| e.to_string())?;
    }
    #[cfg(target_os = "linux")]
    {
        std::process::Command::new("xdg-open")
            .arg(&url)
            .spawn()
            .map_err(|e| format!("xdg-open : {e}"))?;
    }
    #[cfg(not(any(target_os = "windows", target_os = "linux")))]
    {
        let _ = &url;
    }
    Ok(())
}

#[tauri::command]
#[allow(unreachable_code)] // chaque plateforme retourne dans son bloc cfg
fn open_mic_settings() -> Result<(), String> {
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("cmd")
            .args(["/C", "start", "ms-settings:privacy-microphone"])
            .spawn()
            .map_err(|e| e.to_string())?;
        return Ok(());
    }
    #[cfg(target_os = "linux")]
    {
        // Pas d'équivalent universel : on essaie les réglages son courants.
        for (program, args) in [
            ("gnome-control-center", vec!["sound"]),
            ("pavucontrol", vec![]),
            ("systemsettings", vec!["kcm_pulseaudio"]),
            ("systemsettings5", vec!["kcm_pulseaudio"]),
        ] {
            if let Some(exe) = which(program) {
                if std::process::Command::new(exe).args(&args).spawn().is_ok() {
                    return Ok(());
                }
            }
        }
        return Err(
            "Aucun panneau de réglages audio trouvé (gnome-control-center, pavucontrol…). \
             Ouvre les paramètres son de ton environnement."
                .into(),
        );
    }
    Ok(())
}

#[tauri::command]
fn open_data_folder() -> Result<(), String> {
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("explorer")
            .arg(store::data_dir())
            .spawn()
            .map_err(|e| e.to_string())?;
    }
    #[cfg(target_os = "linux")]
    {
        std::process::Command::new("xdg-open")
            .arg(store::data_dir())
            .spawn()
            .map_err(|e| format!("xdg-open : {e}"))?;
    }
    Ok(())
}

#[tauri::command]
fn set_always_on_top(window: tauri::WebviewWindow, value: bool) -> Result<(), String> {
    window
        .set_always_on_top(value)
        .map_err(|e| format!("Fenêtre : {e}"))
}

#[tauri::command]
fn set_compact(
    window: tauri::WebviewWindow,
    state: State<AppState>,
    compact: bool,
) -> Result<(), String> {
    if compact {
        window
            .set_size(LogicalSize::new(440.0, 190.0))
            .map_err(|e| e.to_string())?;
        window.set_always_on_top(true).map_err(|e| e.to_string())?;
        let _ = window.set_resizable(false);
    } else {
        window
            .set_size(LogicalSize::new(980.0, 720.0))
            .map_err(|e| e.to_string())?;
        let top = state
            .settings
            .lock()
            .map(|s| s.always_on_top)
            .unwrap_or(false);
        let _ = window.set_always_on_top(top);
        let _ = window.set_resizable(true);
    }
    Ok(())
}

#[tauri::command]
#[allow(unreachable_code)] // chaque plateforme retourne dans son bloc cfg
fn set_autostart(enabled: bool) -> Result<(), String> {
    #[cfg(target_os = "windows")]
    {
        let exe = std::env::current_exe().map_err(|e| e.to_string())?;
        let exe = exe.display().to_string();
        if enabled {
            let status = std::process::Command::new("reg")
                .args([
                    "add",
                    r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run",
                    "/v",
                    "JoynixScribe",
                    "/t",
                    "REG_SZ",
                    "/d",
                    &format!("\"{exe}\""),
                    "/f",
                ])
                .status()
                .map_err(|e| format!("Registre : {e}"))?;
            if !status.success() {
                return Err("Windows a refusé l'ajout au démarrage.".into());
            }
        } else {
            let _ = std::process::Command::new("reg")
                .args([
                    "delete",
                    r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run",
                    "/v",
                    "JoynixScribe",
                    "/f",
                ])
                .status();
        }
        return Ok(());
    }
    #[cfg(target_os = "linux")]
    {
        // Autostart XDG : un fichier .desktop dans ~/.config/autostart.
        let config_home = std::env::var_os("XDG_CONFIG_HOME")
            .map(std::path::PathBuf::from)
            .filter(|p| p.is_absolute())
            .or_else(|| {
                std::env::var_os("HOME")
                    .map(|home| std::path::PathBuf::from(home).join(".config"))
            })
            .ok_or("Dossier de configuration introuvable (HOME non défini).")?;
        let dir = config_home.join("autostart");
        let file = dir.join("joynixscribe.desktop");
        if enabled {
            let exe = std::env::current_exe().map_err(|e| e.to_string())?;
            std::fs::create_dir_all(&dir).map_err(|e| format!("Autostart : {e}"))?;
            let content = format!(
                "[Desktop Entry]\n\
                 Type=Application\n\
                 Name=JoynixScribe\n\
                 Comment=Dictée vocale IA\n\
                 Exec=\"{}\"\n\
                 Icon=joynixscribe\n\
                 Terminal=false\n\
                 Categories=Utility;\n\
                 X-GNOME-Autostart-enabled=true\n",
                exe.display()
            );
            std::fs::write(&file, content).map_err(|e| format!("Autostart : {e}"))?;
        } else {
            let _ = std::fs::remove_file(&file);
        }
        return Ok(());
    }
    #[cfg(not(any(target_os = "windows", target_os = "linux")))]
    {
        let _ = enabled;
    }
    Ok(())
}

#[tauri::command]
fn quit_app(app: tauri::AppHandle) {
    app.exit(0);
}

#[tauri::command]
fn hide_window(window: tauri::WebviewWindow) -> Result<(), String> {
    window.hide().map_err(|e| e.to_string())
}

#[tauri::command]
fn window_minimize(window: tauri::WebviewWindow) -> Result<(), String> {
    window.minimize().map_err(|e| e.to_string())
}

#[tauri::command]
fn window_close(window: tauri::WebviewWindow) -> Result<(), String> {
    window.hide().map_err(|e| e.to_string())
}

#[tauri::command]
fn app_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}

#[tauri::command]
fn data_dir() -> String {
    store::data_dir().display().to_string()
}

#[tauri::command]
fn audio_rms(samples_b64: String) -> Result<f32, String> {
    use base64::Engine;
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(&samples_b64)
        .map_err(|e| e.to_string())?;
    let floats: Vec<f32> = bytes
        .chunks_exact(4)
        .map(|c| f32::from_le_bytes([c[0], c[1], c[2], c[3]]))
        .collect();
    Ok(audio::rms(&floats))
}

// ── Bulle flottante ────────────────────────────────────────────────────────

fn show_main(app: &tauri::AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.show();
        let _ = w.unminimize();
        let _ = w.set_focus();
    }
}

fn bubble_enabled(app: &tauri::AppHandle) -> bool {
    app.state::<AppState>()
        .settings
        .lock()
        .map(|s| s.bubble_enabled)
        .unwrap_or(false)
}

fn set_bubble_visible(app: &tauri::AppHandle, visible: bool) {
    if let Some(w) = app.get_webview_window("bubble") {
        if visible {
            let _ = w.show();
            // Wayland : always-on-top n'est qu'une demande au compositeur,
            // certains (GNOME) l'ignorent. On demande quand même, sans
            // échouer si c'est refusé : la bulle reste utilisable.
            let _ = w.set_always_on_top(true);
        } else {
            let _ = w.hide();
        }
    }
}

/// Persiste l'activation de la bulle et prévient la fenêtre principale
/// (pour synchroniser l'interrupteur des réglages).
fn apply_bubble_enabled(app: &tauri::AppHandle, enabled: bool) {
    let state = app.state::<AppState>();
    if let Ok(mut guard) = state.settings.lock() {
        guard.bubble_enabled = enabled;
        let snapshot = guard.clone();
        drop(guard);
        let _ = store::save_settings(&snapshot);
    }
    set_bubble_visible(app, enabled);
    let _ = app.emit_to("main", "bubble-enabled-changed", enabled);
}

/// Affiche/masque la bulle (réglage de la fenêtre principale). La persistance
/// du réglage passe aussi par `save_settings` côté interface ; on écrit ici
/// également pour que l'état survive même si l'app est fermée aussitôt.
#[tauri::command]
fn set_bubble_enabled(app: tauri::AppHandle, enabled: bool) {
    apply_bubble_enabled(&app, enabled);
}

/// Clic sur la bulle : la fenêtre principale démarre/arrête la dictée.
#[tauri::command]
fn bubble_toggle_dictation(app: tauri::AppHandle) {
    let _ = app.emit_to("main", "bubble-toggle", ());
}

/// Clic droit / bouton « ouvrir » de la bulle.
#[tauri::command]
fn bubble_open_main(app: tauri::AppHandle) {
    show_main(&app);
}

/// Bouton « masquer » du panneau de la bulle.
#[tauri::command]
fn bubble_hide(app: tauri::AppHandle) {
    apply_bubble_enabled(&app, false);
}

/// Déploie la bulle en panneau arrondi (texte partiel/résultat) ou la
/// replie en cercle, en gardant le panneau dans l'écran si possible.
#[tauri::command]
fn bubble_set_expanded(app: tauri::AppHandle, expanded: bool) -> Result<(), String> {
    let window = app
        .get_webview_window("bubble")
        .ok_or("Fenêtre bulle introuvable.")?;
    BUBBLE_EXPANDED.store(expanded, Ordering::Relaxed);
    let (w, h) = if expanded { BUBBLE_EXPANDED_SIZE } else { BUBBLE_COLLAPSED };
    window
        .set_size(LogicalSize::new(w, h))
        .map_err(|e| e.to_string())?;
    if expanded {
        clamp_bubble_to_monitor(&window, w, h);
    }
    Ok(())
}

fn clamp_bubble_to_monitor(window: &tauri::WebviewWindow, logical_w: f64, logical_h: f64) {
    let (Ok(pos), Ok(Some(monitor))) = (window.outer_position(), window.current_monitor()) else {
        return;
    };
    let scale = monitor.scale_factor();
    let mon_pos = monitor.position();
    let mon_size = monitor.size();
    let win_w = (logical_w * scale) as i32;
    let win_h = (logical_h * scale) as i32;
    let max_x = mon_pos.x + mon_size.width as i32 - win_w;
    let max_y = mon_pos.y + mon_size.height as i32 - win_h;
    let x = pos.x.clamp(mon_pos.x, max_x.max(mon_pos.x));
    let y = pos.y.clamp(mon_pos.y, max_y.max(mon_pos.y));
    if x != pos.x || y != pos.y {
        let _ = window.set_position(PhysicalPosition::new(x, y));
    }
}

/// État de dictée diffusé par la fenêtre principale vers la bulle
/// (phase, minuteur, niveau, texte partiel/final, thème…).
#[tauri::command]
fn dictation_state(app: tauri::AppHandle, payload: serde_json::Value) {
    let _ = app.emit_to("bubble", "dictation-state", payload);
}

/// Démarre/arrête la dictée depuis le raccourci global ou le tray.
/// Si la bulle est active, on ne montre PAS la fenêtre principale : le focus
/// reste dans l'application de l'utilisateur, ce qui permet l'insertion
/// directe du texte (indispensable sous Linux/Wayland).
fn toggle_dictation(app: &tauri::AppHandle) {
    if bubble_enabled(app) {
        set_bubble_visible(app, true);
    } else {
        show_main(app);
    }
    let _ = app.emit_to("main", "hotkey-toggle", ());
}

fn main() {
    // Réglages provisoires : le vrai dossier de données n'est connu qu'au
    // setup (app_config_dir). Ils y sont relus avant tout usage réel.
    let settings = Settings::default();

    tauri::Builder::default()
        .plugin(
            tauri_plugin_global_shortcut::Builder::new()
                .with_handler(|app, shortcut, event| {
                    if event.state() == ShortcutState::Pressed {
                        let expected = Shortcut::new(
                            Some(Modifiers::CONTROL | Modifiers::ALT),
                            Code::Space,
                        );
                        if shortcut == &expected {
                            toggle_dictation(app);
                        }
                    }
                })
                .build(),
        )
        .manage(AppState {
            capture: Mutex::new(Capture::new()),
            settings: Mutex::new(settings),
        })
        .on_window_event(|window, event| match event {
            tauri::WindowEvent::CloseRequested { api, .. } => {
                let app = window.app_handle();
                match window.label() {
                    "bubble" => {
                        // Fermer la bulle = la masquer (réglage synchronisé).
                        api.prevent_close();
                        apply_bubble_enabled(app, false);
                    }
                    _ => {
                        // La fenêtre principale pilote la dictée : si la bulle
                        // ou le tray doivent continuer à fonctionner, on la
                        // masque au lieu de la détruire.
                        let keep = app
                            .state::<AppState>()
                            .settings
                            .lock()
                            .map(|s| s.close_to_tray || s.bubble_enabled)
                            .unwrap_or(false);
                        if keep {
                            api.prevent_close();
                            let _ = window.hide();
                        }
                    }
                }
            }
            tauri::WindowEvent::Moved(pos) => {
                if window.label() == "bubble" && !BUBBLE_EXPANDED.load(Ordering::Relaxed) {
                    // Sauvegarde différée : un glisser émet des dizaines
                    // d'événements, on n'écrit qu'une fois le geste fini.
                    let gen = BUBBLE_MOVE_GEN.fetch_add(1, Ordering::Relaxed) + 1;
                    let pos = *pos;
                    std::thread::spawn(move || {
                        std::thread::sleep(std::time::Duration::from_millis(600));
                        if BUBBLE_MOVE_GEN.load(Ordering::Relaxed) == gen {
                            store::save_bubble_pos(store::BubblePos { x: pos.x, y: pos.y });
                        }
                    });
                }
            }
            _ => {}
        })
        .setup(|app| {
            let dir = app
                .path()
                .app_config_dir()
                .unwrap_or_else(|_| std::path::PathBuf::from("."));
            store::init(dir);

            // Relecture des réglages existants (2.x comprises : même
            // identifier, même format, champs nouveaux en valeur par défaut)
            // + migration du modèle Gemini déprécié, persistée si besoin.
            let mut loaded = store::load_settings();
            let migrated = providers::migrate_gemini_model(&mut loaded);
            normalize(&mut loaded);
            if migrated {
                let _ = store::save_settings(&loaded);
            }
            let show_bubble = loaded.bubble_enabled;
            if let Ok(mut guard) = app.state::<AppState>().settings.lock() {
                *guard = loaded;
            }

            // Position mémorisée de la bulle, puis affichage si activée.
            if let Some(bubble) = app.get_webview_window("bubble") {
                if let Some(pos) = store::load_bubble_pos() {
                    let _ = bubble.set_position(PhysicalPosition::new(pos.x, pos.y));
                }
                if show_bubble {
                    let _ = bubble.show();
                    let _ = bubble.set_always_on_top(true);
                }
            }

            // Raccourci global : X11/Windows. Sous Wayland natif, le plugin
            // passe par XWayland et ne capte rien quand une application
            // Wayland a le focus (limite du protocole, documentée) : la
            // bulle reste le moyen fiable de dicter.
            let shortcut = Shortcut::new(Some(Modifiers::CONTROL | Modifiers::ALT), Code::Space);
            match app.global_shortcut().register(shortcut) {
                Ok(()) => HOTKEY_OK.store(true, Ordering::Relaxed),
                Err(e) => eprintln!("[hotkey] {e}"),
            }
            track_foreground_window();

            let show = MenuItem::with_id(app, "show", "Afficher JoynixScribe", true, None::<&str>)?;
            let record = MenuItem::with_id(app, "record", "Démarrer / arrêter la dictée", true, None::<&str>)?;
            let bubble = MenuItem::with_id(app, "bubble", "Afficher / masquer la bulle", true, None::<&str>)?;
            let quit = MenuItem::with_id(app, "quit", "Quitter", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&show, &record, &bubble, &quit])?;

            let mut tray = TrayIconBuilder::with_id("main")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .tooltip("JoynixScribe — Ctrl+Alt+Espace")
                .on_menu_event(|app, event| match event.id().as_ref() {
                    "show" => show_main(app),
                    "record" => toggle_dictation(app),
                    "bubble" => {
                        let next = !bubble_enabled(app);
                        apply_bubble_enabled(app, next);
                    }
                    "quit" => app.exit(0),
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        show_main(tray.app_handle());
                    }
                });
            if let Some(icon) = app.default_window_icon().cloned() {
                tray = tray.icon(icon);
            }
            tray.build(app)?;

            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            mic_info,
            record_start,
            record_status,
            record_stop,
            record_cancel,
            record_snapshot,
            record_commit,
            transcribe,
            history_add,
            test_key,
            load_settings,
            save_settings,
            reset_usage,
            history_list,
            history_delete,
            history_clear,
            copy_text,
            type_text,
            open_url,
            open_mic_settings,
            open_data_folder,
            set_always_on_top,
            set_compact,
            set_autostart,
            set_bubble_enabled,
            bubble_toggle_dictation,
            bubble_open_main,
            bubble_hide,
            bubble_set_expanded,
            dictation_state,
            quit_app,
            hide_window,
            window_minimize,
            window_close,
            data_dir,
            app_version,
            audio_rms
        ])
        .run(tauri::generate_context!())
        .expect("Impossible de démarrer JoynixScribe");
}
