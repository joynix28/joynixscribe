// JoynixScribe desktop 3.1 — fenêtre principale.
// Un seul moteur de dictée ici ; la bulle et le raccourci global envoient
// l'événement "toggle-dictation", l'état repart vers la bulle par la
// commande dictation_state.

const { invoke } = window.__TAURI__.core;
const { listen } = window.__TAURI__.event;

const $ = (id) => document.getElementById(id);
const els = {
  version: $("app-version"),
  tabHome: $("tab-home"),
  tabSettings: $("tab-settings"),
  viewHome: $("view-home"),
  viewSettings: $("view-settings"),
  status: $("status"),
  micBtn: $("mic-btn"),
  wave: $("wave"),
  timer: $("timer"),
  homeHint: $("home-hint"),
  transcript: $("transcript"),
  insertNote: $("insert-note"),
  historyList: $("history-list"),
  historyEmpty: $("history-empty"),
  saveNote: $("save-note"),
};

let settings = null;      // réglages courants (miroir du fichier)
let appInfo = null;
let saveTimer = null;

// ── Utilitaires ────────────────────────────────────────────────────────────

function fmtTime(seconds) {
  const s = Math.max(0, Math.floor(seconds));
  return `${String(Math.floor(s / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`;
}

function setStatus(text, kind = "") {
  els.status.textContent = text;
  els.status.className = `status${kind ? ` is-${kind}` : ""}`;
}

function hotkeyLabel() {
  if (!settings?.hotkey_enabled) return null;
  return settings.hotkey
    .split("+")
    .map((p) => ({ Space: "Espace", Shift: "Maj", Super: "Win", Enter: "Entrée", Escape: "Échap" }[p.trim()] || p.trim()))
    .join(" + ");
}

function updateHint() {
  const parts = [];
  const hk = hotkeyLabel();
  if (hk) parts.push(`${hk} pour dicter depuis n'importe quelle application`);
  if (settings?.bubble_enabled) parts.push("ou clique la bulle flottante");
  els.homeHint.textContent = parts.join(", ") || "Clique le micro pour dicter.";
}

// ── Waveform ───────────────────────────────────────────────────────────────

const WAVE_BARS = 30;
const waveLevels = new Array(WAVE_BARS).fill(0);
for (let i = 0; i < WAVE_BARS; i++) els.wave.appendChild(document.createElement("span"));
const waveSpans = [...els.wave.children];

function pushLevel(level) {
  waveLevels.push(Math.min(1, level * 3.2));
  waveLevels.shift();
  waveSpans.forEach((span, i) => {
    span.style.height = `${4 + waveLevels[i] * 40}px`;
    span.style.opacity = String(0.35 + waveLevels[i] * 0.65);
  });
}
pushLevel(0);

// ── Réglages : lecture / écriture ──────────────────────────────────────────

async function saveSettings(note = "Réglages enregistrés.") {
  settings = await invoke("save_settings", { settings });
  els.saveNote.textContent = note;
  updateHint();
  syncProviderFields();
}

function queueSave() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => {
    collectSettings();
    saveSettings().catch((e) => { els.saveNote.textContent = String(e); });
  }, 450);
}

function syncProviderFields() {
  document.querySelectorAll("[data-provider]").forEach((block) => {
    block.hidden = block.dataset.provider !== settings.provider;
  });
}

function fillSettingsForm() {
  $("set-provider").value = settings.provider;
  $("set-gemini-key").value = settings.gemini_key;
  $("set-gemini-model").value = settings.gemini_model;
  $("set-groq-key").value = settings.groq_key;
  $("set-groq-model").value = settings.groq_model;
  $("set-cf-key").value = settings.cf_key;
  $("set-cf-model").value = settings.cf_model;
  $("set-language").value = settings.language;
  $("set-prompt").value = settings.prompt;
  $("set-streaming").checked = settings.streaming;
  $("set-aperture").checked = settings.aperture_fallback;
  $("set-hotkey-enabled").checked = settings.hotkey_enabled;
  $("btn-hotkey").textContent = hotkeyLabel() || "Aucun";
  $("set-bubble").checked = settings.bubble_enabled;
  $("set-insert-enabled").checked = settings.insert_enabled;
  $("set-insert-mode").value = settings.insert_mode;
  $("set-autostart").checked = settings.autostart;
  $("set-close-tray").checked = settings.close_to_tray;
  $("set-always-top").checked = settings.always_on_top;
  $("set-daily-limit").value = settings.daily_limit;
  syncProviderFields();
  updateUsage(settings.used_today, settings.daily_limit);
  updateHint();
}

