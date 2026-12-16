//! Persistance locale : réglages, historique, position de la bulle.
//!
//! Dossier : `app_config_dir()` de Tauri, lié à l'identifier
//! `com.joynix.joynixscribe` (inchangé depuis la 2.x, donc mise à jour
//! sans perte des clés) :
//! - Windows : `%APPDATA%\com.joynix.joynixscribe`
//! - Linux   : `~/.config/com.joynix.joynixscribe` (ou `$XDG_CONFIG_HOME`)
//! Jamais le dossier d'installation : un exe installé ne peut pas y écrire,
//! et le désinstalleur ne doit pas emporter les données par surprise.

use crate::settings::Settings;
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::sync::OnceLock;
use std::time::{SystemTime, UNIX_EPOCH};

static DIR: OnceLock<PathBuf> = OnceLock::new();

pub fn init(dir: PathBuf) {
    let _ = DIR.set(dir);
}

pub fn data_dir() -> PathBuf {
    DIR.get().cloned().unwrap_or_else(|| PathBuf::from("."))
}

fn settings_path() -> PathBuf {
    data_dir().join("settings.json")
}

fn history_path() -> PathBuf {
    data_dir().join("history.json")
}

/// Écriture atomique (fichier temporaire + renommage) : un crash pendant
/// l'écriture ne corrompt pas le fichier existant.
fn write_atomic(path: &PathBuf, data: &str) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(|e| format!("Dossier de données : {e}"))?;
    }
    let tmp = path.with_extension("tmp");
    std::fs::write(&tmp, data).map_err(|e| format!("Écriture impossible : {e}"))?;
    std::fs::rename(&tmp, path).map_err(|e| format!("Enregistrement impossible : {e}"))
}

/// Charge les réglages. Renvoie aussi si le fichier existait (la migration
/// en a besoin pour distinguer première installation et ancien fichier).
/// Un fichier illisible repart sur les défauts plutôt que de planter.
pub fn load_settings() -> (Settings, bool) {
    match std::fs::read_to_string(settings_path()) {
        Ok(raw) => (
            serde_json::from_str(&raw).unwrap_or_default(),
            true,
        ),
        Err(_) => (Settings::default(), false),
    }
}

pub fn save_settings(settings: &Settings) -> Result<(), String> {
    let json = serde_json::to_string_pretty(settings).map_err(|e| e.to_string())?;
    write_atomic(&settings_path(), &json)
}

// ── Historique ─────────────────────────────────────────────────────────────

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct HistoryEntry {
    pub id: String,
    pub text: String,
    pub provider: String,
    pub model: String,
    pub duration_secs: f32,
    pub created_at: u64,
    pub app_hint: String,
}

impl Default for HistoryEntry {
    fn default() -> Self {
        Self {
            id: String::new(),
            text: String::new(),
            provider: String::new(),
            model: String::new(),
            duration_secs: 0.0,
            created_at: 0,
            app_hint: String::new(),
        }
    }
}

pub const HISTORY_MAX: usize = 300;

pub fn load_history() -> Vec<HistoryEntry> {
    std::fs::read_to_string(history_path())
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

fn save_history(list: &[HistoryEntry]) {
    if let Ok(json) = serde_json::to_string_pretty(list) {
        let _ = write_atomic(&history_path(), &json);
    }
}

pub fn add_history(entry: HistoryEntry) -> Vec<HistoryEntry> {
    let mut list = load_history();
    list.insert(0, entry);
    list.truncate(HISTORY_MAX);
    save_history(&list);
    list
}

pub fn delete_history(id: &str) -> Vec<HistoryEntry> {
    let mut list = load_history();
    list.retain(|e| e.id != id);
    save_history(&list);
    list
}

pub fn clear_history() -> Vec<HistoryEntry> {
    save_history(&[]);
    Vec::new()
}

// ── Position de la bulle ───────────────────────────────────────────────────
// Fichier séparé des réglages : déplacer la bulle ne doit jamais écraser
// les clés API en cours d'édition dans la fenêtre principale.

#[derive(Clone, Copy, Serialize, Deserialize)]
pub struct BubblePos {
    pub x: i32,
    pub y: i32,
}

fn bubble_pos_path() -> PathBuf {
    data_dir().join("bubble-position.json")
}

pub fn load_bubble_pos() -> Option<BubblePos> {
    std::fs::read_to_string(bubble_pos_path())
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
}

pub fn save_bubble_pos(pos: BubblePos) {
    if let Ok(json) = serde_json::to_string(&pos) {
        let _ = write_atomic(&bubble_pos_path(), &json);
    }
}

// ── Temps ──────────────────────────────────────────────────────────────────

pub fn now_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// Date UTC au format AAAA-MM-JJ, pour le compteur de quota journalier.
pub fn today() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let (y, m, d) = civil_from_days((secs / 86_400) as i64);
    format!("{y:04}-{m:02}-{d:02}")
}

// Algorithme de Howard Hinnant, sans dépendance externe.
fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn civil_from_days_dates_connues() {
        assert_eq!(civil_from_days(0), (1970, 1, 1));
        assert_eq!(civil_from_days(20_000), (2024, 10, 4));
        assert_eq!(civil_from_days(20_473), (2026, 1, 20));
    }
}
