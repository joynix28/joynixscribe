//! Raccourci global configurable : parsing et validation.
//!
//! Format stocké, lisible : `Ctrl+Alt+Space`, `Ctrl+Shift+D`, `F9`…
//! L'interface capture les touches et produit ce format ; ce module le
//! transforme en `Shortcut` du plugin global-shortcut et refuse les
//! combinaisons dangereuses (une lettre seule volerait la frappe partout).

use tauri_plugin_global_shortcut::{Code, Modifiers, Shortcut};

/// Parse un raccourci. Erreur rédigée pour l'utilisateur.
pub fn parse(spec: &str) -> Result<Shortcut, String> {
    let mut modifiers = Modifiers::empty();
    let mut code: Option<Code> = None;

    for part in spec.split('+') {
        let token = part.trim();
        if token.is_empty() {
            return Err(format!("Raccourci incomplet : « {spec} »."));
        }
        match token.to_ascii_lowercase().as_str() {
            "ctrl" | "control" => modifiers |= Modifiers::CONTROL,
            "alt" => modifiers |= Modifiers::ALT,
            "shift" | "maj" => modifiers |= Modifiers::SHIFT,
            "super" | "meta" | "win" | "cmd" | "command" => modifiers |= Modifiers::SUPER,
            _ => {
                if code.is_some() {
                    return Err(format!(
                        "Raccourci « {spec} » : une seule touche principale à la fois."
                    ));
                }
                code = Some(parse_code(token).ok_or_else(|| {
                    format!("Touche « {token} » non prise en charge pour le raccourci.")
                })?);
            }
        }
    }

    let code = code.ok_or_else(|| {
        format!("Raccourci « {spec} » : il manque la touche principale (ex. Espace, D, F9).")
    })?;

    // Une touche seule n'est acceptable que pour les touches de fonction :
    // sinon le raccourci volerait cette touche dans toutes les applications.
    let is_function = matches!(
        code,
        Code::F1 | Code::F2 | Code::F3 | Code::F4 | Code::F5 | Code::F6 | Code::F7
            | Code::F8 | Code::F9 | Code::F10 | Code::F11 | Code::F12
    );
    if modifiers.is_empty() && !is_function {
        return Err(
            "Ajoute au moins un modificateur (Ctrl, Alt, Maj) : une touche seule \
             bloquerait cette touche dans toutes tes applications."
                .into(),
        );
    }

    Ok(Shortcut::new(
        if modifiers.is_empty() {
            None
        } else {
            Some(modifiers)
        },
        code,
    ))
}

fn parse_code(token: &str) -> Option<Code> {
    let upper = token.to_ascii_uppercase();
    // Lettres et chiffres : "D", "7", ou formes DOM "KeyD" / "Digit7".
    let single = |s: &str| s.chars().next().filter(|_| s.chars().count() == 1);
    if let Some(c) = single(&upper) {
        if c.is_ascii_alphabetic() {
            return letter_code(c);
        }
        if c.is_ascii_digit() {
            return digit_code(c);
        }
    }
    if let Some(rest) = upper.strip_prefix("KEY") {
        if let Some(c) = single(rest) {
            return letter_code(c);
        }
    }
    if let Some(rest) = upper.strip_prefix("DIGIT") {
        if let Some(c) = single(rest) {
            return digit_code(c);
        }
    }
    Some(match upper.as_str() {
        "SPACE" | "ESPACE" => Code::Space,
        "ENTER" | "ENTREE" | "ENTRÉE" | "RETURN" => Code::Enter,
        "ESCAPE" | "ESC" | "ECHAP" => Code::Escape,
        "TAB" => Code::Tab,
        "BACKSPACE" => Code::Backspace,
        "DELETE" | "SUPPR" => Code::Delete,
        "INSERT" => Code::Insert,
        "HOME" => Code::Home,
        "END" | "FIN" => Code::End,
        "PAGEUP" => Code::PageUp,
        "PAGEDOWN" => Code::PageDown,
        "ARROWUP" | "UP" => Code::ArrowUp,
        "ARROWDOWN" | "DOWN" => Code::ArrowDown,
        "ARROWLEFT" | "LEFT" => Code::ArrowLeft,
        "ARROWRIGHT" | "RIGHT" => Code::ArrowRight,
        "MINUS" => Code::Minus,
        "EQUAL" => Code::Equal,
        "COMMA" => Code::Comma,
        "PERIOD" => Code::Period,
        "SLASH" => Code::Slash,
        "BACKSLASH" => Code::Backslash,
        "SEMICOLON" => Code::Semicolon,
        "QUOTE" => Code::Quote,
        "BACKQUOTE" => Code::Backquote,
        "BRACKETLEFT" => Code::BracketLeft,
        "BRACKETRIGHT" => Code::BracketRight,
        "F1" => Code::F1,
        "F2" => Code::F2,
        "F3" => Code::F3,
        "F4" => Code::F4,
        "F5" => Code::F5,
        "F6" => Code::F6,
        "F7" => Code::F7,
        "F8" => Code::F8,
        "F9" => Code::F9,
        "F10" => Code::F10,
        "F11" => Code::F11,
        "F12" => Code::F12,
        _ => return None,
    })
}

