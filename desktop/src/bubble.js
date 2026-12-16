// Pilule flottante : vue minimale, le moteur de dictée vit dans la
// fenêtre principale. Clic = dicter/arrêter, glisser = déplacer,
// clic droit = ouvrir la fenêtre principale.

const { invoke } = window.__TAURI__.core;
const { listen } = window.__TAURI__.event;

const pill = document.getElementById("pill");
const label = document.getElementById("label");
const barsEl = document.getElementById("bars");

const BARS = 14;
const levels = new Array(BARS).fill(0);
for (let i = 0; i < BARS; i++) barsEl.appendChild(document.createElement("span"));
const spans = [...barsEl.children];

function pushLevel(level) {
  levels.push(Math.min(1, level * 3.2));
  levels.shift();
  spans.forEach((span, i) => {
    span.style.height = `${3 + levels[i] * 23}px`;
    span.style.opacity = String(0.35 + levels[i] * 0.65);
  });
}
pushLevel(0);

function fmtTime(seconds) {
  const s = Math.max(0, Math.floor(seconds));
  return `${String(Math.floor(s / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`;
}

listen("dictation-state", (event) => {
  const { phase, level, seconds } = event.payload || {};
  pill.classList.toggle("is-recording", phase === "recording");
  if (phase === "recording") {
    label.textContent = fmtTime(seconds || 0);
    pushLevel(level || 0);
  } else if (phase === "transcribing") {
    label.textContent = "…";
    pushLevel(0);
  } else {
    label.textContent = "Dicter";
    pushLevel(0);
  }
});

// Clic vs glisser : au-delà de 5 px, c'est un déplacement de fenêtre.
let downAt = null;
pill.addEventListener("mousedown", (e) => {
  if (e.button !== 0) return;
  downAt = { x: e.screenX, y: e.screenY, dragging: false };
});
pill.addEventListener("mousemove", (e) => {
  if (!downAt || downAt.dragging) return;
  if (Math.hypot(e.screenX - downAt.x, e.screenY - downAt.y) > 5) {
    downAt.dragging = true;
    window.__TAURI__.window.getCurrentWindow().startDragging().catch(() => {});
  }
});
pill.addEventListener("mouseup", (e) => {
  if (e.button !== 0 || !downAt) return;
  const wasDrag = downAt.dragging;
  downAt = null;
  if (!wasDrag) invoke("bubble_toggle").catch(() => {});
});
pill.addEventListener("contextmenu", (e) => {
  e.preventDefault();
  invoke("bubble_open_main").catch(() => {});
});
