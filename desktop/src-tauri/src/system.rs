//! Intégration système : ouvrir un lien, les réglages micro, le dossier de
//! données, et le démarrage automatique. Aucun droit administrateur :
//! tout se fait au niveau de l'utilisateur courant.

use crate::store;

pub fn open_url(url: &str) -> Result<(), String> {
    if !(url.starts_with("https://") || url.starts_with("http://")) {
        return Err("Lien non autorisé.".into());
    }
    spawn_opener(url)
}

fn spawn_opener(target: &str) -> Result<(), String> {
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("cmd")
            .args(["/C", "start", "", target])
            .spawn()
            .map_err(|e| e.to_string())?;
    }
    #[cfg(target_os = "linux")]
    {
        std::process::Command::new("xdg-open")
            .arg(target)
            .spawn()
            .map_err(|e| format!("xdg-open : {e}"))?;
    }
    #[cfg(target_os = "macos")]
    {
        std::process::Command::new("open")
            .arg(target)
            .spawn()
            .map_err(|e| format!("open : {e}"))?;
    }
    #[cfg(not(any(target_os = "windows", target_os = "linux", target_os = "macos")))]
    {
        let _ = target;
    }
    Ok(())
}

/// Ouvre les réglages de confidentialité du micro.
/// Windows : page dédiée. Linux : pas d'équivalent universel, on essaie
/// les panneaux son courants.
#[allow(unreachable_code)]
pub fn open_mic_settings() -> Result<(), String> {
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
        for (program, args) in [
            ("gnome-control-center", vec!["sound"]),
            ("pavucontrol", vec![]),
            ("systemsettings", vec!["kcm_pulseaudio"]),
            ("systemsettings5", vec!["kcm_pulseaudio"]),
        ] {
            if let Some(exe) = crate::insert::which(program) {
                if std::process::Command::new(exe).args(&args).spawn().is_ok() {
                    return Ok(());
                }
            }
        }
        return Err(
            "Aucun panneau de réglages audio trouvé (gnome-control-center, \
             pavucontrol…). Ouvre les paramètres son de ton environnement."
                .into(),
        );
    }
    #[cfg(target_os = "macos")]
    {
        std::process::Command::new("open")
            .arg("x-apple.systempreferences:com.apple.preference.security?Privacy_Microphone")
            .spawn()
            .map_err(|e| e.to_string())?;
        return Ok(());
    }
    #[allow(unreachable_code)]
    Ok(())
}

pub fn open_data_folder() -> Result<(), String> {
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
    #[cfg(target_os = "macos")]
    {
        std::process::Command::new("open")
            .arg(store::data_dir())
            .spawn()
            .map_err(|e| format!("open : {e}"))?;
    }
    Ok(())
}

/// Démarrage automatique, par utilisateur :
/// Windows = clé Run HKCU, Linux = fichier XDG autostart.
#[allow(unreachable_code)]
pub fn set_autostart(enabled: bool) -> Result<(), String> {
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
    #[cfg(target_os = "macos")]
    {
        let home = std::env::var_os("HOME").ok_or("HOME non défini.")?;
        let dir = std::path::PathBuf::from(home).join("Library/LaunchAgents");
        let file = dir.join("com.joynix.joynixscribe.plist");
        if enabled {
            let exe = std::env::current_exe().map_err(|e| e.to_string())?;
            std::fs::create_dir_all(&dir).map_err(|e| format!("Autostart : {e}"))?;
            let content = format!(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n\
                 <!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n\
                 <plist version=\"1.0\"><dict>\
                 <key>Label</key><string>com.joynix.joynixscribe</string>\
                 <key>ProgramArguments</key><array><string>{}</string></array>\
                 <key>RunAtLoad</key><true/></dict></plist>\n",
                exe.display()
            );
            std::fs::write(&file, content).map_err(|e| format!("Autostart : {e}"))?;
        } else {
            let _ = std::fs::remove_file(&file);
        }
        return Ok(());
    }
    #[cfg(not(any(target_os = "windows", target_os = "linux", target_os = "macos")))]
    {
        let _ = enabled;
    }
    Ok(())
}