function collectSettings() {
  settings.provider = $("set-provider").value;
  settings.gemini_key = $("set-gemini-key").value.trim();
  settings.gemini_model = $("set-gemini-model").value;
  settings.groq_key = $("set-groq-key").value.trim();
  settings.groq_model = $("set-groq-model").value;
  settings.cf_key = $("set-cf-key").value.trim();
  settings.cf_model = $("set-cf-model").value.trim();
  settings.language = $("set-language").value;
  settings.prompt = $("set-prompt").value;
  settings.streaming = $("set-streaming").checked;
  settings.aperture_fallback = $("set-aperture").checked;
  settings.bubble_enabled = $("set-bubble").checked;
  settings.insert_enabled = $("set-insert-enabled").checked;
  settings.insert_mode = $("set-insert-mode").value;
  settings.autostart = $("set-autostart").checked;
  settings.close_to_tray = $("set-close-tray").checked;
  settings.always_on_top = $("set-always-top").checked;
  settings.daily_limit = Math.max(0, parseInt($("set-daily-limit").value, 10) || 0);
}

function updateUsage(used, limit) {
  $("usage-label").textContent = limit > 0
    ? `${used} / ${limit} dictées aujourd'hui`
    : `${used} dictée${used > 1 ? "s" : ""} aujourd'hui`;
}

// ── Historique ─────────────────────────────────────────────────────────────

function renderHistory(result) {
  const { history } = result;
  updateUsage(result.used_today, result.daily_limit);
  els.historyEmpty.hidden = history.length > 0;
  els.historyList.innerHTML = "";
  for (const entry of history) {
    const li = document.createElement("li");
    const text = document.createElement("div");
    text.className = "history-text";
    text.textContent = entry.text;
    const meta = document.createElement("div");
    meta.className = "history-meta";
    const date = new Date(entry.created_at);
    meta.textContent = `${date.toLocaleDateString("fr-FR")} ${date.toLocaleTimeString("fr-FR", { hour: "2-digit", minute: "2-digit" })} · ${entry.provider}`;
    const copy = document.createElement("button");
    copy.className = "btn btn-ghost btn-small";
    copy.textContent = "Copier";
    copy.addEventListener("click", () => invoke("copy_text", { text: entry.text }));
    const del = document.createElement("button");
    del.className = "btn btn-ghost btn-small";
    del.textContent = "Supprimer";
    del.addEventListener("click", async () => {
      renderHistory(await invoke("history_delete", { id: entry.id }));
    });
    li.append(text, meta, copy, del);
    els.historyList.appendChild(li);
  }
}

// ── Moteur de dictée ───────────────────────────────────────────────────────
// origin : "internal" (bouton de la fenêtre / test assistant : le texte
// reste ici), "external" (raccourci / bulle : insertion dans l'app active
// si activée dans les réglages).

const dictation = {
  phase: "idle", // idle | recording | transcribing
  origin: "internal",
  startedAt: 0,
  pollTimer: null,
  fullText: "",
  provider: "",
  model: "",
  segmentBusy: false,
  segmentStartAt: 0,
  lastSpeechAt: 0,
  speechSeen: false,
  noiseFloor: 0.004,
  onText: null, // callback optionnel (zone de test de l'assistant)
};

function emitBubbleState(level = 0) {
  const seconds = dictation.phase === "idle"
    ? 0
    : (Date.now() - dictation.startedAt) / 1000;
  invoke("dictation_state", {
    payload: { phase: dictation.phase, level, seconds },
  }).catch(() => {});
}

async function toggleDictation(origin) {
  if (dictation.phase === "recording") {
    await stopDictation();
  } else if (dictation.phase === "idle") {
    await startDictation(origin);
  }
}

async function startDictation(origin, onText = null) {
  try {
    collectSettingsSafe();
    await invoke("save_settings", { settings });
    await invoke("record_start");
  } catch (e) {
    setStatus(String(e), "error");
    if (origin === "external") {
      // L'erreur doit se voir même si la fenêtre est masquée : on l'ouvre.
      showView("home");
      window.__TAURI__.window.getCurrentWindow().show().catch(() => {});
    }
    throw e;
  }
  dictation.phase = "recording";
  dictation.origin = origin;
  dictation.onText = onText;
  dictation.startedAt = Date.now();
  dictation.segmentStartAt = Date.now();
  dictation.lastSpeechAt = Date.now();
  dictation.speechSeen = false;
  dictation.noiseFloor = 0.004;
  dictation.segmentBusy = false;
  dictation.fullText = "";
  dictation.provider = settings.provider;
  dictation.model = "";
  els.transcript.value = "";
  els.insertNote.textContent = "";
  els.micBtn.classList.add("is-recording");
  setStatus(settings.streaming ? "Je t'écoute… le texte arrive au fil de l'eau." : "Je t'écoute…", "recording");
  dictation.pollTimer = setInterval(pollDictation, 90);
  emitBubbleState();
}

