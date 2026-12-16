//! Fusion des segments de streaming, sans doublon.
//!
//! En streaming, chaque segment est transcrit indépendamment et inséré au
//! fil de l'eau. Deux risques : répéter la fin du segment précédent (les
//! modèles « recollent » parfois) et perdre l'espacement/ponctuation.
//! `merge_segment` renvoie le texte complet fusionné et le **delta** à
//! insérer dans l'application active (rien si le segment n'apporte rien).

use serde::Serialize;

#[derive(Serialize)]
pub struct MergeResult {
    pub merged: String,
    pub delta: String,
}

fn normalize_word(word: &str) -> String {
    word.trim_matches(|c: char| !c.is_alphanumeric())
        .to_lowercase()
}

/// Fusionne `segment` à la suite de `existing`.
pub fn merge_segment(existing: &str, segment: &str) -> MergeResult {
    let segment = segment.trim();
    if segment.is_empty() {
        return MergeResult {
            merged: existing.to_string(),
            delta: String::new(),
        };
    }
    if existing.trim().is_empty() {
        return MergeResult {
            merged: segment.to_string(),
            delta: segment.to_string(),
        };
    }

    // Chevauchement de mots : si le segment commence par les derniers mots
    // déjà écrits (jusqu'à 6), on ne réinsère pas cette partie.
    let existing_words: Vec<&str> = existing.split_whitespace().collect();
    let segment_words: Vec<&str> = segment.split_whitespace().collect();
    let max_overlap = existing_words.len().min(segment_words.len()).min(6);
    let mut overlap = 0;
    for n in (1..=max_overlap).rev() {
        let tail: Vec<String> = existing_words[existing_words.len() - n..]
            .iter()
            .map(|w| normalize_word(w))
            .collect();
        let head: Vec<String> = segment_words[..n]
            .iter()
            .map(|w| normalize_word(w))
            .collect();
        if tail == head && tail.iter().all(|w| !w.is_empty()) {
            overlap = n;
            break;
        }
    }

    let rest = segment_words[overlap..].join(" ");
    if rest.is_empty() {
        return MergeResult {
            merged: existing.to_string(),
            delta: String::new(),
        };
    }

    // Espacement : un espace, sauf si le texte existant finit déjà par un
    // espace ou un saut de ligne.
    let needs_space = !existing.ends_with([' ', '\n', '\t']);
    let delta = if needs_space {
        format!(" {rest}")
    } else {
        rest
    };
    MergeResult {
        merged: format!("{existing}{delta}"),
        delta,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn premier_segment() {
        let r = merge_segment("", "Bonjour tout le monde.");
        assert_eq!(r.merged, "Bonjour tout le monde.");
        assert_eq!(r.delta, "Bonjour tout le monde.");
    }

    #[test]
    fn segments_successifs_avec_espace() {
        let r = merge_segment("Bonjour tout le monde.", "Comment allez-vous ?");
        assert_eq!(r.merged, "Bonjour tout le monde. Comment allez-vous ?");
        assert_eq!(r.delta, " Comment allez-vous ?");
    }

    #[test]
    fn chevauchement_non_repete() {
        let r = merge_segment(
            "Je vais au marché demain matin",
            "demain matin pour acheter du pain.",
        );
        assert_eq!(r.merged, "Je vais au marché demain matin pour acheter du pain.");
        assert_eq!(r.delta, " pour acheter du pain.");
    }

    #[test]
    fn segment_entierement_doublon() {
        let r = merge_segment("Bonjour tout le monde.", "tout le monde.");
        assert_eq!(r.merged, "Bonjour tout le monde.");
        assert_eq!(r.delta, "");
    }

    #[test]
    fn segment_vide() {
        let r = merge_segment("Texte.", "   ");
        assert_eq!(r.merged, "Texte.");
        assert_eq!(r.delta, "");
    }

    #[test]
    fn ponctuation_ignoree_dans_chevauchement() {
        let r = merge_segment("On se voit demain, promis.", "promis. À demain !");
        assert_eq!(r.merged, "On se voit demain, promis. À demain !");
    }
}
