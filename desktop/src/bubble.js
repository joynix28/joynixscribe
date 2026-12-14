/* JoynixScribe — bulle flottante desktop (façon Android).
   La bulle ne dicte pas elle-même : elle commande la fenêtre principale via
   Rust (bubble_toggle_dictation…) et reçoit l'état par l'événement
   'dictation-state' { phase, seconds, level, text, message, theme, provider }.
   Fenêtre transparente, toujours au-dessus, non-focusable (le focus reste
   dans l'application où le texte doit être inséré). */
(() => {
  'use strict';

  const T = window.__TAURI__;
  const invoke = T && T.core ? T.core.invoke.bind(T.core) : null;
  const listen = T && T.event ? T.event.listen.bind(T.event) : null;
  const currentWindow = T && T.window ? T.window.getCurrentWindow() : null;

  const $ = (id) => document.getElementById(id);
  const root = $('bubbleRoot');

  const state = {
    phase: 'idle', // idle | recording | transcribing | done | error
    expanded: false,
    text: '',
    seconds: 0,
    level: 0,
    levels: Array.from({ length: 28 }, () => 0),
    collapseTimer: null,
    hovering: false,
    lastLevelPush: 0,
    feedbackTimer: null,
  };

  const PHASE_LABEL = {
    idle: 'Prêt',
    recording: 'Enregistrement',
    transcribing: 'Transcription…',
    done: 'Terminé',
    error: 'Erreur',
  };

  async function call(cmd, args) {
    if (!invoke) throw new Error("Le pont applicatif n'est pas chargé.");
    return invoke(cmd, args);
  }

  function fmtTime(secs) {
    const s = Math.max(0, Math.floor(secs || 0));
    return String(Math.floor(s / 60)).padStart(2, '0') + ':' + String(s % 60).padStart(2, '0');
  }

  function setIcon(id, href) {
    const svg = $(id);
    if (!svg) return;
    const use = svg.querySelector('use');
    if (use) use.setAttribute('href', href);
  }

  /* ── déploiement / repli du panneau ──────────────────── */

  async function setExpanded(expanded) {
    if (state.expanded === expanded) return;
    state.expanded = expanded;
    $('bubbleCircle').classList.toggle('hidden', expanded);
    $('bubblePanel').classList.toggle('hidden', !expanded);
    try {
      await call('bubble_set_expanded', { expanded });
    } catch (_) {
      /* la fenêtre garde sa taille, l'interface reste utilisable */
    }
  }

  function scheduleCollapse(delayMs) {
    clearTimeout(state.collapseTimer);
    state.collapseTimer = setTimeout(() => {
      if (!state.hovering && state.phase !== 'recording' && state.phase !== 'transcribing') {
        setExpanded(false);
      }
    }, delayMs);
  }

  /* ── rendu de l'état reçu ────────────────────────────── */

  function render(payload) {
    const phase = payload.phase || 'idle';
    const wasRecording = state.phase === 'recording';
    state.phase = phase;
    if (typeof payload.seconds === 'number') state.seconds = payload.seconds;
    if (typeof payload.level === 'number') state.level = payload.level;
    if (typeof payload.text === 'string') state.text = payload.text;
    if (payload.theme) {
      document.documentElement.setAttribute('data-theme', payload.theme === 'light' ? 'light' : 'dark');
    }

    root.classList.toggle('is-recording', phase === 'recording');
    root.classList.toggle('is-busy', phase === 'transcribing');
    root.classList.toggle('is-error', phase === 'error');

    const recording = phase === 'recording';
    setIcon('circleIcon', recording ? '#i-stop' : '#i-mic');
    setIcon('panelMicIcon', recording ? '#i-stop' : '#i-mic');
    $('bubbleCircle').setAttribute('aria-label',
      recording ? 'Arrêter la dictée' : "Dicter avec JoynixScribe (clic droit : ouvrir l'application)");

    $('timerBadge').classList.toggle('hidden', !recording);
    $('timerBadge').textContent = fmtTime(state.seconds);
    $('panelTimer').textContent = fmtTime(state.seconds);
    $('panelState').textContent = PHASE_LABEL[phase] || 'Prêt';
    $('panelSub').textContent = payload.provider
      ? 'JoynixScribe · ' + payload.provider
      : 'JoynixScribe';

    const textEl = $('panelText');
    if (phase === 'error' && payload.message) {
      textEl.textContent = payload.message;
      textEl.className = 'panel-text is-error';
    } else if (state.text) {
      textEl.textContent = state.text;
      textEl.className = 'panel-text';
      textEl.scrollTop = textEl.scrollHeight;
    } else {
      textEl.textContent = recording ? 'Je t’écoute…' : 'Clique sur le micro et parle…';
      textEl.className = 'panel-text is-placeholder';
    }
    const hasText = !!state.text.trim();
    $('panelCopy').disabled = !hasText;
    $('panelInsert').disabled = !hasText;

    // Comme sur Android : le panneau se déploie pendant la dictée et montre
    // le résultat, puis se replie tout seul (sauf si on le survole).
    if (phase === 'recording' || phase === 'transcribing') {
      clearTimeout(state.collapseTimer);
      setExpanded(true);
    } else if (phase === 'done' || phase === 'error') {
      setExpanded(true);
      scheduleCollapse(phase === 'done' ? 7000 : 9000);
    } else if (phase === 'idle' && !wasRecording) {
      /* simple synchronisation de thème : ne pas replier de force */
    }
  }

  /* ── forme d'onde ────────────────────────────────────── */

  function drawWave(now) {
    if (state.phase === 'recording' && now - state.lastLevelPush > 70) {
      state.lastLevelPush = now;
      state.levels.shift();
      state.levels.push(Math.min(1, (state.level || 0) * 7));
    } else if (state.phase !== 'recording') {
      state.levels = state.levels.map((v) => v * 0.88);
    }
    const canvas = $('panelWave');
    if (state.expanded && canvas && canvas.getContext) {
      const dpr = window.devicePixelRatio || 1;
      const w = canvas.clientWidth || 300;
      const h = canvas.clientHeight || 34;
      const pw = Math.max(1, Math.round(w * dpr));
      const ph = Math.max(1, Math.round(h * dpr));
      if (canvas.width !== pw || canvas.height !== ph) {
        canvas.width = pw;
        canvas.height = ph;
      }
      const ctx = canvas.getContext('2d');
      if (ctx) {
        ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
        ctx.clearRect(0, 0, w, h);
        const n = state.levels.length;
        const gap = 3;
        const bw = Math.max(2, (w - gap * (n - 1)) / n);
        const grad = ctx.createLinearGradient(0, 0, w, 0);
        grad.addColorStop(0, '#7c5cff');
        grad.addColorStop(0.65, '#c4b5fd');
        grad.addColorStop(1, '#7de2d1');
        ctx.fillStyle = state.phase === 'recording' ? grad : 'rgba(151,147,173,0.35)';
        for (let i = 0; i < n; i++) {
          const v = Math.max(0.06, Math.min(1, state.levels[i]));
          const bh = Math.max(3, v * (h - 4));
          const x = i * (bw + gap);
          const y = (h - bh) / 2;
          const r = Math.min(2.5, bw / 2, bh / 2);
          ctx.beginPath();
          ctx.moveTo(x + r, y);
          ctx.arcTo(x + bw, y, x + bw, y + bh, r);
          ctx.arcTo(x + bw, y + bh, x, y + bh, r);
          ctx.arcTo(x, y + bh, x, y, r);
          ctx.arcTo(x, y, x + bw, y, r);
          ctx.closePath();
          ctx.fill();
        }
      }
    }
    requestAnimationFrame(drawWave);
  }

  /* ── glisser-déplacer vs clic ────────────────────────── */
  /* Un appui qui bouge de plus de quelques pixels déplace la fenêtre
     (startDragging natif) ; un appui immobile est un clic. */

  function makeDraggable(el, onClick, ignoreButtons) {
    let startX = 0;
    let startY = 0;
    let dragging = false;
    let armed = false;
    el.addEventListener('pointerdown', (e) => {
      if (e.button !== 0) return;
      if (ignoreButtons && e.target.closest('button')) return;
      armed = true;
      startX = e.clientX;
      startY = e.clientY;
      dragging = false;
    });
    el.addEventListener('pointermove', (e) => {
      if (!armed || dragging || !(e.buttons & 1)) return;
      if (Math.abs(e.clientX - startX) + Math.abs(e.clientY - startY) > 5) {
        dragging = true;
        if (currentWindow && currentWindow.startDragging) {
          currentWindow.startDragging().catch(() => {});
        }
      }
    });
    el.addEventListener('pointerup', (e) => {
      if (e.button !== 0) return;
      if (armed && !dragging && onClick) onClick();
      armed = false;
      dragging = false;
    });
  }

  function feedback(message) {
    const sub = $('panelSub');
    const previous = sub.textContent;
    sub.textContent = message;
    clearTimeout(state.feedbackTimer);
    state.feedbackTimer = setTimeout(() => { sub.textContent = previous; }, 2600);
  }

  /* ── câblage ─────────────────────────────────────────── */

  function bind() {
    makeDraggable($('bubbleCircle'), () => {
      call('bubble_toggle_dictation').catch(() => {});
    });
    // L'en-tête du panneau sert de poignée (les boutons restent cliquables).
    makeDraggable($('panelHead'), null, true);
    $('panelMic').addEventListener('pointerdown', (e) => e.stopPropagation());
    $('panelMic').addEventListener('click', () => {
      call('bubble_toggle_dictation').catch(() => {});
    });

    // Clic droit = ouvrir la fenêtre principale.
    document.addEventListener('contextmenu', (e) => {
      e.preventDefault();
      call('bubble_open_main').catch(() => {});
    });

    $('panelOpen').addEventListener('click', () => call('bubble_open_main').catch(() => {}));
    $('panelHide').addEventListener('click', () => call('bubble_hide').catch(() => {}));
    $('panelCollapse').addEventListener('click', () => setExpanded(false));

    $('panelCopy').addEventListener('click', async () => {
      try {
        await call('copy_text', { text: state.text.trim() });
        feedback('Texte copié');
      } catch (e) {
        feedback(String(e && e.message ? e.message : e));
      }
    });
    $('panelInsert').addEventListener('click', async () => {
      try {
        const r = await call('type_text', { text: state.text.trim() });
        feedback(r && r.method === 'clipboard'
          ? 'Copié — colle avec Ctrl+V'
          : 'Texte inséré');
        if (r && r.method === 'typed') scheduleCollapse(1200);
      } catch (e) {
        feedback(String(e && e.message ? e.message : e));
      }
    });

    const panel = $('bubblePanel');
    panel.addEventListener('pointerenter', () => {
      state.hovering = true;
      clearTimeout(state.collapseTimer);
    });
    panel.addEventListener('pointerleave', () => {
      state.hovering = false;
      if (state.phase === 'done' || state.phase === 'error') scheduleCollapse(3500);
    });

    if (listen) {
      listen('dictation-state', (event) => render(event.payload || {}));
    }
  }

  async function boot() {
    bind();
    requestAnimationFrame(drawWave);
    // Thème initial depuis les réglages (avant le premier événement d'état).
    try {
      const s = await call('load_settings');
      if (s && s.theme) {
        document.documentElement.setAttribute('data-theme', s.theme === 'light' ? 'light' : 'dark');
      }
      if (s && s.provider) $('panelSub').textContent = 'JoynixScribe · ' + s.provider;
    } catch (_) {
      /* thème sombre par défaut */
    }
  }

  window.addEventListener('DOMContentLoaded', boot);
})();