function collectSettingsSafe() {
  // Le formulaire réglages n'est pas forcément rempli (assistant).
  try { collectSettings(); } catch { /* réglages déjà en mémoire */ }
}

async function pollDictation() {
  let status;
  try {
    status = await invoke("record_status");
  } catch {
    return;
  }
  pushLevel(status.level);
  els.timer.textContent = fmtTime(status.seconds);
  emitBubbleState(status.level);

  if (!settings.streaming || dictation.phase !== "recording") return;
  const now = Date.now();
  // Seuil adaptatif : le bruit de fond (ventilateur, pièce) ne doit pas
  // être pris pour de la parole, sinon le silence n'est jamais détecté
  // et la fin de phrase n'arrive qu'en stoppant la dictée.
  const speechThreshold = Math.max(0.012, dictation.noiseFloor * 2.4);
  if (status.level > speechThreshold) {
    dictation.speechSeen = true;
    dictation.lastSpeechAt = now;
  } else {
    // Le plancher de bruit suit lentement les niveaux bas.
    dictation.noiseFloor =
      dictation.noiseFloor * 0.92 + Math.min(status.level, speechThreshold) * 0.08;
  }
  const segmentMs = now - dictation.segmentStartAt;
  const silenceMs = now - dictation.lastSpeechAt;
  const shouldFlush =
    !dictation.segmentBusy &&
    dictation.speechSeen &&
    segmentMs > 900 &&
    // Silence court, ou envoi forcé toutes les ~6 s même sans pause :
    // le texte ne doit jamais attendre l'arrêt de la dictée.
    (silenceMs > 600 || segmentMs > 6000);
  if (shouldFlush) flushSegment();
}

async function flushSegment() {
  dictation.segmentBusy = true;
  try {
    const snap = await invoke("record_snapshot", { overlapSecs: 0.05 });
    if (!snap.wav_b64) return;
    const result = await transcribeAndMerge(snap.wav_b64);
    if (result) await invoke("record_commit", { upTo: snap.end });
  } catch (e) {
    // Pas de commit : l'audio sera réessayé / inclus dans la queue finale.
    setStatus(`Segment en attente (${e})`, "recording");
    dictation.lastSpeechAt = Date.now();
  } finally {
    dictation.segmentBusy = false;
    dictation.segmentStartAt = Date.now();
    dictation.speechSeen = false;
  }
}

async function transcribeAndMerge(wavB64) {
  const result = await invoke("transcribe", { wavB64 });
  dictation.provider = result.provider;
  dictation.model = result.model;
  const merged = await invoke("merge", {
    existing: dictation.fullText,
    segment: result.text,
  });
  dictation.fullText = merged.merged;
  els.transcript.value = dictation.fullText;
  els.transcript.scrollTop = els.transcript.scrollHeight;
  if (dictation.onText) dictation.onText(dictation.fullText);
  if (merged.delta && dictation.origin === "external" && settings.insert_enabled) {
    const inserted = await invoke("insert_text", {
      text: merged.delta,
      mode: settings.insert_mode,
    });
    els.insertNote.textContent = inserted.message;
  }
  return result;
}

async function stopDictation() {
  if (dictation.phase !== "recording") return;
  dictation.phase = "transcribing";
  clearInterval(dictation.pollTimer);
  els.micBtn.classList.remove("is-recording");
  setStatus("Transcription…");
  emitBubbleState();
  try {
    // Laisser un segment en vol se terminer avant la queue finale.
    while (dictation.segmentBusy) {
      await new Promise((r) => setTimeout(r, 120));
    }
    const stopped = await invoke("record_stop");
    if (stopped.wav_b64 && stopped.seconds > 0.35) {
      try {
        await transcribeAndMerge(stopped.wav_b64);
      } catch (e) {
        if (!dictation.fullText) throw e;
        setStatus(`Fin de dictée non transcrite (${e})`, "error");
      }
    }
    if (dictation.fullText.trim()) {
      renderHistory(await invoke("history_add", {
        text: dictation.fullText.trim(),
        provider: dictation.provider || settings.provider,
        model: dictation.model || "",
        durationSecs: stopped.total_seconds,
      }));
      setStatus("Terminé.");
    } else {
      setStatus("Aucune parole détectée. Réessaie en parlant un peu plus fort.", "error");
    }
  } catch (e) {
    setStatus(String(e), "error");
  } finally {
    dictation.phase = "idle";
    dictation.onText = null;
    els.timer.textContent = "00:00";
    pushLevel(0);
    emitBubbleState();
  }
}

async function cancelDictation() {
  if (dictation.phase !== "recording") return;
  clearInterval(dictation.pollTimer);
  await invoke("record_cancel").catch(() => {});
  dictation.phase = "idle";
  els.micBtn.classList.remove("is-recording");
  els.timer.textContent = "00:00";
  setStatus("Dictée annulée.");
  emitBubbleState();
}