fn letter_code(c: char) -> Option<Code> {
    Some(match c {
        'A' => Code::KeyA, 'B' => Code::KeyB, 'C' => Code::KeyC, 'D' => Code::KeyD,
        'E' => Code::KeyE, 'F' => Code::KeyF, 'G' => Code::KeyG, 'H' => Code::KeyH,
        'I' => Code::KeyI, 'J' => Code::KeyJ, 'K' => Code::KeyK, 'L' => Code::KeyL,
        'M' => Code::KeyM, 'N' => Code::KeyN, 'O' => Code::KeyO, 'P' => Code::KeyP,
        'Q' => Code::KeyQ, 'R' => Code::KeyR, 'S' => Code::KeyS, 'T' => Code::KeyT,
        'U' => Code::KeyU, 'V' => Code::KeyV, 'W' => Code::KeyW, 'X' => Code::KeyX,
        'Y' => Code::KeyY, 'Z' => Code::KeyZ,
        _ => return None,
    })
}

fn digit_code(c: char) -> Option<Code> {
    Some(match c {
        '0' => Code::Digit0, '1' => Code::Digit1, '2' => Code::Digit2,
        '3' => Code::Digit3, '4' => Code::Digit4, '5' => Code::Digit5,
        '6' => Code::Digit6, '7' => Code::Digit7, '8' => Code::Digit8,
        '9' => Code::Digit9,
        _ => return None,
    })
}

/// Forme d'affichage française : `Ctrl+Alt+Space` → `Ctrl + Alt + Espace`.
pub fn display(spec: &str) -> String {
    spec.split('+')
        .map(|part| match part.trim().to_ascii_lowercase().as_str() {
            "space" => "Espace".to_string(),
            "shift" => "Maj".to_string(),
            "super" | "meta" | "win" => "Win".to_string(),
            "enter" => "Entrée".to_string(),
            "escape" => "Échap".to_string(),
            other => {
                let mut chars = other.chars();
                match chars.next() {
                    Some(first) => first.to_ascii_uppercase().to_string() + chars.as_str(),
                    None => String::new(),
                }
            }
        })
        .collect::<Vec<_>>()
        .join(" + ")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_defaut() {
        let s = parse("Ctrl+Alt+Space").expect("défaut valide");
        assert_eq!(s.key, Code::Space);
        assert!(s.mods.contains(Modifiers::CONTROL));
        assert!(s.mods.contains(Modifiers::ALT));
    }

    #[test]
    fn parse_lettre_et_fonction() {
        assert_eq!(parse("Ctrl+Shift+D").unwrap().key, Code::KeyD);
        assert_eq!(parse("F9").unwrap().key, Code::F9);
        assert_eq!(parse("ctrl+alt+KeyM").unwrap().key, Code::KeyM);
    }

    #[test]
    fn refuse_touche_seule() {
        assert!(parse("D").is_err());
        assert!(parse("Space").is_err());
        assert!(parse("Ctrl+Alt").is_err());
        assert!(parse("").is_err());
        assert!(parse("Ctrl+Alt+ToucheInconnue").is_err());
    }

    #[test]
    fn affichage_francais() {
        assert_eq!(display("Ctrl+Alt+Space"), "Ctrl + Alt + Espace");
        assert_eq!(display("Ctrl+Shift+D"), "Ctrl + Maj + D");
    }
}
