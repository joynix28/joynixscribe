#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

//! JoynixScribe desktop 3.1 (Windows + Linux) — Tauri v2.
//!
//! Architecture :
//! - `main`   : fenêtre principale, pilote la dictée (un seul moteur) ;
//! - `bubble` : pilule flottante optionnelle, non-focusable, qui commande
//!   la fenêtre principale par événements et affiche l'état reçu ;
//! - modules  : `settings` (réglages + migration), `store` (persistance),
//!   `audio` (micro cpal), `providers` (Gemini/Groq/Cloudflare/Aperture),
//!   `dictation` (fusion de segments), `insert` (frappe/presse-papiers),
//!   `hotkey` (raccourci configurable), `system` (autostart, réglages OS),
//!   `commands` (surface IPC).
//!
//! Le raccourci global et la bulle ne montrent pas la fenêtre principale :
//! le focus reste dans l'application de l'utilisateur, ce qui rend
//! l'insertion directe du texte possible.

mod audio;
mod commands;
mod dictation;
mod hotkey;
mod insert;
mod providers;
mod settings;
mod store;
mod system;

use audio::Capture;
use settings::Settings;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Mutex;
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{Emitter, Manager, PhysicalPosition};
use tauri_plugin_global_shortcut::{Shortcut, ShortcutState};

pub struct AppState {
    pub capture: Mutex<Capture>,
    pub settings: Mutex<Settings>,
    /// Raccourci actuellement enregistré (pour le remplacer à chaud).
    pub current_hotkey: Mutex<Option<Shortcut>>,
}

pub static HOTKEY_OK: AtomicBool = AtomicBool::new(false);
/// Génération du dernier déplacement de la bulle (sauvegarde différée).
static BUBBLE_MOVE_GEN: AtomicU64 = AtomicU64::new(0);

pub fn show_main(app: &tauri::AppHandle) {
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

pub fn set_bubble_visible(app: &tauri::AppHandle, visible: bool) {
    if let Some(w) = app.get_webview_window("bubble") {
        if visible {
            let _ = w.show();
            // Wayland : always-on-top est une demande au compositeur,
            // certains (GNOME) l'ignorent. On demande, sans échouer.
            let _ = w.set_always_on_top(true);
        } else {
            let _ = w.hide();
        }
    }
}

/// Persiste l'activation de la bulle et synchronise la fenêtre principale.
pub fn apply_bubble_enabled(app: &tauri::AppHandle, enabled: bool) {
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

/// Raccourci global / tray « Dicter » : ne pas voler le focus.
fn toggle_dictation(app: &tauri::AppHandle) {
    if bubble_enabled(app) {
        set_bubble_visible(app, true);
    }
    let _ = app.emit_to("main", "toggle-dictation", "hotkey");
}

fn main() {
    tauri::Builder::default()
        .plugin(
            tauri_plugin_global_shortcut::Builder::new()
                .with_handler(|app, shortcut, event| {
                    if event.state() != ShortcutState::Pressed {
                        return;
                    }
                    let current = app
                        .state::<AppState>()
                        .current_hotkey
                        .lock()
                        .map(|g| *g)
                        .unwrap_or(None);
                    if current.as_ref() == Some(shortcut) {
                        toggle_dictation(app);
                    }
                })
                .build(),
        )
        .manage(AppState {
            capture: Mutex::new(Capture::new()),
            settings: Mutex::new(Settings::default()),
            current_hotkey: Mutex::new(None),
        })
        .on_window_event(|window, event| match event {
            tauri::WindowEvent::CloseRequested { api, .. } => {
                let app = window.app_handle();
                if window.label() == "bubble" {
                    api.prevent_close();
                    apply_bubble_enabled(app, false);
                } else {
                    // La fenêtre principale pilote la dictée : si la bulle
                    // ou le tray doivent continuer, on la masque.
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
            tauri::WindowEvent::Moved(pos) => {
                if window.label() == "bubble" {
                    // Sauvegarde différée : un glisser émet des dizaines
                    // d'événements, on n'écrit qu'à la fin du geste.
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

            // Réglages existants (2.x/3.0 comprises) + migration douce.
            let (mut loaded, existed) = store::load_settings();
            if settings::migrate(&mut loaded, existed) {
                let _ = store::save_settings(&loaded);
            }
            commands::normalize(&mut loaded);
            let show_bubble = loaded.bubble_enabled && loaded.onboarding_done;
            let always_on_top = loaded.always_on_top;
            if let Ok(mut guard) = app.state::<AppState>().settings.lock() {
                *guard = loaded;
            }

            if let Some(main) = app.get_webview_window("main") {
                let _ = main.set_always_on_top(always_on_top);
            }
            if let Some(bubble) = app.get_webview_window("bubble") {
                if let Some(pos) = store::load_bubble_pos() {
                    let _ = bubble.set_position(PhysicalPosition::new(pos.x, pos.y));
                }
            }
            // Pendant l'assistant de premier lancement, pas de bulle :
            // elle apparaîtra à la fin si l'utilisateur l'a choisie.
            set_bubble_visible(app.handle(), show_bubble);

            // Raccourci configurable. Échec (conflit, Wayland natif) non
            // bloquant : l'interface l'affiche et la bulle/tray restent.
            if let Err(e) = commands::apply_hotkey(app.handle()) {
                eprintln!("[hotkey] {e}");
            }
            insert::track_foreground_window();

            // Tray : Afficher / Dicter / Bulle / Quitter.
            let show = MenuItem::with_id(app, "show", "Afficher JoynixScribe", true, None::<&str>)?;
            let record =
                MenuItem::with_id(app, "record", "Démarrer / arrêter la dictée", true, None::<&str>)?;
            let bubble_item =
                MenuItem::with_id(app, "bubble", "Afficher / masquer la bulle", true, None::<&str>)?;
            let quit = MenuItem::with_id(app, "quit", "Quitter", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&show, &record, &bubble_item, &quit])?;

            let mut tray = TrayIconBuilder::with_id("main")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .tooltip("JoynixScribe")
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
            commands::app_info,
            commands::load_settings,
            commands::save_settings,
            commands::reset_usage,
            commands::set_hotkey,
            commands::mic_list,
            commands::mic_test_start,
            commands::mic_test_stop,
            commands::record_start,
            commands::record_status,
            commands::record_snapshot,
            commands::record_commit,
            commands::record_stop,
            commands::record_cancel,
            commands::transcribe,
            commands::test_key,
            commands::merge,
            commands::history_add,
            commands::history_list,
            commands::history_delete,
            commands::history_clear,
            commands::insert_text,
            commands::copy_text,
            commands::set_bubble_enabled,
            commands::bubble_toggle,
            commands::bubble_open_main,
            commands::bubble_hide,
            commands::dictation_state,
            commands::open_url,
            commands::open_mic_settings,
            commands::open_data_folder,
            commands::set_autostart,
            commands::hide_main,
            commands::quit_app,
        ])
        .run(tauri::generate_context!())
        .expect("Impossible de démarrer JoynixScribe");
}