// ── Navigation ─────────────────────────────────────────────────────────────

function showView(name) {
  els.viewHome.hidden = name !== "home";
  els.viewSettings.hidden = name !== "settings";
  els.tabHome.classList.toggle("is-active", name === "home");
  els.tabSettings.classList.toggle("is-active", name === "settings");
}
els.tabHome.addEventListener("click", () => showView("home"));
els.tabSettings.addEventListener("click", () => showView("settings"));

els.micBtn.addEventListener("click", () => toggleDictation("internal").catch(() => {}));
document.addEventListener("keydown", (e) => {
  if (e.key === "Escape" && dictation.phase === "recording") cancelDictation();
});

$("btn-copy").addEventListener("click", async () => {
  if (!els.transcript.value.trim()) return;
  await invoke("copy_text", { text: els.transcript.value });
  els.insertNote.textContent = "Texte copié.";
});
$("btn-insert").addEventListener("click", async () => {
  const text = els.transcript.value.trim();
  if (!text) return;
  // Masquer d'abord pour rendre le focus à l'application cible.
  await invoke("hide_main").catch(() => {});
  await new Promise((r) => setTimeout(r, 280));
  try {
    const result = await invoke("insert_text", { text, mode: settings.insert_mode });
    els.insertNote.textContent = result.message;
  } catch (e) {
    els.insertNote.textContent = String(e);
  }
});
$("btn-clear").addEventListener("click", () => {
  els.transcript.value = "";
  els.insertNote.textContent = "";
});
$("btn-history-clear").addEventListener("click", async () => {
  renderHistory(await invoke("history_clear"));
});

// ── Réglages : événements ──────────────────────────────────────────────────

const settingInputs = [
  "set-provider", "set-gemini-key", "set-gemini-model", "set-groq-key",
  "set-groq-model", "set-cf-key", "set-cf-model", "set-language",
  "set-prompt", "set-streaming", "set-aperture", "set-insert-enabled",
  "set-insert-mode", "set-close-tray", "set-always-top", "set-daily-limit",
];
for (const id of settingInputs) {
  $(id).addEventListener("input", () => { collectSettings(); syncProviderFields(); queueSave(); });
  $(id).addEventListener("change", () => { collectSettings(); syncProviderFields(); queueSave(); });
}

$("set-bubble").addEventListener("change", async (e) => {
  settings.bubble_enabled = e.target.checked;
  await invoke("set_bubble_enabled", { enabled: settings.bubble_enabled });
  updateHint();
});
$("set-autostart").addEventListener("change", async (e) => {
  try {
    await invoke("set_autostart", { enabled: e.target.checked });
    settings.autostart = e.target.checked;
    queueSave();
  } catch (err) {
    e.target.checked = settings.autostart;
    els.saveNote.textContent = String(err);
  }
});
$("btn-test-key").addEventListener("click", async () => {
  collectSettings();
  const out = $("test-key-result");
  out.textContent = "Test en cours…";
  out.className = "test-result";
  try {
    out.textContent = await invoke("test_key", { settings });
    out.className = "test-result is-ok";
  } catch (e) {
    out.textContent = String(e);
    out.className = "test-result is-error";
  }
});
$("btn-reset-usage").addEventListener("click", async () => {
  settings = await invoke("reset_usage");
  updateUsage(settings.used_today, settings.daily_limit);
});
$("btn-data-dir").addEventListener("click", () => invoke("open_data_folder"));
$("btn-quit").addEventListener("click", () => invoke("quit_app"));
$("btn-mic-settings").addEventListener("click", () => invoke("open_mic_settings").catch((e) => showMicError(e)));

// ── Micro : liste + test avec jauge ────────────────────────────────────────

async function refreshMicList(selectEl, selected) {
  const devices = await invoke("mic_list");
  selectEl.innerHTML = "";
  const def = document.createElement("option");
  def.value = "";
  const defaultDevice = devices.find((d) => d.is_default);
  def.textContent = defaultDevice
    ? `Micro par défaut du système (${defaultDevice.name})`
    : "Micro par défaut du système";
  selectEl.appendChild(def);
  for (const device of devices) {
    const opt = document.createElement("option");
    opt.value = device.name;
    opt.textContent = device.name + (device.is_default ? " (défaut)" : "");
    selectEl.appendChild(opt);
  }
  selectEl.value = devices.some((d) => d.name === selected) ? selected : "";
  return devices;
}

function showMicError(message) {
  const box = $("mic-error");
  box.textContent = String(message);
  box.hidden = false;
  $("mic-settings-row").hidden = false;
}

