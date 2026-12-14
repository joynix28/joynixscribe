# JoynixScribe desktop — Linux

Le même code Tauri v2 que Windows (`desktop/src` + `desktop/src-tauri`)
tourne sous Linux : fenêtre principale, bulle flottante, tray, dictée,
streaming par segments, historique et réglages sont identiques.

## Construire

```bash
cd desktop
./build-linux.sh          # AppImage + .deb
./build-linux.sh deb      # un seul format
```

Prérequis Ubuntu 24.04 / Debian 12+ :

```bash
sudo apt install build-essential curl wget file libssl-dev \
  libwebkit2gtk-4.1-dev libgtk-3-dev libayatana-appindicator3-dev \
  librsvg2-dev libasound2-dev libxkbcommon-dev
# + Rust stable (rustup) et la CLI Tauri v2 :
cargo install tauri-cli --version "^2" --locked
```

Artefacts : `src-tauri/target/release/bundle/appimage/` et `.../deb/`.
Le `.deb` déclare ses dépendances d'exécution (webkit2gtk 4.1, gtk3,
appindicator pour le tray, ALSA pour le micro, xkbcommon pour la frappe X11).

## Données

`~/.config/com.joynix.joynixscribe/` (ou `$XDG_CONFIG_HOME/...`) :
`settings.json` (clés API incluses), `history.json`, `bubble-position.json`.
Même format que Windows ; l'identifier `com.joynix.joynixscribe` est inchangé.

Démarrage automatique : fichier `~/.config/autostart/joynixscribe.desktop`
créé/supprimé par le réglage « Lancer au démarrage ».

## Limites honnêtes : X11 vs Wayland

| Fonction | X11 | Wayland |
|---|---|---|
| Bulle flottante | toujours au-dessus, déplaçable (transparence selon le compositeur X11) | affichée et déplaçable ; « toujours au-dessus » dépend du compositeur (GNOME peut l'ignorer, sway/Hyprland/KDE l'honorent en général) |
| Raccourci global Ctrl+Alt+Espace | oui | souvent **non capté** quand une app Wayland native a le focus (le plugin passe par XWayland) → utiliser la bulle ou le tray |
| Insertion directe du texte | oui (enigo/X11) | seulement si `wtype` (sway, Hyprland… pas GNOME) ou `ydotool` + démon `ydotoold` sont installés ; sinon **repli presse-papiers** avec message explicite, coller avec Ctrl+V |
| Presse-papiers | arboard/X11 | arboard via XWayland si présent, sinon `wl-copy`/`xclip`/`xsel` s'ils sont installés |
| Micro | ALSA via cpal | idem (PipeWire vu via `pipewire-alsa`, installé par défaut sur Ubuntu) |

La bulle est volontairement **non-focusable** : cliquer dessus ne vole pas le
focus à l'application où le texte doit être inséré. En contrepartie, son
panneau se pilote à la souris ; tout reste accessible au clavier dans la
fenêtre principale (clic droit sur la bulle pour l'ouvrir).

Pour l'insertion directe sous Wayland :

- **sway / Hyprland / wlroots** : `sudo apt install wtype`
- **GNOME / KDE** : `sudo apt install ydotool`, puis faire tourner
  `ydotoold` (accès à `/dev/uinput` requis, voir la doc ydotool).

Sans ces outils, rien n'est perdu : le texte transcrit est copié et
l'application le dit clairement au lieu de faire semblant d'avoir écrit.

## Streaming

Le desktop transcrit **par segments rapides** : dès qu'une pause d'environ
0,7 s est détectée (ou toutes les ~6 s de parole continue), le segment part
chez le fournisseur choisi et le texte s'affiche — et s'insère si
« Insertion automatique » est activée. Le vrai streaming temps réel
(WebSocket Gemini Live) est implémenté côté Android ; le desktop reste en
segments, ce qui garde un seul moteur robuste pour tous les fournisseurs
(Gemini, Groq, Cloudflare, Aperture).
