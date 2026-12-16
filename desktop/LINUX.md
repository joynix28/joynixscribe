# JoynixScribe sous Linux

Même application que sous Windows (Tauri v2), bulle flottante et
raccourci configurable compris. Ce document couvre les spécificités
Linux : installation, X11 vs Wayland, micro, dépannage.

## Installer

Depuis la release GitHub :

- **AppImage** : `chmod +x JoynixScribe-*.AppImage` puis lancer le
  fichier. Aucune installation, mais FUSE doit être présent (sinon
  `./JoynixScribe-*.AppImage --appimage-extract-and-run`).
- **Debian/Ubuntu** : `sudo apt install ./JoynixScribe-*-amd64.deb`
  (dépendances déclarées : webkit2gtk 4.1, gtk3, appindicator, ALSA,
  xkbcommon).

Compiler soi-même : voir [README.md](./README.md) et `build-linux.sh`.

Données : `~/.config/com.joynix.joynixscribe` (réglages, clés,
historique). Démarrage automatique optionnel via
`~/.config/autostart/joynixscribe.desktop`.

## X11 et Wayland : ce qui change

| Fonction | X11 | Wayland |
|---|---|---|
| Bulle flottante | Toujours au-dessus, déplaçable | Affichée ; « toujours au-dessus » dépend du compositeur (GNOME peut l'ignorer) |
| Raccourci global | Capté partout | Souvent **non capté** quand une app Wayland a le focus (limite du protocole) : utiliser la bulle ou le tray |
| Insertion directe | Frappe synthétique | `wtype` (sway, Hyprland… pas GNOME) ou `ydotool` + démon, sinon copie presse-papiers annoncée |
| Presse-papiers | Natif | Via XWayland ou `wl-copy` si installé |

L'application détecte la session (`WAYLAND_DISPLAY`) et adapte ses
messages d'aide dans les réglages et l'assistant. Elle ne prétend jamais
avoir inséré un texte qu'elle a seulement copié.

### Insertion directe sous Wayland

- Compositeurs wlroots (sway, Hyprland…) : installer `wtype`
  (`sudo apt install wtype`).
- GNOME/KDE et autres : `ydotool` avec son démon `ydotoold` (accès à
  `/dev/uinput`, souvent groupe `input` + règle udev). Sans lui, le texte
  est copié : Ctrl+V pour coller.

## Micro

La capture passe par ALSA (PipeWire est vu via pipewire-alsa, PulseAudio
via son émulation). En cas de souci :

1. Réglages → Micro : vérifier le périphérique choisi et lancer le test
   (la jauge doit bouger).
2. `pavucontrol` ou les paramètres son de l'environnement : micro par
   défaut, niveau d'entrée, application non coupée.
3. Groupe `audio` : `groups` doit le contenir sur les distributions qui
   l'exigent ; sinon `sudo usermod -aG audio $USER` puis rouvrir la
   session.
4. Le bouton « Ouvrir les réglages micro du système » essaie
   `gnome-control-center sound`, `pavucontrol`, puis les réglages KDE.

## Dépannage

- **La bulle passe derrière les fenêtres** : compositeur Wayland qui
  ignore always-on-top (GNOME). Garder la fenêtre principale ouverte ou
  utiliser le tray ; sous X11 le problème ne se pose pas.
- **Le raccourci ne fait rien** : conflit avec le système/une autre app
  (détecté à l'enregistrement dans les réglages), ou session Wayland
  (voir tableau). Changer de combinaison ou utiliser la bulle.
- **Texte copié au lieu d'être inséré** : voir « Insertion directe sous
  Wayland » ci-dessus ; vérifier aussi le mode d'insertion dans les
  réglages.
- **AppImage qui ne démarre pas** : FUSE absent →
  `--appimage-extract-and-run`, ou utiliser le `.deb`.
- **Tray absent** : installer le support appindicator de l'environnement
  (GNOME : extension AppIndicator). L'application fonctionne sans tray :
  bulle, raccourci et fenêtre principale restent disponibles.