let micTestTimer = null;
async function toggleMicTest(button, gaugeFill, device, onError) {
  if (micTestTimer) {
    clearInterval(micTestTimer);
    micTestTimer = null;
    await invoke("mic_test_stop").catch(() => {});
    gaugeFill.style.width = "0%";
    button.textContent = "Tester";
    return false;
  }
  try {
    await invoke("mic_test_start", { device });
  } catch (e) {
    onError(e);
    return false;
  }
  button.textContent = "Arrêter le test";
  micTestTimer = setInterval(async () => {
    const status = await invoke("record_status").catch(() => null);
    if (status) gaugeFill.style.width = `${Math.min(100, status.level * 320)}%`;
  }, 80);
  return true;
}

async function stopMicTest() {
  if (!micTestTimer) return;
  clearInterval(micTestTimer);
  micTestTimer = null;
  await invoke("mic_test_stop").catch(() => {});
}

$("set-mic").addEventListener("change", (e) => {
  settings.mic_device = e.target.value;
  queueSave();
});
$("btn-mic-test").addEventListener("click", async (e) => {
  $("mic-error").hidden = true;
  await toggleMicTest(e.currentTarget, $("mic-gauge"), $("set-mic").value, showMicError);
});

// ── Raccourci : capture de touches ─────────────────────────────────────────

function specFromEvent(e) {
  const mods = [];
  if (e.ctrlKey) mods.push("Ctrl");
  if (e.altKey) mods.push("Alt");
  if (e.shiftKey) mods.push("Shift");
  if (e.metaKey) mods.push("Super");
  const key = e.code;
  if (["ControlLeft", "ControlRight", "AltLeft", "AltRight",
       "ShiftLeft", "ShiftRight", "MetaLeft", "MetaRight"].includes(key)) {
    return null; // modificateur seul : on attend la touche principale
  }
  let main = key;
  if (key.startsWith("Key")) main = key.slice(3);
  else if (key.startsWith("Digit")) main = key.slice(5);
  return [...mods, main].join("+");
}

function captureHotkey(button, onSpec) {
  button.classList.add("is-listening");
  const previous = button.textContent;
  button.textContent = "Appuie sur la combinaison… (Échap pour annuler)";
  const handler = (e) => {
    e.preventDefault();
    e.stopPropagation();
    if (e.key === "Escape") {
      cleanup();
      button.textContent = previous;
      return;
    }
    const spec = specFromEvent(e);
    if (!spec) return;
    cleanup();
    onSpec(spec);
  };
  const cleanup = () => {
    document.removeEventListener("keydown", handler, true);
    button.classList.remove("is-listening");
  };
  document.addEventListener("keydown", handler, true);
}

async function applyHotkey(spec, enabled) {
  const label = await invoke("set_hotkey", { spec, enabled });
  settings.hotkey = spec;
  settings.hotkey_enabled = enabled;
  $("btn-hotkey").textContent = label;
  $("hotkey-error").hidden = true;
  updateHint();
  return label;
}

$("btn-hotkey").addEventListener("click", (e) => {
  captureHotkey(e.currentTarget, async (spec) => {
    try {
      await applyHotkey(spec, true);
      $("set-hotkey-enabled").checked = true;
    } catch (err) {
      const box = $("hotkey-error");
      box.textContent = String(err);
      box.hidden = false;
      e.currentTarget.textContent = hotkeyLabel() || "Aucun";
    }
  });
});
$("set-hotkey-enabled").addEventListener("change", async (e) => {
  try {
    await applyHotkey(settings.hotkey, e.target.checked);
  } catch (err) {
    e.target.checked = settings.hotkey_enabled;
    const box = $("hotkey-error");
    box.textContent = String(err);
    box.hidden = false;
  }
});

// ── Assistant de premier lancement ─────────────────────────────────────────

const wizard = {
  step: 0,
  draft: null,
  reopened: false,
};

const WIZARD_STEPS = [
  "Bienvenue", "Fournisseur", "Micro", "Raccourci", "Bulle et insertion",
  "Test de dictée", "Terminé",
];

function wizardError(message) {
  const box = $("wizard-error");
  box.textContent = message ? String(message) : "";
  box.hidden = !message;
}

async function openWizard(reopened = false) {
  wizard.step = 0;
  wizard.reopened = reopened;
  wizard.draft = structuredClone(settings);
  $("wizard").hidden = false;
  $("wizard-close").hidden = !reopened;
  await renderWizardStep();
}

async function closeWizard() {
  await stopMicTest();
  if (dictation.phase === "recording") await cancelDictation();
  $("wizard").hidden = true;
}

$("wizard-close").addEventListener("click", closeWizard);
$("btn-wizard").addEventListener("click", () => openWizard(true));

