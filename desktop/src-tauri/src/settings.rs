//! Réglages de l'application et migration douce depuis les versions 2.x/3.0.
//!
//! Compatibilité : même identifier Tauri (`com.joynix.joynixscribe`), même
//! fichier `settings.json`, mêmes noms de champs qu'avant. Les champs
//! nouveaux ont une valeur par défaut (`#[serde(default)]` sur la struct),
//! donc un ancien fichier se relit sans perdre les clés API.

use serde::{Deserialize, Serialize};

/// Modèle Gemini par défaut (doc AI Studio vérifiée le 2026-12-14) :
/// `gemini-2.5-flash` est déprécié et routé vers ce modèle lite.
pub const DEFAULT_GEMINI_MODEL: &str = "gemini-3.5-flash-lite";
pub const DEFAULT_GROQ_MODEL: &str = "whisper-large-v3-turbo";
pub const DEFAULT_CF_MODEL: &str = "@cf/openai/whisper-large-v3-turbo";
pub const DEFAULT_HOTKEY: &str = "Ctrl+Alt+Space";
pub const DEFAULT_PROMPT: &str = "Transcris fidèlement la dictée. Corrige la ponctuation et les \
                                  majuscules, ne résume pas, n'ajoute aucun commentaire.";

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    // ── Fournisseur et clés ──────────────────────────────────────────────
    pub provider: String,
    pub gemini_key: String,
    pub gemini_model: String,
    pub groq_key: String,
    pub groq_model: String,
    pub cf_key: String,
    pub cf_model: String,
    pub language: String,
    pub prompt: String,
    /// Streaming par segments (texte au fil de l'eau) ou dictée classique.
    pub streaming: bool,
    /// Secours Aperture (sans clé) si le fournisseur principal échoue.
    pub aperture_fallback: bool,

    // ── Insertion ────────────────────────────────────────────────────────
    /// Ancien champ 2.x/3.0 (« taper automatiquement »). Conservé pour la
    /// compatibilité et synchronisé avec `insert_enabled`/`insert_mode`.
    pub auto_type: bool,
    /// Insérer le texte dans l'application active après dictée externe
    /// (raccourci / bulle). Nouveau en 3.1.
    pub insert_enabled: bool,
    /// "type" (frappe synthétique) ou "clipboard" (presse-papiers + Ctrl+V).
    pub insert_mode: String,

    // ── Interface ────────────────────────────────────────────────────────
    /// Ancien champ (thème clair/sombre). La 3.1 assume un thème sombre
    /// unique ; le champ est conservé pour ne pas casser les anciens
    /// fichiers, mais il n'est plus utilisé.
    pub theme: String,
    pub always_on_top: bool,
    pub bubble_enabled: bool,
    pub autostart: bool,
    pub close_to_tray: bool,

    // ── Raccourci global ─────────────────────────────────────────────────
    pub hotkey: String,
    /// Nouveau en 3.1 : permet de désactiver complètement le raccourci.
    pub hotkey_enabled: bool,

    // ── Micro ────────────────────────────────────────────────────────────
    /// Nom du périphérique d'entrée choisi ; vide = micro par défaut du
    /// système. Nouveau en 3.1.
    pub mic_device: String,

    // ── Assistant de premier lancement ───────────────────────────────────
    /// Nouveau en 3.1. Les utilisateurs déjà configurés (clé présente)
    /// sont marqués comme ayant terminé l'assistant par la migration.
    pub onboarding_done: bool,

    // ── Compteur journalier ──────────────────────────────────────────────
    pub daily_limit: u32,
    pub used_today: u32,
    pub usage_day: String,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            provider: "Gemini".into(),
            gemini_key: String::new(),
            gemini_model: DEFAULT_GEMINI_MODEL.into(),
            groq_key: String::new(),
            groq_model: DEFAULT_GROQ_MODEL.into(),
            cf_key: String::new(),
            cf_model: DEFAULT_CF_MODEL.into(),
            language: "fr".into(),
            prompt: DEFAULT_PROMPT.into(),
            streaming: true,
            aperture_fallback: true,
            auto_type: true,
            insert_enabled: true,
            insert_mode: "type".into(),
            theme: "dark".into(),
            always_on_top: false,
            bubble_enabled: true,
            autostart: false,
            close_to_tray: true,
            hotkey: DEFAULT_HOTKEY.into(),
            hotkey_enabled: true,
            mic_device: String::new(),
            onboarding_done: false,
            daily_limit: 0,
            used_today: 0,
            usage_day: String::new(),
        }
    }
}

impl Settings {
    /// Vrai si une clé (ou le fournisseur sans clé) est déjà configurée.
    pub fn is_configured(&self) -> bool {
        self.provider == "Aperture"
            || !self.gemini_key.trim().is_empty()
            || !self.groq_key.trim().is_empty()
            || !self.cf_key.trim().is_empty()
    }
}

