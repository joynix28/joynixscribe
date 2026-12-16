//! Insertion du texte dicté dans l'application active.
//!
//! Règle d'honnêteté : l'interface sait toujours ce qui s'est passé.
//! `insert_text` renvoie la méthode réellement utilisée ("typed" ou
//! "clipboard") et un message affichable. Jamais de texte perdu en silence.
//!
//! - Windows / X11 : frappe synthétique (enigo).
//! - Wayland : pas de frappe générique. `wtype` (wlroots : sway, Hyprland…)
//!   ou `ydotool` (uinput, si son démon tourne) si présents, sinon
//!   presse-papiers + message. On n'essaie pas enigo sous Wayland : il
//!   passerait par XWayland et le texte serait perdu dans les applications
//!   natives tout en paraissant réussir.

use serde::Serialize;
use std::sync::atomic::AtomicIsize;
#[cfg(target_os = "windows")]
use std::sync::atomic::Ordering;

#[derive(Serialize)]
pub struct InsertResult {
    /// "typed" (tapé dans la fenêtre active) ou "clipboard" (copié).
    pub method: String,
    pub message: String,
}

/// "windows", "wayland", "x11" ou le nom de l'OS : adapte insertion et aide.
#[allow(unreachable_code)]
pub fn session_type() -> &'static str {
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

// ── Focus (Windows) ────────────────────────────────────────────────────────
// On mémorise la dernière fenêtre d'une autre application au premier plan
// pour réinsérer le texte là où l'utilisateur travaillait. Sous Linux, la
// bulle non-focusable et le raccourci (qui ne montre pas la fenêtre
// principale) préservent le focus ; Wayland interdit de le voler.

#[allow(dead_code)]
static LAST_FOREIGN_WINDOW: AtomicIsize = AtomicIsize::new(0);

#[cfg(target_os = "windows")]
pub fn track_foreground_window() {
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
pub fn track_foreground_window() {}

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
}

// ── Outils externes (Linux) ────────────────────────────────────────────────

#[cfg(target_os = "linux")]
pub fn which(program: &str) -> Option<std::path::PathBuf> {
    let path = std::env::var_os("PATH")?;
    std::env::split_paths(&path)
        .map(|dir| dir.join(program))
        .find(|candidate| candidate.is_file())
}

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

// ── Presse-papiers ─────────────────────────────────────────────────────────

pub fn copy_to_clipboard(text: &str) -> Result<(), String> {
    // arboard : Windows, X11 (et XWayland). Wayland natif sans XWayland :
    // repli sur les outils système s'ils sont installés.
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

// ── Insertion ──────────────────────────────────────────────────────────────

/// Insère selon le mode choisi ("type" ou "clipboard"). En mode "type",
/// tout échec retombe sur le presse-papiers avec un message explicite.
pub fn insert_text(text: &str, mode: &str) -> Result<InsertResult, String> {
    if text.is_empty() {
        return Err("Rien à insérer.".into());
    }
    if mode == "clipboard" {
        copy_to_clipboard(text)?;
        return Ok(InsertResult {
            method: "clipboard".into(),
            message: format!("Texte copié — colle-le avec {}.", paste_shortcut()),
        });
    }
    match type_text(text) {
        Ok(()) => Ok(InsertResult {
            method: "typed".into(),
            message: "Texte inséré dans la fenêtre active.".into(),
        }),
        Err(reason) => {
            copy_to_clipboard(text)
                .map_err(|e| format!("{reason} Et la copie a échoué : {e}"))?;
            Ok(InsertResult {
                method: "clipboard".into(),
                message: format!(
                    "Insertion directe impossible ({reason}) — texte copié, colle-le avec {}.",
                    paste_shortcut()
                ),
            })
        }
    }
}

fn paste_shortcut() -> &'static str {
    if cfg!(target_os = "macos") {
        "Cmd+V"
    } else {
        "Ctrl+V"
    }
}

fn type_text(text: &str) -> Result<(), String> {
    #[cfg(target_os = "linux")]
    {
        if session_type() == "wayland" {
            if run_with_stdin("wtype", &["-"], text) {
                return Ok(());
            }
            if run_with_stdin("ydotool", &["type", "--file", "-"], text) {
                return Ok(());
            }
            return Err("session Wayland sans wtype ni ydotool utilisable".into());
        }
    }
    focus_previous_window();
    use enigo::{Enigo, Keyboard, Settings as EnigoSettings};
    let mut enigo = Enigo::new(&EnigoSettings::default())
        .map_err(|e| format!("clavier indisponible : {e}"))?;
    enigo.text(text).map_err(|e| format!("frappe impossible : {e}"))
}