async function renderWizardStep() {
  await stopMicTest();
  wizardError("");
  const step = wizard.step;
  $("wizard-step-label").textContent = `Étape ${step + 1} sur ${WIZARD_STEPS.length} — ${WIZARD_STEPS[step]}`;
  $("wizard-progress-fill").style.width = `${((step + 1) / WIZARD_STEPS.length) * 100}%`;
  $("wizard-back").hidden = step === 0;
  $("wizard-next").textContent = step === WIZARD_STEPS.length - 1 ? "Commencer à dicter" : "Continuer";
  const body = $("wizard-body");
  body.innerHTML = "";
  $("wizard-title").textContent = WIZARD_STEPS[step];
  [stepWelcome, stepProvider, stepMic, stepHotkey, stepBubble, stepTest, stepDone][step](body);
}

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text) node.textContent = text;
  return node;
}

function stepWelcome(body) {
  body.append(
    el("p", "", "JoynixScribe transforme ta voix en texte, directement dans l'application où tu écris."),
    el("p", "", "Cet assistant configure tout en quelques étapes : fournisseur de transcription, micro, raccourci clavier et bulle flottante. Tu pourras tout changer plus tard dans les réglages."),
    el("p", "", "Aucune capture d'écran, aucune télémétrie : seul l'audio part chez le fournisseur que tu choisis."),
  );
}

function stepProvider(body) {
  const draft = wizard.draft;
  body.appendChild(el("p", "", "Choisis le moteur qui transcrira ta voix, puis colle ta clé API et teste-la."));
  const list = el("div", "choice-list");
  const providers = [
    ["Gemini", "Google AI Studio — rapide, offre gratuite généreuse."],
    ["Groq", "Whisper ultra-rapide, offre gratuite."],
    ["Cloudflare", "Workers AI, clé au format accountId|token."],
    ["Aperture", "Sans clé, prêt immédiatement."],
  ];
  for (const [name, desc] of providers) {
    const label = el("label", `choice${draft.provider === name ? " is-selected" : ""}`);
    const radio = document.createElement("input");
    radio.type = "radio";
    radio.name = "wiz-provider";
    radio.checked = draft.provider === name;
    radio.addEventListener("change", () => {
      draft.provider = name;
      renderWizardStep();
    });
    const text = el("span", "", name);
    text.appendChild(el("small", "", desc));
    label.append(radio, text);
    list.appendChild(label);
  }
  body.appendChild(list);

  if (draft.provider !== "Aperture") {
    const keyField = { Gemini: "gemini_key", Groq: "groq_key", Cloudflare: "cf_key" }[draft.provider];
    const wrap = el("div", "wizard-field");
    wrap.appendChild(el("label", "", `Clé API ${draft.provider}`));
    const input = document.createElement("input");
    input.type = "password";
    input.autocomplete = "off";
    input.value = draft[keyField];
    input.placeholder = draft.provider === "Cloudflare" ? "accountId|token" : "Colle ta clé ici";
    input.addEventListener("input", () => { draft[keyField] = input.value.trim(); });
    wrap.appendChild(input);
    body.appendChild(wrap);
  }

  const row = el("div", "row");
  const result = el("span", "test-result");
  const testBtn = el("button", "btn btn-small", "Tester");
  testBtn.type = "button";
  testBtn.addEventListener("click", async () => {
    result.textContent = "Test en cours…";
    result.className = "test-result";
    try {
      result.textContent = await invoke("test_key", { settings: draft });
      result.className = "test-result is-ok";
    } catch (e) {
      result.textContent = String(e);
      result.className = "test-result is-error";
    }
  });
  const inline = el("span", "inline");
  inline.append(testBtn, result);
  row.append(el("span", "", "Vérifier la clé"), inline);
  body.appendChild(row);
}

async function stepMic(body) {
  const draft = wizard.draft;
  body.appendChild(el("p", "",
    "Choisis ton micro et lance le test : parle, la jauge doit bouger. " +
    "Sous Windows, le premier test déclenche la demande d'autorisation du système — accepte-la."));
  const wrap = el("div", "wizard-field");
  wrap.appendChild(el("label", "", "Périphérique d'entrée"));
  const select = document.createElement("select");
  wrap.appendChild(select);
  body.appendChild(wrap);

  const gaugeWrap = el("div", "wizard-field");
  const gauge = el("span", "gauge");
  const fill = el("span", "gauge-fill");
  gauge.appendChild(fill);
  gaugeWrap.appendChild(gauge);
  body.appendChild(gaugeWrap);

  const errorBox = el("p", "error");
  errorBox.hidden = true;
  const row = el("div", "row");
  const testBtn = el("button", "btn btn-small", "Tester le micro");
  testBtn.type = "button";
  const settingsBtn = el("button", "btn btn-small", "Ouvrir les réglages micro du système");
  settingsBtn.type = "button";
  settingsBtn.hidden = true;
  settingsBtn.addEventListener("click", () =>
    invoke("open_mic_settings").catch((e) => { errorBox.textContent = String(e); errorBox.hidden = false; }));
  testBtn.addEventListener("click", async () => {
    errorBox.hidden = true;
    const started = await toggleMicTest(testBtn, fill, select.value, (e) => {
      errorBox.textContent = String(e);
      errorBox.hidden = false;
      settingsBtn.hidden = false;
    });
    if (started) testBtn.textContent = "Arrêter le test";
  });
  const inline = el("span", "inline");
  inline.append(testBtn, settingsBtn);
  row.append(el("span", "", "Niveau en direct"), inline);
  body.append(row, errorBox);

  const devices = await refreshMicList(select, draft.mic_device).catch(() => []);
  if (devices.length === 0) {
    errorBox.textContent = "Aucun microphone détecté. Branche un micro, puis reviens à cette étape.";
    errorBox.hidden = false;
    settingsBtn.hidden = false;
  }
  select.addEventListener("change", () => { draft.mic_device = select.value; });
}

