/* JoynixScribe — logique de l'interface desktop (Windows + Linux).
   La fenêtre principale pilote la dictée ; la bulle flottante (bubble.html)
   envoie des commandes via Rust et reçoit l'état par l'événement
   'dictation-state' (commande dictation_state). */
(() => {
  'use strict';

  const T = window.__TAURI__;
  const invoke = T && T.core ? T.core.invoke.bind(T.core) : null;
  const listen = T && T.event ? T.event.listen.bind(T.event) : null;

  const $ = (id) => document.getElementById(id);
  const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

  const state = {
    settings: null,
    history: [],
    recording: false,
    busy: false,
    compact: false,
    live: '',
    baseText: '',
    startedAt: 0,
    poll: null,
    streamTimer: null,
    streamBusy: false,
    levels: Array.from({ length: 48 }, () => 0),
    compactLevels: Array.from({ length: 16 }, () => 0),
    pendingLevel: 0,
    lastTick: 0,
    lastPush: 0,
    platform: '',
    session: '',
    // Streaming par segments (détection de pause)
    dictationText: '',
    lastProvider: '',
    lastModel: '',
    segmentStartedAt: 0,
    lastVoiceAt: 0,
    segmentHasVoice: false,
    segmentsDone: 0,
    streamRetryAt: 0,
    lastBubbleEmit: 0,
  };

  const PAGE_META = {
    dictate: ['Dictée', 'Parlez, JoynixScribe écrit — et insère le texte où vous voulez.'],
    history: ['Historique', 'Toutes vos transcriptions, conservées localement.'],
    settings: ['Réglages', 'Fournisseurs, langue, raccourci et confidentialité.'],
    about: ['À propos', 'JoynixScribe, licence et liens.'],
  };

  /* ── utilitaires ─────────────────────────────────────── */

  async function call(cmd, args) {
    if (!invoke) throw new Error("Le pont applicatif n'est pas chargé.");
    try {
      return await invoke(cmd, args);
    } catch (e) {
      const msg = typeof e === 'string' ? e : (e && e.message) || String(e);
      throw new Error(msg);
    }
  }

  const SVG_NS = 'http://www.w3.org/2000/svg';

  function svgIcon(href) {
    const svg = document.createElementNS(SVG_NS, 'svg');
    svg.setAttribute('class', 'ico');
    const use = document.createElementNS(SVG_NS, 'use');
    use.setAttribute('href', href);
    svg.appendChild(use);
    return svg;
  }

  function toast(message, kind = 'info') {
    const box = $('toasts');
    if (!box) return;
    const el = document.createElement('div');
    el.className = 'toast ' + kind;
    const href = kind === 'error' ? '#i-alert' : kind === 'ok' ? '#i-check' : '#i-bolt';
    const span = document.createElement('span');
    span.textContent = message;
    el.append(svgIcon(href), span);
    box.appendChild(el);
    setTimeout(() => {
      el.style.opacity = '0';
      el.style.transform = 'translateY(6px)';
      setTimeout(() => el.remove(), 220);
    }, kind === 'error' ? 7000 : 3600);
  }

  async function copyToClipboard(text) {
    if (!text) return toast('Rien à copier.', 'info');
    try {
      await call('copy_text', { text });
      toast('Texte copié.', 'ok');
    } catch (e) {
      toast(e.message, 'error');
    }
  }

  async function insertText(text) {
    if (!text) return toast('Rien à insérer.', 'info');
    try {
      const r = await call('type_text', { text });
      // r.method : 'typed' (écrit directement) ou 'clipboard' (repli copie,
      // fréquent sous Wayland) — on dit toujours ce qui s'est passé.
      toast(r.message || 'Texte inséré.', r.method === 'clipboard' ? 'info' : 'ok');
      return r;
    } catch (e) {
      toast(e.message, 'error');
      return null;
    }
  }

  /* ── bulle flottante : diffusion de l'état ───────────── */

  function emitBubble(phase, extra) {
    if (!invoke) return;
    const payload = Object.assign({
      phase,
      seconds: state.recording ? (performance.now() - state.startedAt) / 1000 : 0,
      level: state.pendingLevel || 0,
      text: state.dictationText || '',
      theme: document.documentElement.getAttribute('data-theme') || 'dark',
      provider: state.settings ? state.settings.provider : '',
    }, extra || {});
    call('dictation_state', { payload }).catch(() => {});
  }

  function emitBubbleThrottled(phase) {
    const now = performance.now();
    if (now - state.lastBubbleEmit < 160) return;
    state.lastBubbleEmit = now;
    emitBubble(phase);
  }

  function mergeText(a, b) {
    a = (a || '').trim();
    b = (b || '').trim();
    if (!a) return b;
    if (!b) return a;
    const aw = a.split(/\s+/);
    const bw = b.split(/\s+/);
    const max = Math.min(14, aw.length, bw.length);
    for (let k = max; k > 0; k--) {
      const tail = aw.slice(-k).join(' ').toLowerCase().replace(/[.,;:!?]/g, '');
      const head = bw.slice(0, k).join(' ').toLowerCase().replace(/[.,;:!?]/g, '');
      if (tail === head) return aw.concat(bw.slice(k)).join(' ');
    }
    return a + ' ' + b;
  }

  function fmtTime(secs) {
    const s = Math.max(0, Math.floor(secs));
    return String(Math.floor(s / 60)).padStart(2, '0') + ':' + String(s % 60).padStart(2, '0');
  }

  function fmtDate(ms) {
    try {
      return new Date(ms).toLocaleString('fr-FR', { dateStyle: 'short', timeStyle: 'short' });
    } catch (_) {
      return '';
    }
  }

  function setState(label, cls) {
    const el = $('recState');
    el.className = 'state' + (cls ? ' ' + cls : '');
    el.replaceChildren();
    const dot = document.createElement('i');
    dot.className = 'dot';
    el.append(dot, document.createTextNode(label));
    const c = $('compactState');
    if (c) c.textContent = label;
  }

  function setTimer(text) {
    $('recTimer').textContent = text;
    const c = $('compactTimer');
    if (c) c.textContent = text;
  }

  function setTranscript(text) {
    $('transcript').value = text;
    updateWordCount();
    $('transcript').scrollTop = $('transcript').scrollHeight;
  }

  function updateWordCount() {
    const words = $('transcript').value.trim().split(/\s+/).filter(Boolean).length;
    $('wordCount').textContent = words + (words === 1 ? ' mot' : ' mots');
  }

  function updateUsage(used, limit) {
    $('usageMini').textContent = used || 0;
    $('usageLine').textContent =
      (used || 0) + (limit > 0 ? ' / ' + limit : '') + " dictée" + (used === 1 ? '' : 's') + " aujourd'hui";
  }

  /* ── navigation ──────────────────────────────────────── */

  function showPage(name) {
    $$('.nav-item').forEach((b) => b.classList.toggle('is-active', b.dataset.page === name));
    $$('.page').forEach((p) => p.classList.toggle('is-active', p.id === 'page-' + name));
    const meta = PAGE_META[name] || PAGE_META.dictate;
    $('pageTitle').textContent = meta[0];
    $('pageSub').textContent = meta[1];
  }

  /* ── forme d'onde ────────────────────────────────────── */

  function roundRect(ctx, x, y, w, h, r) {
    const radius = Math.min(r, w / 2, h / 2);
    ctx.beginPath();
    ctx.moveTo(x + radius, y);
    ctx.arcTo(x + w, y, x + w, y + h, radius);
    ctx.arcTo(x + w, y + h, x, y + h, radius);
    ctx.arcTo(x, y + h, x, y, radius);
    ctx.arcTo(x, y, x + w, y, radius);
    ctx.closePath();
  }

  function drawWave(canvas, levels, active) {
    if (!canvas || !canvas.getContext) return;
    const dpr = window.devicePixelRatio || 1;
    const w = canvas.clientWidth || canvas.width || 300;
    const h = canvas.clientHeight || canvas.height || 56;
    const pw = Math.max(1, Math.round(w * dpr));
    const ph = Math.max(1, Math.round(h * dpr));
    if (canvas.width !== pw || canvas.height !== ph) {
      canvas.width = pw;
      canvas.height = ph;
    }
    const ctx = canvas.getContext('2d');
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);
    const n = levels.length;
    const gap = n > 24 ? 3 : 2;
    const bw = Math.max(2, (w - gap * (n - 1)) / n);
    let fill = active ? '#7c5cff' : 'rgba(151, 147, 173, 0.35)';
    if (active && ctx.createLinearGradient) {
      const grad = ctx.createLinearGradient(0, 0, w, 0);
      grad.addColorStop(0, '#7c5cff');
      grad.addColorStop(0.65, '#c4b5fd');
      grad.addColorStop(1, '#7de2d1');
      fill = grad;
    }
    ctx.fillStyle = fill;
    for (let i = 0; i < n; i++) {
      const v = Math.max(0.05, Math.min(1, levels[i]));
      const bh = Math.max(3, v * (h - 4));
      roundRect(ctx, i * (bw + gap), (h - bh) / 2, bw, bh, 2.5);
      ctx.fill();
    }
  }

  function animationLoop(now) {
    const dt = now - (state.lastTick || now);
    state.lastTick = now;
    if (state.recording && now - state.lastPush > 70) {
      state.lastPush = now;
      const v = Math.min(1, state.pendingLevel * 7);
      state.levels.shift();
      state.levels.push(v);
      state.compactLevels.shift();
      state.compactLevels.push(v);
    } else if (!state.recording) {
      state.levels = state.levels.map((v) => v * 0.9);
      state.compactLevels = state.compactLevels.map((v) => v * 0.9);
    }
    if (dt >= 0) {
      drawWave($('wave'), state.levels, state.recording);
      drawWave($('compactWave'), state.compactLevels, state.recording);
    }
    requestAnimationFrame(animationLoop);
  }

  async function pollLevel() {
    if (!state.recording) return;
    try {
      const s = await call('record_status');
      state.pendingLevel = s.level || 0;
      setTimer(fmtTime(s.seconds || 0));
      // Détection de voix pour le streaming par segments.
      if (state.pendingLevel > 0.012) {
        state.lastVoiceAt = performance.now();
        state.segmentHasVoice = true;
      }
      emitBubbleThrottled('recording');
    } catch (_) {
      /* on ignore : le thread d'arrêt gère les erreurs */
    }
  }

  /* ── enregistrement ──────────────────────────────────── */

  function requestSettings() {
    const s = Object.assign({}, state.settings);
    const today = new Date().toISOString().slice(0, 10);
    s.prompt = (s.prompt || '')
      .replace(/\{\{lang\}\}/g, s.language || 'auto')
      .replace(/\{\{date\}\}/g, today)
      .replace(/\{\{app\}\}/g, state.platform === 'linux' ? 'Linux' : 'Windows');
    return s;
  }

  async function runTranscribe(wavB64, seconds, opts) {
    const segment = !!(opts && opts.segment);
    const r = await call('transcribe', {
      settings: requestSettings(),
      wavB64,
      durationSecs: seconds,
      appHint: '',
      // Un segment intermédiaire ne compte ni dictée ni entrée d'historique :
      // le texte complet est enregistré une fois à la fin (history_add).
      countUsage: !segment,
      recordHistory: !segment,
    });
    state.lastProvider = r.provider;
    state.lastModel = r.model;
    if (Array.isArray(r.history)) {
      state.history = r.history;
      renderHistory();
    }
    if (state.settings) {
      state.settings.used_today = r.used_today;
      state.settings.daily_limit = r.daily_limit;
    }
    updateUsage(r.used_today, r.daily_limit);
    $('providerPill').textContent = r.provider;
    $('txMeta').textContent = r.provider + ' · ' + r.latency_ms + ' ms' + (r.fallback ? ' · secours' : '');
    if (r.fallback) toast('Fournisseur principal indisponible — secours Aperture utilisé.', 'info');
    return r;
  }

  async function startRec() {
    if (state.busy || state.recording) return;
    state.busy = true;
    setState('Démarrage…', 'is-busy');
    try {
      await call('record_start');
      state.recording = true;
      state.live = '';
      state.dictationText = '';
      state.segmentsDone = 0;
      state.baseText = $('transcript').value;
      state.startedAt = performance.now();
      state.segmentStartedAt = state.startedAt;
      state.lastVoiceAt = state.startedAt;
      state.segmentHasVoice = false;
      state.pendingLevel = 0;
      setRecordUI(true);
      setState('Enregistrement', 'is-live');
      setTimer('00:00');
      emitBubble('recording', { text: '' });
      state.poll = setInterval(pollLevel, 120);
      if ($('streaming').checked) {
        // Vérification fréquente, envoi dès une pause (~0,7 s) détectée.
        state.streamTimer = setInterval(streamTick, 250);
      }
    } catch (e) {
      setState('Erreur micro', 'is-error');
      emitBubble('error', { message: e.message });
      toast(e.message, 'error');
    } finally {
      state.busy = false;
    }
  }

  async function stopRec() {
    if (!state.recording) return;
    state.recording = false;
    setRecordUI(false);
    clearInterval(state.poll);
    clearInterval(state.streamTimer);
    state.poll = null;
    state.streamTimer = null;
    state.busy = true;
    setState('Transcription…', 'is-busy');
    emitBubble('transcribing');
    try {
      const res = await call('record_stop');
      let text = state.live;
      const streamed = state.segmentsDone > 0;
      if (res.wav_b64 && res.seconds >= 0.4) {
        try {
          const r = await runTranscribe(res.wav_b64, res.seconds, { segment: streamed });
          text = mergeText(text, r.text);
          if (state.settings && state.settings.auto_type) {
            // En streaming, les segments précédents ont déjà été insérés :
            // on n'insère que la queue, jamais le texte entier deux fois.
            await insertText(streamed ? r.text : text);
          }
        } catch (e) {
          if (!text) throw e;
          toast('Dernier segment illisible, texte partiel conservé : ' + e.message, 'error');
        }
      } else if (!text) {
        setState('Rien à transcrire', '');
        emitBubble('error', { message: 'Aucune parole détectée.' });
        toast('Aucune parole détectée — vérifie le micro sélectionné dans les paramètres audio.', 'error');
        return;
      }
      state.dictationText = text;
      setTranscript(mergeText(state.baseText, text));
      if (streamed) {
        // Une seule entrée d'historique (texte complet) + compteur +1.
        const saved = await call('history_add', {
          text,
          provider: state.lastProvider || (state.settings && state.settings.provider) || '',
          model: state.lastModel || '',
          durationSecs: res.total_seconds || 0,
          appHint: '',
        });
        state.history = saved.history;
        renderHistory();
        updateUsage(saved.used_today, saved.daily_limit);
        if (state.settings) state.settings.used_today = saved.used_today;
      }
      setState('Terminé', '');
      emitBubble('done', { text });
      toast('Transcription prête.', 'ok');
    } catch (e) {
      setState('Erreur', 'is-error');
      emitBubble('error', { message: e.message });
      toast(e.message, 'error');
    } finally {
      state.busy = false;
      state.pendingLevel = 0;
      setTimer('00:00');
      if (state.compact) $('compactState').textContent = 'Prêt';
    }
  }

  async function streamTick() {
    if (!state.recording || state.streamBusy) return;
    const now = performance.now();
    if (now < state.streamRetryAt) return;
    const segmentSecs = (now - state.segmentStartedAt) / 1000;
    const silenceSecs = (now - state.lastVoiceAt) / 1000;
    // Segment prêt dès une pause nette (~0,7 s) après de la parole, ou au
    // plus tard après ~6 s de parole continue : latence minimale sans
    // multiplier les requêtes sur du silence.
    const pauseReady = state.segmentHasVoice && segmentSecs >= 1.1 && silenceSecs >= 0.7;
    const maxReady = state.segmentHasVoice && segmentSecs >= 6;
    if (!pauseReady && !maxReady) return;
    state.streamBusy = true;
    try {
      // Retenue courte si pause nette (le mot est terminé), plus longue en
      // pleine parole pour ne pas couper un mot en deux.
      const snap = await call('record_snapshot', { overlapSecs: pauseReady ? 0.08 : 0.3 });
      // Le segment suivant démarre maintenant, même si la transcription
      // prend du temps : l'audio continue d'être capturé côté Rust.
      state.segmentStartedAt = performance.now();
      state.segmentHasVoice = false;
      state.lastVoiceAt = state.segmentStartedAt;
      if (!snap.wav_b64 || snap.seconds < 0.5 || snap.rms < 0.004) {
        // Silence ou trop court : on avance quand même pour ne pas
        // retranscrire ce blanc indéfiniment.
        if (snap.end) await call('record_commit', { upTo: snap.end }).catch(() => {});
        return;
      }
      const r = await runTranscribe(snap.wav_b64, snap.seconds, { segment: true });
      // Commit seulement après succès : si la requête échoue, l'audio du
      // segment reste à transcrire (réessai, puis queue finale).
      if (snap.end) await call('record_commit', { upTo: snap.end }).catch(() => {});
      if (!r.text || !r.text.trim()) return;
      state.live = mergeText(state.live, r.text);
      state.dictationText = state.live;
      state.segmentsDone += 1;
      setTranscript(mergeText(state.baseText, state.live));
      setState('Enregistrement · streaming', 'is-live');
      emitBubble('recording', { text: state.live });
      if (state.settings && state.settings.auto_type) {
        // Insertion dès le segment prêt, sans attendre la fin de la dictée.
        await insertText(r.text.trim() + ' ');
      }
    } catch (_) {
      // Le streaming ne doit jamais interrompre la dictée : on réessaiera le
      // même audio dans ~2 s (le segment n'a pas été commité).
      state.streamRetryAt = performance.now() + 2000;
      state.segmentHasVoice = true;
      state.segmentStartedAt = performance.now() - 6500;
      state.lastVoiceAt = performance.now();
    } finally {
      state.streamBusy = false;
    }
  }

  function setRecordUI(active) {
    const btn = $('recordBtn');
    btn.classList.toggle('is-recording', active);
    btn.setAttribute('aria-label', active ? 'Arrêter la dictée' : 'Démarrer la dictée');
    btn.setAttribute('aria-pressed', active ? 'true' : 'false');
    $('recordLabel').textContent = active ? 'Arrêter' : 'Parler';
    $('compactMic').classList.toggle('is-recording', active);
    renderRecHint(active);
  }

  // Compose « … Ctrl+Alt+Espace … » avec des nœuds DOM (pas d'innerHTML).
  function renderRecHint(active) {
    const el = $('recHint');
    el.textContent = '';
    const before = active ? 'Parle normalement — clique à nouveau ou ' : 'Appuie sur ';
    const after = active ? ' pour terminer.' : ' depuis n\u2019importe quelle application.';
    el.append(document.createTextNode(before));
    ['Ctrl', 'Alt', 'Espace'].forEach((key, i) => {
      if (i > 0) el.append(document.createTextNode('+'));
      const kbd = document.createElement('kbd');
      kbd.textContent = key;
      el.append(kbd);
    });
    el.append(document.createTextNode(after));
  }

  async function toggleRecord() {
    if (state.busy) return;
    if (state.recording) await stopRec();
    else await startRec();
  }

  /* ── historique ──────────────────────────────────────── */

  function renderHistory() {
    const list = $('historyList');
    const q = ($('historySearch').value || '').trim().toLowerCase();
    list.replaceChildren();
    const items = state.history.filter((h) => !q || (h.text || '').toLowerCase().includes(q));
    $('historyEmpty').classList.toggle('hidden', items.length > 0);

    for (const item of items) {
      const card = document.createElement('div');
      card.className = 'history-item';

      const head = document.createElement('div');
      head.className = 'history-head';
      const badge = document.createElement('span');
      badge.className = 'badge';
      badge.textContent = item.provider || '—';
      const date = document.createElement('span');
      date.textContent = fmtDate(item.created_at);
      const dur = document.createElement('span');
      dur.textContent = Math.max(1, Math.round(item.duration_secs || 0)) + ' s';
      const actions = document.createElement('div');
      actions.className = 'history-actions';

      const copy = document.createElement('button');
      copy.className = 'icon-btn';
      copy.title = 'Copier';
      copy.setAttribute('aria-label', 'Copier cette dictée');
      copy.dataset.copy = item.id;
      copy.appendChild(svgIcon('#i-copy'));

      const del = document.createElement('button');
      del.className = 'icon-btn';
      del.title = 'Supprimer';
      del.setAttribute('aria-label', 'Supprimer cette dictée');
      del.dataset.del = item.id;
      del.appendChild(svgIcon('#i-trash'));

      actions.append(copy, del);
      head.append(badge, date, dur, actions);

      const text = document.createElement('div');
      text.className = 'history-text';
      text.textContent = item.text || '';

      card.append(head, text);
      list.appendChild(card);
    }
  }

  async function onHistoryClick(e) {
    const copyBtn = e.target.closest('[data-copy]');
    const delBtn = e.target.closest('[data-del]');
    if (copyBtn) {
      const item = state.history.find((h) => h.id === copyBtn.dataset.copy);
      if (item) await copyToClipboard(item.text);
    }
    if (delBtn) {
      try {
        state.history = await call('history_delete', { id: delBtn.dataset.del });
        renderHistory();
      } catch (err) {
        toast(err.message, 'error');
      }
    }
  }

  /* ── réglages ────────────────────────────────────────── */

  function fillSettings(s) {
    $('geminiKey').value = s.gemini_key || '';
    $('geminiModel').value = s.gemini_model || '';
    $('groqKey').value = s.groq_key || '';
    $('groqModel').value = s.groq_model || '';
    $('cfKey').value = s.cf_key || '';
    $('cfModel').value = s.cf_model || '';
    $('language').value = s.language || 'auto';
    $('prompt').value = s.prompt || '';
    $('streaming').checked = !!s.streaming;
    $('apertureFallback').checked = !!s.aperture_fallback;
    $('autoType').checked = !!s.auto_type;
    $('alwaysOnTop').checked = !!s.always_on_top;
    $('bubbleEnabled').checked = s.bubble_enabled !== false;
    $('bubbleBtn').setAttribute('aria-pressed', s.bubble_enabled !== false ? 'true' : 'false');
    $('autostart').checked = !!s.autostart;
    $('closeToTray').checked = !!s.close_to_tray;
    $('dailyLimit').value = s.daily_limit || 0;
    $('theme').value = s.theme || 'dark';
    selectProvider(s.provider || 'Gemini', false);
    updateUsage(s.used_today || 0, s.daily_limit || 0);
    $('providerPill').textContent = s.provider || 'Gemini';
    updateStreamHint();
  }

  function selectProvider(name, persist) {
    $$('#providerSeg button').forEach((b) => {
      const active = b.dataset.provider === name;
      b.classList.toggle('is-active', active);
      b.setAttribute('aria-pressed', active ? 'true' : 'false');
    });
    $$('.provider-block').forEach((b) => b.classList.toggle('hidden', b.dataset.block !== name));
    if (state.settings) state.settings.provider = name;
    $('providerPill').textContent = name;
    if (persist) persistSettings();
  }

  function collectSettings() {
    const base = state.settings || {};
    const active = document.querySelector('#providerSeg button.is-active');
    return Object.assign({}, base, {
      provider: active ? active.dataset.provider : base.provider,
      gemini_key: $('geminiKey').value.trim(),
      gemini_model: $('geminiModel').value.trim(),
      groq_key: $('groqKey').value.trim(),
      groq_model: $('groqModel').value.trim(),
      cf_key: $('cfKey').value.trim(),
      cf_model: $('cfModel').value.trim(),
      language: $('language').value,
      prompt: $('prompt').value,
      streaming: $('streaming').checked,
      aperture_fallback: $('apertureFallback').checked,
      auto_type: $('autoType').checked,
      always_on_top: $('alwaysOnTop').checked,
      bubble_enabled: $('bubbleEnabled').checked,
      autostart: $('autostart').checked,
      close_to_tray: $('closeToTray').checked,
      daily_limit: Math.max(0, parseInt($('dailyLimit').value, 10) || 0),
      theme: $('theme').value,
    });
  }

  let saveTimer = null;
  function persistSettings(delay = 0) {
    clearTimeout(saveTimer);
    saveTimer = setTimeout(async () => {
      if (!invoke) return;
      try {
        const saved = await call('save_settings', { settings: collectSettings() });
        state.settings = saved;
        flashSaved();
      } catch (e) {
        toast(e.message, 'error');
      }
    }, delay);
  }

  function flashSaved() {
    const el = $('savedFlash');
    el.textContent = 'Réglages enregistrés';
    el.classList.add('show');
    setTimeout(() => el.classList.remove('show'), 1600);
  }

  function applyTheme(theme) {
    document.documentElement.setAttribute('data-theme', theme === 'light' ? 'light' : 'dark');
    emitBubble(state.recording ? 'recording' : 'idle');
  }

  async function onSaveClick() {
    const s = collectSettings();
    try {
      const saved = await call('save_settings', { settings: s });
      state.settings = saved;
      flashSaved();
      toast('Réglages enregistrés.', 'ok');
      if (invoke) {
        await call('set_always_on_top', { value: !!saved.always_on_top }).catch(() => {});
        await call('set_autostart', { enabled: !!saved.autostart }).catch(() => {});
        await call('set_bubble_enabled', { enabled: saved.bubble_enabled !== false }).catch(() => {});
      }
    } catch (e) {
      toast(e.message, 'error');
    }
  }

  function updateStreamHint() {
    $('streamHint').textContent = $('streaming').checked
      ? 'Streaming actif : le texte s\u2019écrit par segments dès une pause.'
      : '';
  }

  function toggleTheme() {
    const next = document.documentElement.getAttribute('data-theme') === 'light' ? 'dark' : 'light';
    applyTheme(next);
    $('theme').value = next;
    persistSettings(120);
  }

  function openDataFolder() {
    call('open_data_folder').catch((e) => toast(e.message, 'error'));
  }

  function openMicSettings() {
    call('open_mic_settings').catch((e) => toast(e.message, 'error'));
  }

  async function onResetUsage() {
    if (!state.settings) return;
    try {
      state.settings = await call('reset_usage');
      updateUsage(0, state.settings.daily_limit);
      toast('Compteur remis à zéro.', 'ok');
    } catch (e) {
      toast(e.message, 'error');
    }
  }

  async function onClearHistory() {
    if (!confirm("Effacer tout l'historique ?")) return;
    try {
      state.history = await call('history_clear');
      renderHistory();
      toast('Historique effacé.', 'ok');
    } catch (e) {
      toast(e.message, 'error');
    }
  }

  async function onTestKey() {
    const btn = $('testKeyBtn');
    const out = $('testResult');
    const s = collectSettings();
    btn.disabled = true;
    out.className = 'test-result';
    out.textContent = 'Vérification…';
    try {
      const msg = await call('test_key', { settings: s });
      out.className = 'test-result ok';
      out.textContent = '✓ ' + msg;
    } catch (e) {
      out.className = 'test-result err';
      out.textContent = '✕ ' + e.message;
    } finally {
      btn.disabled = false;
    }
  }

  async function enterCompact() {
    state.compact = true;
    document.body.classList.add('is-compact');
    try {
      await call('set_compact', { compact: true });
    } catch (_) {
      // L'interface passe quand même en mode compact : seule la fenêtre native
      // garde sa taille si le redimensionnement est refusé.
    }
  }

  async function exitCompact() {
    state.compact = false;
    document.body.classList.remove('is-compact');
    try {
      await call('set_compact', { compact: false });
    } catch (_) {
      // Idem : on ne bloque pas la sortie du mode compact.
    }
  }

  /* ── câblage ─────────────────────────────────────────── */

  function bindRecording() {
    $('recordBtn').addEventListener('click', toggleRecord);
    $('compactMic').addEventListener('click', toggleRecord);
    $('compactBtn').addEventListener('click', enterCompact);
    $('compactBtn2').addEventListener('click', enterCompact);
    $('compactClose').addEventListener('click', exitCompact);

    $('copyBtn').addEventListener('click', () => copyToClipboard($('transcript').value.trim()));
    $('typeBtn').addEventListener('click', () => insertText($('transcript').value.trim()));

    $('clearBtn').addEventListener('click', () => {
      setTranscript('');
      $('txMeta').textContent = '—';
    });

    $('transcript').addEventListener('input', updateWordCount);
  }

  function bindHistory() {
    $('historySearch').addEventListener('input', renderHistory);
    $('historyList').addEventListener('click', onHistoryClick);
    $('clearHistory').addEventListener('click', onClearHistory);
  }

  function bindSettings() {
    $$('#providerSeg button').forEach((b) =>
      b.addEventListener('click', () => selectProvider(b.dataset.provider, true))
    );

    $$('.eye').forEach((b) =>
      b.addEventListener('click', () => {
        const input = $(b.dataset.eye);
        const show = input.type === 'password';
        input.type = show ? 'text' : 'password';
        b.setAttribute('aria-pressed', show ? 'true' : 'false');
        b.replaceChildren(svgIcon(show ? '#i-eye-off' : '#i-eye'));
      })
    );

    ['geminiKey', 'geminiModel', 'groqKey', 'groqModel', 'cfKey', 'cfModel', 'language', 'prompt'].forEach(
      (id) => $(id).addEventListener('change', () => persistSettings(250))
    );

    ['streaming', 'apertureFallback', 'autoType', 'alwaysOnTop', 'autostart', 'closeToTray', 'dailyLimit', 'bubbleEnabled'].forEach(
      (id) =>
        $(id).addEventListener('change', async () => {
          persistSettings(120);
          if (id === 'streaming') updateStreamHint();
          // Effet immédiat, sans attendre le bouton Enregistrer.
          try {
            if (id === 'alwaysOnTop') await call('set_always_on_top', { value: $('alwaysOnTop').checked });
            if (id === 'autostart') await call('set_autostart', { enabled: $('autostart').checked });
            if (id === 'bubbleEnabled') {
              await call('set_bubble_enabled', { enabled: $('bubbleEnabled').checked });
              $('bubbleBtn').setAttribute('aria-pressed', $('bubbleEnabled').checked ? 'true' : 'false');
            }
          } catch (e) {
            toast(e.message, 'error');
          }
        })
    );

    $('bubbleBtn').addEventListener('click', async () => {
      const next = !$('bubbleEnabled').checked;
      $('bubbleEnabled').checked = next;
      $('bubbleBtn').setAttribute('aria-pressed', next ? 'true' : 'false');
      persistSettings(60);
      try {
        await call('set_bubble_enabled', { enabled: next });
        toast(next ? 'Bulle flottante affichée.' : 'Bulle flottante masquée.', 'ok');
      } catch (e) {
        toast(e.message, 'error');
      }
    });

    $('theme').addEventListener('change', () => {
      applyTheme($('theme').value);
      persistSettings(120);
    });

    $('themeBtn').addEventListener('click', toggleTheme);
    $('saveBtn').addEventListener('click', onSaveClick);
    $('testKeyBtn').addEventListener('click', onTestKey);
    $('openDataBtn').addEventListener('click', openDataFolder);
    $('aboutFolderBtn').addEventListener('click', openDataFolder);
    $('micSettingsBtn').addEventListener('click', openMicSettings);
    $('resetUsageBtn').addEventListener('click', onResetUsage);
  }

  function bindGlobalKeys() {
    $$('[data-url]').forEach((el) =>
      el.addEventListener('click', (e) => {
        e.preventDefault();
        call('open_url', { url: el.dataset.url }).catch((err) => toast(err.message, 'error'));
      })
    );

    document.addEventListener('keydown', (e) => {
      const typing = /^(INPUT|TEXTAREA|SELECT)$/.test(document.activeElement.tagName);
      if (e.key === 'Escape' && state.compact) {
        exitCompact();
        return;
      }
      if (e.code === 'Space' && !typing && !e.ctrlKey && !e.altKey && !e.metaKey) {
        e.preventDefault();
        toggleRecord();
      }
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'enter') {
        e.preventDefault();
        $('copyBtn').click();
      }
    });

    if (listen) {
      listen('hotkey-toggle', () => toggleRecord());
      listen('bubble-toggle', () => toggleRecord());
      // Bulle masquée/affichée depuis la bulle elle-même ou le tray :
      // synchroniser l'interrupteur sans redéclencher l'enregistrement.
      listen('bubble-enabled-changed', (event) => {
        const enabled = !!event.payload;
        $('bubbleEnabled').checked = enabled;
        $('bubbleBtn').setAttribute('aria-pressed', enabled ? 'true' : 'false');
        if (state.settings) state.settings.bubble_enabled = enabled;
      });
    }
  }

  function bind() {
    $$('.nav-item').forEach((b) => b.addEventListener('click', () => showPage(b.dataset.page)));
    bindRecording();
    bindHistory();
    bindSettings();
    bindGlobalKeys();
  }

  let booted = false;
  async function boot() {
    if (booted) return;
    booted = true;
    if (!invoke) {
      $('apiError').classList.remove('hidden');
      $('recordBtn').disabled = true;
      return;
    }
    bind();
    requestAnimationFrame(animationLoop);

    try {
      const s = await call('load_settings');
      state.settings = s;
      fillSettings(s);
      applyTheme(s.theme);
    } catch (e) {
      toast('Réglages illisibles : ' + e.message, 'error');
    }

    try {
      state.history = await call('history_list');
      renderHistory();
    } catch (_) {
      // Aucun fichier d'historique au premier lancement : la liste reste vide.
    }

    try {
      $('dataPath').textContent = await call('data_dir');
      $('versionPill').textContent = await call('app_version');
    } catch (_) {
      // Informations purement décoratives : on garde les valeurs par défaut.
    }

    try {
      const info = await call('mic_info');
      state.platform = info.platform || '';
      state.session = info.session || '';
      adaptToPlatform();
      if (!info.has_mic) {
        toast('Aucun micro détecté. Vérifie les paramètres audio du système.', 'error');
        $('recHint').textContent = 'Aucun micro détecté — ouvre « Paramètres micro du système » dans les réglages.';
      }
      if (!info.hotkey_ok && state.session !== 'wayland') {
        toast('Raccourci global indisponible : une autre application utilise Ctrl+Alt+Espace.', 'error');
      }
    } catch (_) {
      // La vérification du micro est indicative : l'app reste utilisable.
    }
    emitBubble('idle', { text: '' });
  }

  function adaptToPlatform() {
    const note = $('platformNote');
    if (state.platform === 'windows') {
      $('autostartLabel').textContent = 'Lancer avec Windows';
      $('micSettingsBtn').textContent = 'Autorisation micro Windows';
      return;
    }
    if (state.platform !== 'linux') return;
    $('autostartLabel').textContent = 'Lancer avec Linux';
    if (state.session === 'wayland') {
      note.textContent =
        'Session Wayland : le raccourci global peut ne pas être capté et ' +
        "l'insertion directe exige wtype (sway/Hyprland) ou ydotool. " +
        'Sinon, le texte est copié dans le presse-papiers (Ctrl+V) et ' +
        "l'application te le dit. La bulle flottante reste le moyen fiable de dicter.";
      note.classList.remove('hidden');
      $('hotkeyHint').textContent =
        'Sous Wayland, ce raccourci peut ne pas être capté : utilise la bulle flottante.';
    } else {
      note.textContent =
        'Session X11 : raccourci global et insertion directe du texte sont actifs.';
      note.classList.remove('hidden');
    }
  }

  window.addEventListener('DOMContentLoaded', boot);
})();