/// Migration douce, idempotente. Renvoie `true` si quelque chose a changé
/// (l'appelant persiste alors le fichier).
///
/// `file_existed` distingue une vraie première installation d'un ancien
/// fichier relu : sans lui, impossible de savoir si `insert_enabled`
/// (absent des anciens fichiers, donc `true` par défaut serde… non :
/// `#[serde(default)]` au niveau struct remplit les champs manquants avec
/// `Settings::default()`, donc `true`) doit reprendre l'ancien `auto_type`.
pub fn migrate(settings: &mut Settings, file_existed: bool) -> bool {
    let mut changed = false;

    // Modèle Gemini déprécié → modèle actuel. Ne touche pas aux autres
    // modèles choisis explicitement.
    match settings.gemini_model.trim() {
        "" | "gemini-2.5-flash" | "gemini-2.5-pro" => {
            settings.gemini_model = DEFAULT_GEMINI_MODEL.into();
            changed = true;
        }
        _ => {}
    }
    if settings.groq_model.trim().is_empty() {
        settings.groq_model = DEFAULT_GROQ_MODEL.into();
        changed = true;
    }
    if settings.cf_model.trim().is_empty() {
        settings.cf_model = DEFAULT_CF_MODEL.into();
        changed = true;
    }
    if settings.hotkey.trim().is_empty() {
        settings.hotkey = DEFAULT_HOTKEY.into();
        settings.hotkey_enabled = true;
        changed = true;
    }
    if settings.insert_mode != "type" && settings.insert_mode != "clipboard" {
        settings.insert_mode = "type".into();
        changed = true;
    }

    if file_existed && !settings.onboarding_done && settings.is_configured() {
        // Utilisateur existant déjà configuré : pas d'assistant imposé.
        // `insert_enabled` reprend l'ancien comportement `auto_type` :
        // les anciens fichiers n'ont pas ce champ, sa valeur relue est
        // donc le défaut (true), pas un choix de l'utilisateur.
        settings.onboarding_done = true;
        settings.insert_enabled = settings.auto_type;
        changed = true;
    }

    // Garder l'ancien champ cohérent pour un éventuel retour arrière.
    let legacy = settings.insert_enabled && settings.insert_mode == "type";
    if settings.auto_type != legacy {
        settings.auto_type = legacy;
        changed = true;
    }

    changed
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ancien_fichier_2x_se_relit_sans_perte() {
        // Format 2.x : pas de bubble_enabled, pas de champs 3.1.
        let json = r#"{
            "provider": "Groq",
            "gemini_key": "cle-gemini",
            "gemini_model": "gemini-2.5-flash",
            "groq_key": "cle-groq",
            "groq_model": "whisper-large-v3-turbo",
            "cf_key": "",
            "cf_model": "@cf/openai/whisper-large-v3-turbo",
            "language": "fr",
            "prompt": "Transcris.",
            "streaming": false,
            "aperture_fallback": true,
            "auto_type": false,
            "theme": "light",
            "always_on_top": false,
            "autostart": false,
            "close_to_tray": false,
            "hotkey": "Ctrl+Alt+Space",
            "daily_limit": 0,
            "used_today": 3,
            "usage_day": "2026-12-14"
        }"#;
        let mut s: Settings = serde_json::from_str(json).expect("ancien format lisible");
        assert_eq!(s.groq_key, "cle-groq");
        assert!(s.bubble_enabled, "défaut 3.0 conservé");

        assert!(migrate(&mut s, true));
        assert_eq!(s.gemini_model, DEFAULT_GEMINI_MODEL, "modèle déprécié migré");
        assert!(s.onboarding_done, "utilisateur configuré : pas d'assistant");
        assert!(!s.insert_enabled, "reprend l'ancien auto_type=false");
        assert!(!s.streaming, "choix existant respecté");
        assert_eq!(s.used_today, 3);
    }

    #[test]
    fn premiere_installation_garde_assistant_et_defauts() {
        let mut s = Settings::default();
        migrate(&mut s, false);
        assert!(!s.onboarding_done);
        assert!(s.insert_enabled);
        assert_eq!(s.insert_mode, "type");
        assert!(s.hotkey_enabled);
        assert_eq!(s.hotkey, DEFAULT_HOTKEY);
    }

    #[test]
    fn migration_idempotente() {
        let mut s = Settings::default();
        s.gemini_key = "x".into();
        migrate(&mut s, true);
        assert!(!migrate(&mut s, true), "deuxième passage sans changement");
    }

    #[test]
    fn modele_explicite_respecte() {
        let mut s = Settings::default();
        s.gemini_model = "gemini-3.5-flash".into();
        migrate(&mut s, false);
        assert_eq!(s.gemini_model, "gemini-3.5-flash");
    }
}