function stepHotkey(body) {
  const draft = wizard.draft;
  body.appendChild(el("p", "",
    "Le raccourci global démarre et arrête la dictée depuis n'importe quelle application, sans ouvrir JoynixScribe."));
  if (appInfo?.session === "wayland") {
    body.appendChild(el("p", "",
      "Session Wayland détectée : le raccourci global peut ne pas être capté quand une application Wayland a le focus (limite du protocole). La bulle flottante restera le moyen fiable de dicter."));
  }
  const row = el("div", "row");
  const capture = el("button", "btn btn-small hotkey-capture",
    draft.hotkey_enabled ? draft.hotkey.replace("Space", "Espace").split("+").join(" + ") : "Désactivé");
  capture.type = "button";
  capture.addEventListener("click", () => {
    captureHotkey(capture, (spec) => {
      draft.hotkey = spec;
      draft.hotkey_enabled = true;
      renderWizardStep();
    });
  });
  row.append(el("span", "", "Raccourci démarrer / arrêter"), capture);
  body.appendChild(row);

  const toggleRow = el("label", "row");
  const toggle = document.createElement("input");
  toggle.type = "checkbox";
  toggle.className = "switch";
  toggle.checked = draft.hotkey_enabled;
  toggle.addEventListener("change", () => {
    draft.hotkey_enabled = toggle.checked;
    renderWizardStep();
  });
  toggleRow.append(el("span", "", "Raccourci activé"), toggle);
  body.appendChild(toggleRow);
}

function stepBubble(body) {
  const draft = wizard.draft;
  const bubbleRow = el("label", "row");
  const bubbleToggle = document.createElement("input");
  bubbleToggle.type = "checkbox";
  bubbleToggle.className = "switch";
  bubbleToggle.checked = draft.bubble_enabled;
  bubbleToggle.addEventListener("change", () => { draft.bubble_enabled = bubbleToggle.checked; });
  const bubbleText = el("span", "", "Bulle flottante");
  bubbleText.appendChild(el("small", "", "Petite pilule toujours visible : clic pour dicter, glisser pour déplacer. Elle ne vole pas le focus."));
  bubbleRow.append(bubbleText, bubbleToggle);
  body.appendChild(bubbleRow);

  const insertRow = el("label", "row");
  const insertToggle = document.createElement("input");
  insertToggle.type = "checkbox";
  insertToggle.className = "switch";
  insertToggle.checked = draft.insert_enabled;
  insertToggle.addEventListener("change", () => { draft.insert_enabled = insertToggle.checked; });
  const insertText = el("span", "", "Insérer le texte automatiquement");
  insertText.appendChild(el("small", "", "Après une dictée au raccourci ou à la bulle, dans l'application active."));
  insertRow.append(insertText, insertToggle);
  body.appendChild(insertRow);

  const wrap = el("div", "wizard-field");
  wrap.appendChild(el("label", "", "Mode d'insertion"));
  const select = document.createElement("select");
  select.innerHTML = '<option value="type">Taper dans l\'app active</option><option value="clipboard">Copier (Ctrl+V ensuite)</option>';
  select.value = draft.insert_mode;
  select.addEventListener("change", () => { draft.insert_mode = select.value; });
  wrap.appendChild(select);
  body.appendChild(wrap);
  if (appInfo?.session === "wayland") {
    body.appendChild(el("p", "",
      "Sous Wayland, la frappe directe exige wtype ou ydotool ; sinon le texte sera copié et l'application te le dira."));
  }
}

function stepTest(body) {
  body.appendChild(el("p", "",
    "Dernier test : clique le bouton, dis une phrase, reclique pour arrêter. Le texte doit apparaître ci-dessous."));
  const area = el("div", "wizard-test-area");
  const btn = el("button", "btn btn-primary", "Dicter un test");
  btn.type = "button";
  const out = document.createElement("textarea");
  out.rows = 4;
  out.readOnly = true;
  out.placeholder = "Ton texte de test…";
  const note = el("p", "muted");
  btn.addEventListener("click", async () => {
    if (dictation.phase === "recording") {
      btn.disabled = true;
      await stopDictation();
      btn.disabled = false;
      btn.textContent = "Dicter un test";
      note.textContent = out.value.trim()
        ? "Parfait, la dictée fonctionne."
        : "Rien n'a été transcrit : vérifie le micro et la clé, puis réessaie.";
      return;
    }
    // Sauvegarder le brouillon pour que le moteur utilise ces réglages.
    settings = { ...settings, ...wizard.draft };
    try {
      await startDictation("internal", (text) => { out.value = text; });
      btn.textContent = "Arrêter";
      note.textContent = "Je t'écoute…";
    } catch (e) {
      note.textContent = String(e);
    }
  });
  area.append(btn, out, note);
  body.appendChild(area);
}

function stepDone(body) {
  const draft = wizard.draft;
  const hk = draft.hotkey_enabled
    ? draft.hotkey.replace("Space", "Espace").split("+").join(" + ")
    : "désactivé";
  body.append(
    el("p", "", "Tout est prêt."),
    el("p", "", `Fournisseur : ${draft.provider}. Raccourci : ${hk}. Bulle flottante : ${draft.bubble_enabled ? "activée" : "désactivée"}.`),
    el("p", "", "Place ton curseur dans n'importe quelle application, lance la dictée, parle, arrête : le texte s'insère là où tu écrivais."),
  );
}

$("wizard-back").addEventListener("click", async () => {
  if (wizard.step > 0) {
    wizard.step -= 1;
    await renderWizardStep();
  }
});

$("wizard-next").addEventListener("click", async () => {
  const draft = wizard.draft;
  // Validation par étape.
  if (wizard.step === 1 && draft.provider !== "Aperture") {
    const keyField = { Gemini: "gemini_key", Groq: "groq_key", Cloudflare: "cf_key" }[draft.provider];
    if (!draft[keyField].trim()) {
      wizardError(`Colle ta clé ${draft.provider}, ou choisis Aperture (sans clé).`);
      return;
    }
  }
  if (wizard.step === 3) {
    // Appliquer le raccourci tout de suite : conflit détecté ici, pas plus tard.
    settings = { ...settings, ...draft };
    try {
      await applyHotkey(draft.hotkey, draft.hotkey_enabled);
    } catch (e) {
      wizardError(e);
      return;
    }
  }
  if (wizard.step === WIZARD_STEPS.length - 1) {
    settings = { ...settings, ...draft, onboarding_done: true };
    try {
      await saveSettings("Configuration terminée.");
      await invoke("set_bubble_enabled", { enabled: settings.bubble_enabled });
      fillSettingsForm();
      await refreshMicList($("set-mic"), settings.mic_device).catch(() => {});
      await closeWizard();
      showView("home");
      setStatus("Prêt. À toi de dicter.");
    } catch (e) {
      wizardError(e);
    }
    return;
  }
  wizard.step += 1;
  await renderWizardStep();
});

// ── Initialisation ─────────────────────────────────────────────────────────

async function init() {
  appInfo = await invoke("app_info");
  els.version.textContent = `v${appInfo.version}`;
  $("data-dir").textContent = appInfo.data_dir;
  if (appInfo.session === "wayland") {
    $("hotkey-note").textContent =
      "Session Wayland : le raccourci global peut ne pas être capté (limite du protocole). La bulle et le tray restent fiables.";
    $("insert-session-note").textContent =
      "Session Wayland : frappe directe via wtype/ydotool si présents, sinon copie presse-papiers annoncée.";
  } else if (appInfo.session === "windows") {
    $("insert-session-note").textContent =
      "Le texte est tapé dans la fenêtre où tu travaillais. Si le micro est refusé, Windows le signale dans les réglages de confidentialité.";
  }

  settings = await invoke("load_settings");
  fillSettingsForm();
  await refreshMicList($("set-mic"), settings.mic_device).catch(() => {});
  renderHistory(await invoke("history_list"));

  await listen("toggle-dictation", (event) => {
    toggleDictation("external").catch(() => {});
    void event;
  });
  await listen("bubble-enabled-changed", (event) => {
    settings.bubble_enabled = Boolean(event.payload);
    $("set-bubble").checked = settings.bubble_enabled;
    updateHint();
  });

  if (!settings.onboarding_done) {
    await openWizard(false);
  } else {
    setStatus("Prêt");
  }
  emitBubbleState();
}

init().catch((e) => setStatus(`Erreur de démarrage : ${e}`, "error"));
