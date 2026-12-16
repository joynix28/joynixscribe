package com.botillon.flowscribe.service

import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.botillon.flowscribe.JoynixScribeApp
import com.botillon.flowscribe.MainActivity
import com.botillon.flowscribe.Permissions
import com.botillon.flowscribe.ai.EngineInput
import com.botillon.flowscribe.ai.GeminiLiveClient
import com.botillon.flowscribe.ai.Http
import com.botillon.flowscribe.ai.EngineResult
import com.botillon.flowscribe.ai.TranscriptionEngine
import com.botillon.flowscribe.audio.AudioRecorder
import com.botillon.flowscribe.audio.WavEncoder
import com.botillon.flowscribe.data.ApiKeyEntry
import com.botillon.flowscribe.data.ApiKeyStore
import com.botillon.flowscribe.data.AppSettings
import com.botillon.flowscribe.data.BubbleGesture
import com.botillon.flowscribe.data.DictionaryEntry
import com.botillon.flowscribe.data.HistoryEntry
import com.botillon.flowscribe.data.InsertMode
import com.botillon.flowscribe.data.PromptDefaults
import com.botillon.flowscribe.data.PromptPreset
import com.botillon.flowscribe.data.Provider
import com.botillon.flowscribe.data.SettingsStore
import com.botillon.flowscribe.text.PunctuationProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Bulle flottante : fenêtre overlay Compose + enregistrement + orchestration IA.
 * Le service tourne en premier plan (type microphone) mais n'ouvre le micro
 * qu'entre le tap de départ et le tap d'arrêt.
 */
class FloatingBubbleService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // Lazy : applicationContext n'est fiable qu'après onCreate.
    private val recorder by lazy { AudioRecorder(applicationContext) }
    private val _state = MutableStateFlow(OverlayState())
    val state: StateFlow<OverlayState> = _state.asStateFlow()

    private lateinit var windowManager: WindowManager
    private var overlay: BubbleOverlayView? = null
    private var params: WindowManager.LayoutParams? = null

    private lateinit var settingsStore: SettingsStore
    private lateinit var keyStore: ApiKeyStore
    private lateinit var engine: TranscriptionEngine

    private var settings = AppSettings()
    private var prompts: List<PromptPreset> = emptyList()
    private var dictionary: List<DictionaryEntry> = emptyList()

    private var timerJob: Job? = null
    private var previewJob: Job? = null
    private var transcribeJob: Job? = null
    private var dismissJob: Job? = null
    private var observeJob: Job? = null

    @Volatile private var recording = false
    @Volatile private var previewInFlight = false
    private var lastWav: ByteArray? = null
    private val amplitudes = ArrayDeque<Float>()

    private var savedX = -1
    private var savedY = -1

    private var currentAppName = ""
    private var currentAppPackage = ""

    // Réglages chargés au moins une fois (démarrage via le clavier IME :
    // on attend les vrais réglages avant de lancer la dictée).
    private var settingsLoaded = false
    private var pendingStart = false

    @Volatile private var stopping = false

    // Mode streaming par segments (repli Groq / Cloudflare / Aperture…)
    private var committedText = ""
    private var segmentStartBytes = 0
    private var streamJob: Job? = null
    private var lastSpeechMs = 0L
    private var speechSeenInSegment = false
    private var streamInsertedText = ""
    private var streamUninsertedText = ""
    private var streamFailedSegments = 0

    // Mode Gemini Live (WebSocket, quasi instantané)
    private var liveClient: GeminiLiveClient? = null
    private var liveKey: ApiKeyEntry? = null
    private var liveActive = false
    private var liveError: String? = null
    private var liveErrorCode: Int? = null
    private var liveFinalReceived = false
    private var liveCommittedRaw = ""
    private var liveInsertedText = ""
    private var liveUninsertedText = ""
    private var liveUsageTokens = 0L
    private var liveStyleSimplified = false
    private var livePromptName = ""
    /** Live tombé en cours de dictée : les segments prennent le relais. */
    private var liveTakeoverSegments = false

    // Chaîne d'insertions sérialisées (finals Live / segments, dans l'ordre).
    private var insertChain: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        setRunning(true)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val app = application as JoynixScribeApp
        settingsStore = app.settingsStore
        keyStore = app.keyStore
        engine = app.engine

        val prefs = getSharedPreferences("flowscribe_bubble", MODE_PRIVATE)
        savedX = prefs.getInt("x", -1)
        savedY = prefs.getInt("y", -1)

        Notifications.ensureChannels(this)
        val foregroundStarted = runCatching {
            ServiceCompat.startForeground(
                this,
                Notifications.SERVICE_ID,
                Notifications.bubble(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        }.isSuccess

        if (!foregroundStarted) {
            Log.w(TAG, "Impossible de démarrer le service au premier plan")
            stopSelf()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Permission overlay absente")
            stopSelf()
            return
        }

        attachOverlay()
        observeSettings()
    }

    private fun attachOverlay() {
        val view = BubbleOverlayView(this, state, actions())
        overlay = view
        val layout = WindowManager.LayoutParams(
            collapsedSize(),
            collapsedSize(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val bounds = screenBounds()
            if (savedX < 0 || savedY < 0) {
                x = bounds.width() - collapsedSize() - dp(12)
                y = (bounds.height() * 0.34f).roundToInt()
            } else {
                x = savedX.coerceIn(0, (bounds.width() - collapsedSize()).coerceAtLeast(0))
                y = savedY.coerceIn(0, (bounds.height() - collapsedSize()).coerceAtLeast(0))
            }
            windowAnimations = 0
        }
        params = layout
        runCatching {
            windowManager.addView(view.view, layout)
            view.attach()
        }.onFailure {
            Log.e(TAG, "Ajout de la bulle impossible", it)
            stopSelf()
        }
    }

    private fun observeSettings() {
        observeJob?.cancel()
        observeJob = scope.launch {
            combine(
                settingsStore.settings,
                settingsStore.prompts,
                settingsStore.dictionary,
            ) { s, p, d -> Triple(s, p, d) }.collect { (s, p, d) ->
                settings = s
                prompts = p
                dictionary = d
                _state.update {
                    it.copy(
                        settings = s,
                        prompts = p,
                        activePromptId = s.activePromptId,
                        accessibilityConnected = DictationAccessibilityService.isConnected,
                    )
                }
                if (_state.value.phase == BubblePhase.IDLE) {
                    resize(collapsedSize(), collapsedSize())
                }
                if (!settingsLoaded) {
                    settingsLoaded = true
                    if (pendingStart) {
                        pendingStart = false
                        startRecording()
                    }
                }
            }
        }
    }

    private fun actions(): OverlayActions = OverlayActions(
        onTap = {
            when (_state.value.phase) {
                BubblePhase.IDLE -> startRecording()
                BubblePhase.RECORDING -> scope.launch { stopRecording() }
                BubblePhase.RESULT, BubblePhase.ERROR, BubblePhase.MENU -> dismiss()
                BubblePhase.PROCESSING -> Unit
            }
        },
        onLongPress = {
            when (_state.value.phase) {
                BubblePhase.IDLE -> openMenu()
                BubblePhase.MENU, BubblePhase.RESULT, BubblePhase.ERROR -> dismiss()
                else -> Unit
            }
        },
        onPressStart = {
            if (settings.bubbleGesture == BubbleGesture.HOLD &&
                _state.value.phase == BubblePhase.IDLE
            ) {
                startRecording()
            }
        },
        onPressEnd = { released ->
            if (settings.bubbleGesture == BubbleGesture.HOLD && recording) {
                if (released) scope.launch { stopRecording() } else cancelDictation()
            }
        },
        onStop = { scope.launch { stopRecording() } },
        onCancel = { cancelDictation() },
        onDismiss = { dismiss() },
        onCopy = { copyResult() },
        onRetry = { retry() },
        onOpenApp = { openApp() },
        onCloseBubble = { stopSelf() },
        onSelectPrompt = { id ->
            scope.launch {
                settingsStore.setActivePrompt(id)
                _state.update { it.copy(activePromptId = id) }
            }
        },
        onDrag = { dx, dy -> drag(dx, dy) },
        onDragEnd = { snapToEdge() },
    )

    // ---------------------------------------------------------------- recording

    private fun startRecording() {
        if (recording || stopping) return
        if (_state.value.phase == BubblePhase.PROCESSING) return
        if (!settingsLoaded) {
            // Démarrage demandé par le clavier avant le premier chargement
            // des réglages : on diffère plutôt que dicter avec les défauts.
            pendingStart = true
            return
        }
        if (!Permissions.hasMicrophone(this)) {
            showError("Autorise le micro dans JoynixScribe pour dicter.")
            return
        }
        // Pendant que l'utilisateur parle, on préchauffe les connexions
        // fournisseurs pour gagner le handshake TLS à l'envoi.
        Http.warmUpProviders()
        dismissJob?.cancel()
        val appContext = DictationAccessibilityService.instance?.currentAppContext()
        currentAppName = appContext?.first.orEmpty()
        currentAppPackage = appContext?.second.orEmpty()
        _state.update {
            it.copy(
                phase = BubblePhase.RECORDING,
                elapsedMs = 0,
                level = 0f,
                amplitudes = emptyList(),
                partialText = "",
                resultText = "",
                errorText = "",
                insertionNote = "",
                copied = false,
                usageTokens = 0,
                usageAudioSeconds = 0.0,
                usageNeurons = 0.0,
                appName = currentAppName,
                appPackage = currentAppPackage,
                promptName = "",
            )
        }
        amplitudes.clear()
        // En mode « maintenir », la fenêtre reste une bulle : le panneau ne doit
        // pas casser le geste avant le relâchement du doigt.
        if (settings.bubbleGesture != BubbleGesture.HOLD) expand()

        // Réinitialisation streaming / Live.
        committedText = ""
        segmentStartBytes = 0
        lastSpeechMs = 0L
        speechSeenInSegment = false
        streamInsertedText = ""
        streamUninsertedText = ""
        streamFailedSegments = 0
        liveActive = false
        liveError = null
        liveErrorCode = null
        liveFinalReceived = false
        liveCommittedRaw = ""
        liveInsertedText = ""
        liveUninsertedText = ""
        liveUsageTokens = 0L
        liveStyleSimplified = false
        livePromptName = ""
        liveTakeoverSegments = false
        insertChain = null

        // Gemini Live : connexion dès le début de la dictée, audio envoyé au
        // fil de l'eau. L'enregistrement complet continue en parallèle pour
        // le repli fichier si Live échoue avant tout transcript final.
        val live = prepareGeminiLive()
        recorder.pcmCallback = if (live != null) {
            { chunk -> live.sendAudio(chunk) }
        } else {
            null
        }

        val started = recorder.start(scope, settings.micMode)
        if (!started) {
            recorder.pcmCallback = null
            live?.close()
            liveClient = null
            liveActive = false
            showError("Micro indisponible. Vérifie qu'aucune autre app ne l'utilise.")
            return
        }
        recording = true
        setDictationState(true, "")
        haptic(14)
        updateNotification("Enregistrement en cours", "Appuyez sur ■ pour terminer")

        if (settings.streamingMode && !liveActive) {
            streamJob?.cancel()
            streamJob = scope.launch { runStreamingLoop() }
        }

        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive && recording) {
                delay(90)
                val level = recorder.level.value
                amplitudes.addLast(level)
                while (amplitudes.size > 30) amplitudes.removeFirst()
                _state.update {
                    it.copy(
                        elapsedMs = recorder.elapsedMs,
                        level = level,
                        amplitudes = amplitudes.toList(),
                    )
                }
                // Le panneau du clavier suit le partiel affiché dans la bulle.
                _partialTextState.value = _state.value.partialText
                if (recorder.elapsedMs >= settings.maxDurationSec * 1000L) {
                    stopRecording()
                    break
                }
            }
        }

        previewJob?.cancel()
        // L'aperçu par requêtes fichier est redondant (et coûteux) dès que le
        // streaming Live ou par segments fournit déjà le texte au fil de l'eau.
        if (settings.livePreview && !settings.streamingMode) {
            previewJob = scope.launch {
                delay(settings.previewIntervalMs)
                while (isActive && recording) {
                    if (!previewInFlight) {
                        val wav = recorder.snapshotWav()
                        if (wav != null) {
                            previewInFlight = true
                            val result = runCatching {
                                engine.transcribe(
                                    EngineInput(
                                        wav = wav,
                                        settings = settings,
                                        prompts = prompts,
                                        dictionary = dictionary,
                                        preview = true,
                                        appName = currentAppName,
                                        appPackage = currentAppPackage,
                                    ),
                                )
                            }.getOrNull()
                            previewInFlight = false
                            if (result is EngineResult.Success && recording) {
                                _state.update {
                                    it.copy(partialText = PunctuationProcessor.preview(result.data.text))
                                }
                            }
                        }
                    }
                    delay(settings.previewIntervalMs)
                }
            }
        }
    }

    /**
     * Prépare une session Gemini Live si les conditions sont réunies :
     * mode streaming + Gemini principal + Live activé + clé utilisable
     * (plafond quotidien et cooldowns respectés, comme dans le moteur).
     *
     * Style : Live SMART ponctue et nettoie, mais n'applique pas les styles
     * personnalisés (email, notes…). Choix assumé pour le quasi-instantané :
     * on utilise quand même Live, avec dictionnaire et typographie locale, et
     * la note de fin signale « Live (style simplifié) ». Pour le style complet,
     * désactiver Gemini Live dans les réglages.
     */
    private fun prepareGeminiLive(): GeminiLiveClient? {
        if (!settings.streamingMode || !settings.geminiLiveEnabled) return null
        if (settings.primary != Provider.GEMINI) return null
        val key = keyStore.usableKeys(Provider.GEMINI, settings.dailyKeyRequestLimit)
            .firstOrNull() ?: return null

        val prompt = choosePrompt()
        liveStyleSimplified = prompt.id != PromptDefaults.CLEAN_ID
        livePromptName = prompt.name
        liveKey = key
        keyStore.touch(Provider.GEMINI, key.id)

        val client = GeminiLiveClient(
            apiKey = key.secret,
            languageCodes = languageCodesFor(settings.language),
            customVocabulary = dictionary
                .filter { it.enabled && it.term.isNotBlank() }
                .map { it.term.trim() }
                .distinct()
                .take(60),
            mode = GeminiLiveClient.MODE_SMART,
            scope = scope,
            onInterim = { interim ->
                scope.launch { onLiveInterim(interim) }
            },
            onFinal = { cumulative ->
                scope.launch { onLiveFinal(cumulative) }
            },
            onError = { message, code ->
                scope.launch {
                    if (liveError == null) {
                        liveError = message
                        liveErrorCode = code
                    }
                    Log.w(TAG, "Gemini Live indisponible, reprise par segments")
                    // Reprise immédiate par le streaming par segments pour ne
                    // pas perdre la fin de la dictée : depuis le début si rien
                    // n'a été reçu, depuis maintenant si des finals sont déjà
                    // écrits dans le champ.
                    if (recording && liveActive && !liveTakeoverSegments) {
                        liveTakeoverSegments = true
                        recorder.pcmCallback = null
                        segmentStartBytes = if (liveFinalReceived) recorder.pcmSize() else 0
                        speechSeenInSegment = false
                        lastSpeechMs = recorder.elapsedMs
                        if (code == 401 || code == 403 || code == 429) {
                            liveKey?.let { failedKey ->
                                keyStore.markFailure(
                                    Provider.GEMINI,
                                    failedKey.id,
                                    cooldownForLiveError(code),
                                    message,
                                )
                            }
                        }
                        streamJob?.cancel()
                        streamJob = scope.launch { runStreamingLoop() }
                    }
                }
            },
            onUsageTokens = { tokens ->
                if (tokens > liveUsageTokens) liveUsageTokens = tokens
            },
        )
        liveClient = client
        liveActive = true
        client.start()
        return client
    }

    private fun choosePrompt(): PromptPreset {
        if (settings.appAwarePrompts && currentAppPackage.isNotBlank()) {
            prompts.firstOrNull { it.matchesPackage(currentAppPackage) }?.let { return it }
        }
        return prompts.firstOrNull { it.id == settings.activePromptId }
            ?: prompts.firstOrNull()
            ?: PromptDefaults.builtIn.first()
    }

    private fun languageCodesFor(language: String): List<String> = when (language) {
        "fr" -> listOf("fr-FR")
        "en" -> listOf("en-US")
        "es" -> listOf("es-ES")
        "de" -> listOf("de-DE")
        "it" -> listOf("it-IT")
        "pt" -> listOf("pt-PT")
        "nl" -> listOf("nl-NL")
        else -> emptyList()
    }

    /** Partiel Live : bulle + zone de composition du clavier, jamais d'écriture définitive. */
    private fun onLiveInterim(interim: String) {
        if (!recording || !liveActive) return
        val (deltaRaw, _) = liveDelta(liveCommittedRaw, interim)
        val delta = processLiveFragment(deltaRaw, liveInsertedText)
        val display = joinTexts(liveInsertedText, delta)
        _state.update { it.copy(partialText = display) }
        _partialTextState.value = display
        // Composition uniquement via le clavier : via l'accessibilité, un
        // partiel réécrit en boucle créerait des doublons. Sans clavier, le
        // partiel reste dans la bulle et les finals s'écrivent au fil de l'eau.
        if (delta.isNotBlank() &&
            (settings.insertMode == InsertMode.AUTO || settings.insertMode == InsertMode.KEYBOARD)
        ) {
            JoynixKeyboardService.setComposing(delta, settings.autoSpace)
        }
    }

    /** Final Live (cumulatif en SMART) : on n'écrit que le delta nouveau. */
    private fun onLiveFinal(cumulative: String) {
        if (!liveActive) return
        liveFinalReceived = true
        val (deltaRaw, newCommitted) = liveDelta(liveCommittedRaw, cumulative)
        liveCommittedRaw = newCommitted
        val delta = processLiveFragment(deltaRaw, liveInsertedText)
        if (delta.isBlank()) {
            // Le final ne rajoute rien : retirer la composition provisoire.
            JoynixKeyboardService.clearComposing()
            return
        }
        enqueueInsert {
            val outcome = TextInserter.insert(
                context = this@FloatingBubbleService,
                text = delta,
                mode = settings.insertMode,
                autoSpace = settings.autoSpace,
                allowClipboard = false,
            )
            if (outcome.inserted) {
                liveInsertedText = joinTexts(liveInsertedText, delta)
            } else {
                liveUninsertedText = joinTexts(liveUninsertedText, delta)
                JoynixKeyboardService.clearComposing()
            }
            val display = joinTexts(liveInsertedText, liveUninsertedText)
            _state.update { it.copy(partialText = display) }
            _partialTextState.value = display
        }
    }

    /**
     * Delta entre le transcript déjà commité et le nouveau transcript.
     * En SMART, le final est cumulatif mais peut réviser la ponctuation du
     * début (« Bonjour je… » → « Bonjour, je… ») : un simple diff de préfixe
     * réécrirait tout. On s'ancre donc sur les derniers mots déjà commités.
     * @return (delta à écrire, nouveau transcript commité de référence)
     */
    private fun liveDelta(committed: String, incoming: String): Pair<String, String> {
        val next = incoming.trim()
        val previous = committed.trim()
        if (next.isEmpty()) return "" to committed
        if (previous.isEmpty()) return next to next
        if (next == previous) return "" to committed
        if (next.startsWith(previous)) {
            return next.substring(previous.length).trim() to next
        }
        if (previous.startsWith(next)) return "" to committed

        // Ancrage sur les derniers mots commités (comparaison sans ponctuation).
        val previousWords = previous.split(Regex("\\s+")).filter { it.isNotBlank() }
        val incomingWords = wordRanges(next)
        fun normalize(word: String): String =
            word.lowercase().trim { !it.isLetterOrDigit() }
        val previousNormalized = previousWords.map { normalize(it) }
        val incomingNormalized = incomingWords.map { normalize(it.first) }

        val maxAnchor = minOf(4, previousNormalized.size)
        for (anchorSize in maxAnchor downTo 1) {
            val anchor = previousNormalized.takeLast(anchorSize)
            // Dernière occurrence de l'ancre dans le nouveau transcript.
            var foundEnd = -1
            for (index in 0..incomingNormalized.size - anchorSize) {
                if (incomingNormalized.subList(index, index + anchorSize) == anchor) {
                    foundEnd = incomingWords[index + anchorSize - 1].second
                }
            }
            if (foundEnd >= 0) {
                val delta = next.substring(foundEnd).trim()
                    .trimStart(',', ';', ':', ' ')
                return delta to next
            }
        }

        // Aucune ancre : si le nouveau texte est plus court, c'est sans doute
        // un delta de segment (comportement VERBATIM) ; s'il est plus long,
        // c'est une révision cumulative, on prend ce qui dépasse le nombre de
        // mots déjà commités. Dans les deux cas, pas de doublon.
        return if (incomingWords.size <= previousWords.size) {
            next to "$previous $next"
        } else {
            val deltaStart = incomingWords[previousWords.size - 1].second
            next.substring(deltaStart).trim().trimStart(',', ';', ':', ' ') to next
        }
    }

    /** Mots du texte avec l'indice de fin (exclusif) de chacun. */
    private fun wordRanges(text: String): List<Pair<String, Int>> {
        val result = mutableListOf<Pair<String, Int>>()
        var index = 0
        while (index < text.length) {
            while (index < text.length && text[index].isWhitespace()) index++
            if (index >= text.length) break
            val start = index
            while (index < text.length && !text[index].isWhitespace()) index++
            result.add(text.substring(start, index) to index)
        }
        return result
    }

    /** Dictionnaire + typographie locale sur un fragment, sans point forcé. */
    private fun processLiveFragment(deltaRaw: String, alreadyInserted: String): String {
        val clean = deltaRaw.trim()
        if (clean.isEmpty()) return ""
        val lastChar = alreadyInserted.trimEnd().lastOrNull()
        val capitalizeFirst = alreadyInserted.isBlank() ||
            (lastChar != null && lastChar in ".!?…\n")
        return PunctuationProcessor.processStreaming(
            raw = clean,
            settings = settings,
            dictionary = dictionary,
            capitalizeFirst = capitalizeFirst,
        )
    }

    private fun joinTexts(left: String, right: String): String = when {
        left.isBlank() -> right.trim()
        right.isBlank() -> left
        else -> left.trimEnd() + " " + right.trim()
    }

    /** Sérialise les insertions de fragments dans l'ordre d'arrivée. */
    private fun enqueueInsert(block: suspend () -> Unit) {
        val previous = insertChain
        insertChain = scope.launch {
            previous?.join()
            runCatching { block() }
                .onFailure { Log.w(TAG, "Insertion de fragment impossible", it) }
        }
    }

    private suspend fun stopRecording() {
        if (!recording || stopping) return
        stopping = true
        val stopStartedAt = System.currentTimeMillis()
        try {
            recording = false
            setDictationState(false, _state.value.partialText)
            timerJob?.cancel()
            previewJob?.cancel()
            _state.update { it.copy(phase = BubblePhase.PROCESSING) }
            if (settings.bubbleGesture == BubbleGesture.HOLD) expand()
            updateNotification("Transcription…", "Un seul appel, réponse rapide")
            haptic(18)

            val wasLive = liveActive && !liveTakeoverSegments
            val wasStreaming = settings.streamingMode && !wasLive

            // Streaming par segments : laisser le segment en cours se terminer
            // (transcription + insertion) avant de finaliser le reste, sinon
            // le même audio serait transcrit et inséré deux fois.
            if (wasStreaming) {
                val loop = streamJob
                if (loop != null) {
                    kotlinx.coroutines.withTimeoutOrNull(15_000L) { loop.join() }
                }
                streamJob = null
            }

            // Segment restant récupéré avant l'arrêt (stop() vide le buffer).
            val remainingSegment: ByteArray? = if (wasStreaming) {
                val end = recorder.pcmSize()
                if (end - segmentStartBytes >= MIN_SEGMENT_BYTES) {
                    val bytes = recorder.pcmSlice(segmentStartBytes, end)
                    segmentStartBytes = end
                    bytes
                } else {
                    null
                }
            } else {
                null
            }

            // Arrêt de la capture : le dernier fragment PCM (< 100 ms) est
            // émis vers Live pendant la fermeture du thread de lecture.
            val recordingResult = withContext(Dispatchers.IO) { recorder.stop() }
            recorder.pcmCallback = null
            if (recordingResult != null) lastWav = recordingResult.wav
            val durationSec = (recordingResult?.durationMs ?: 0L) / 1000.0

            when {
                wasLive -> finishLiveDictation(recordingResult, durationSec, stopStartedAt)
                wasStreaming -> finishSegmentDictation(recordingResult, stopStartedAt, remainingSegment)
                recordingResult == null || recordingResult.pcmBytes < 6_000 -> {
                    _state.update { it.copy(phase = BubblePhase.IDLE, partialText = "") }
                    setDictationState(false, "")
                    updateNotification()
                    showError("Dictée trop courte, réessaie en parlant un peu plus longtemps.")
                }
                else -> transcribe(recordingResult.wav)
            }
        } finally {
            stopping = false
        }
    }

    /**
     * Fin de dictée Gemini Live : audioStreamEnd, attente du final, écriture
     * du reste. Si Live a échoué avant tout final, repli transparent sur le
     * moteur fichier avec l'enregistrement complet : la dictée n'est pas perdue.
     */
    private suspend fun finishLiveDictation(
        recordingResult: com.botillon.flowscribe.audio.Recording?,
        durationSec: Double,
        stopStartedAt: Long,
    ) {
        val client = liveClient
        client?.finishAndAwait(2_500L)
        // Laisser les insertions de fragments en file se terminer.
        insertChain?.join()
        client?.close()
        liveClient = null
        val key = liveKey
        liveKey = null

        val fullText = joinTexts(liveInsertedText, liveUninsertedText)
        val latencyMs = System.currentTimeMillis() - stopStartedAt

        if (!liveFinalReceived || fullText.isBlank()) {
            // Échec Live avant tout texte utile (ou silence complet).
            JoynixKeyboardService.clearComposing()
            if (key != null && liveError != null) {
                keyStore.markFailure(
                    Provider.GEMINI,
                    key.id,
                    cooldownForLiveError(liveErrorCode),
                    liveError,
                )
            }
            liveActive = false
            if (recordingResult != null && recordingResult.pcmBytes >= 6_000) {
                // Repli : transcription fichier de l'audio complet.
                transcribe(recordingResult.wav)
            } else {
                _state.update { it.copy(phase = BubblePhase.IDLE, partialText = "") }
                setDictationState(false, "")
                updateNotification()
                showError(
                    liveError?.let { "$it. Dictée trop courte pour le repli." }
                        ?: "Aucune parole détectée, réessaie.",
                )
            }
            return
        }

        // Succès Live : comptage d'usage sur la clé (durée audio + tokens si
        // le serveur les a fournis), comme le fait le moteur fichier.
        if (key != null) {
            keyStore.markSuccess(Provider.GEMINI, key.id)
            keyStore.recordUsage(
                provider = Provider.GEMINI,
                id = key.id,
                tokens = liveUsageTokens,
                audioSeconds = durationSec,
            )
        }
        liveActive = false

        var note: String
        var copied = false
        when {
            liveUninsertedText.isBlank() -> {
                note = "Écrit en direct (Gemini Live)"
            }
            liveInsertedText.isBlank() -> {
                TextInserter.copyToClipboard(this, fullText)
                copied = true
                note = "Aucun champ actif · texte copié"
            }
            else -> {
                TextInserter.copyToClipboard(this, liveUninsertedText)
                copied = true
                note = "Début écrit en direct · fin copiée (champ perdu)"
            }
        }
        if (liveError != null) note += " · Live interrompu en cours de route"
        if (liveStyleSimplified) note += " · Live (style simplifié)"

        showStreamResult(
            text = fullText,
            providerLabel = "Gemini Live",
            model = GeminiLiveClient.MODEL,
            latencyMs = latencyMs,
            note = note,
            copied = copied,
            usageTokens = liveUsageTokens,
            usageAudioSeconds = durationSec,
            promptName = livePromptName,
            historyProviderId = Provider.GEMINI.id,
        )
    }

    private fun cooldownForLiveError(httpCode: Int?): Long = when (httpCode) {
        401, 403 -> 30 * 60_000L
        429 -> 60_000L
        else -> 10_000L
    }

    /**
     * Fin de dictée en streaming par segments : chaque segment a déjà été
     * inséré dès sa transcription ; il ne reste que le segment final.
     */
    private suspend fun finishSegmentDictation(
        recordingResult: com.botillon.flowscribe.audio.Recording?,
        stopStartedAt: Long,
        remainingSegment: ByteArray?,
    ) {
        // Segment restant, déjà réclamé avant l'arrêt de la capture.
        if (remainingSegment != null) {
            finalizeSegment(remainingSegment)
        }
        insertChain?.join()

        // Préfixe déjà écrit par Gemini Live avant sa chute éventuelle.
        val livePrefix = joinTexts(liveInsertedText, liveUninsertedText)
        val fullText = joinTexts(livePrefix, committedText)
        if (liveTakeoverSegments && liveFinalReceived) {
            liveKey?.let { key ->
                keyStore.recordUsage(
                    provider = Provider.GEMINI,
                    id = key.id,
                    tokens = liveUsageTokens,
                    audioSeconds = 0.0,
                )
            }
            liveKey = null
            liveClient?.close()
            liveClient = null
            liveActive = false
        }

        if (fullText.isBlank()) {
            // Aucun segment exploitable : repli sur la transcription complète.
            if (recordingResult != null && recordingResult.pcmBytes >= 6_000) {
                transcribe(recordingResult.wav)
            } else {
                _state.update { it.copy(phase = BubblePhase.IDLE, partialText = "") }
                setDictationState(false, "")
                updateNotification()
                showError("Dictée trop courte, réessaie en parlant un peu plus longtemps.")
            }
            return
        }

        val uninserted = joinTexts(liveUninsertedText, streamUninsertedText)
        val insertedAny = liveInsertedText.isNotBlank() || streamInsertedText.isNotBlank()
        var note: String
        var copied = false
        when {
            uninserted.isBlank() -> note = "Écrit au fil de la parole"
            !insertedAny -> {
                TextInserter.copyToClipboard(this, fullText)
                copied = true
                note = "Aucun champ actif · texte copié"
            }
            else -> {
                TextInserter.copyToClipboard(this, uninserted)
                copied = true
                note = "Début écrit · fin copiée (champ perdu)"
            }
        }
        if (liveTakeoverSegments) note += " · Live interrompu, segments en relais"
        if (liveStyleSimplified && livePrefix.isNotBlank()) {
            note += " · Live (style simplifié)"
        }
        if (streamFailedSegments > 0) {
            note += " · $streamFailedSegments segment(s) non transcrit(s)"
        }

        showStreamResult(
            text = fullText,
            providerLabel = settings.primary.shortLabel,
            model = "",
            latencyMs = System.currentTimeMillis() - stopStartedAt,
            note = note,
            copied = copied,
            usageTokens = 0L,
            usageAudioSeconds = 0.0,
            promptName = choosePrompt().name,
            historyProviderId = settings.primary.id,
        )
    }

    /** Affiche le résultat d'une dictée streaming/Live et l'ajoute à l'historique. */
    private fun showStreamResult(
        text: String,
        providerLabel: String,
        model: String,
        latencyMs: Long,
        note: String,
        copied: Boolean,
        usageTokens: Long,
        usageAudioSeconds: Double,
        promptName: String,
        historyProviderId: String,
    ) {
        _state.update {
            it.copy(
                phase = BubblePhase.RESULT,
                partialText = "",
                resultText = text,
                providerLabel = providerLabel,
                model = model,
                latencyMs = latencyMs,
                insertionNote = note,
                copied = copied,
                accessibilityConnected = DictationAccessibilityService.isConnected,
                usageTokens = usageTokens,
                usageAudioSeconds = usageAudioSeconds,
                promptName = promptName,
            )
        }
        setDictationState(false, "")
        expand()
        haptic(if (copied) 10 else 22)
        updateNotification("JoynixScribe est prêt", note.take(80))
        if (copied) Notifications.result(this, text, copied = true)

        val app = application as JoynixScribeApp
        app.appScope.launch {
            runCatching {
                settingsStore.addHistory(
                    HistoryEntry(
                        text = text,
                        provider = historyProviderId,
                        model = model,
                        latencyMs = latencyMs,
                        appPackage = currentAppPackage.ifBlank {
                            DictationAccessibilityService.lastPackage
                        },
                        injected = !copied,
                    ),
                )
            }
        }

        dismissJob?.cancel()
        dismissJob = scope.launch {
            delay(if (copied) 5_000L else 2_800L)
            dismiss()
        }
    }

    /**
     * Streaming par segments (repli quand Gemini Live n'est pas utilisé) :
     * détection de silence ~800 ms après la parole, segment minimum ~0,8 s,
     * insertion de chaque segment dès sa transcription — pas seulement à la
     * fin. Le suivi inserted/uninserted évite tout doublon à l'arrêt.
     */
    private suspend fun runStreamingLoop() {
        while (currentCoroutineContext().isActive && recording) {
            delay(200)
            if (!recording) break
            val size = recorder.pcmSize()
            if (size <= segmentStartBytes) continue

            // Énergie sur les 300 dernières ms.
            val sliceStart = maxOf(segmentStartBytes, size - 9_600)
            val energy = rmsBytes(recorder.pcmSlice(sliceStart, size))
            val now = recorder.elapsedMs
            if (energy > SPEECH_RMS_THRESHOLD) {
                speechSeenInSegment = true
                lastSpeechMs = now
            } else if (!speechSeenInSegment && size - segmentStartBytes >= MIN_SEGMENT_BYTES) {
                // Parole déjà présente dans le segment mais silence actuel
                // (reprise après chute de Live, début de mot manqué…) : sans
                // ce scan, le pré-roll jetterait l'audio déjà parlé.
                val segmentEnergy = rmsBytes(recorder.pcmSlice(segmentStartBytes, size))
                if (segmentEnergy > SPEECH_RMS_THRESHOLD / 2) {
                    speechSeenInSegment = true
                    lastSpeechMs = now - SILENCE_SPLIT_MS
                }
            }

            val segmentBytes = size - segmentStartBytes
            val segmentMs = segmentBytes / 32L // 32 octets par ms en PCM 16 kHz 16 bits
            val silenceMs = if (speechSeenInSegment) now - lastSpeechMs else 0L

            when {
                // Fin de phrase : silence suffisant après de la parole.
                speechSeenInSegment &&
                    segmentBytes >= MIN_SEGMENT_BYTES &&
                    silenceMs >= SILENCE_SPLIT_MS -> {
                    claimAndFinalizeSegment(size)
                }
                // Phrase très longue sans pause : découpe forcée.
                speechSeenInSegment && segmentMs >= MAX_SEGMENT_MS -> {
                    claimAndFinalizeSegment(size)
                }
                // Long silence sans parole : on avance la fenêtre en gardant
                // 1 s de pré-roll pour ne pas couper le début du mot suivant,
                // au lieu d'envoyer des secondes de silence au fournisseur.
                !speechSeenInSegment && segmentMs >= 3_000L -> {
                    segmentStartBytes = maxOf(segmentStartBytes, size - 32_000)
                }
            }
        }
    }

    /** Réclame la plage [segmentStartBytes, end) puis la transcrit et l'insère. */
    private suspend fun claimAndFinalizeSegment(end: Int) {
        val start = segmentStartBytes
        // Réclamation AVANT transcription : si l'arrêt survient pendant
        // l'appel réseau, ce segment ne sera pas retraité (pas de doublon).
        segmentStartBytes = end
        speechSeenInSegment = false
        lastSpeechMs = recorder.elapsedMs
        finalizeSegment(recorder.pcmSlice(start, end))
    }

    private suspend fun finalizeSegment(bytes: ByteArray) {
        if (bytes.size < MIN_SEGMENT_BYTES) return
        val even = bytes.size - (bytes.size % 2)
        val trimmed = WavEncoder.trimSilence(bytes.copyOf(even))
        if (trimmed.size < 8_000) return
        val wav = WavEncoder.encode(trimmed)
        val result = withContext(Dispatchers.IO) {
            runCatching {
                engine.transcribe(
                    EngineInput(
                        wav = wav,
                        settings = settings,
                        prompts = prompts,
                        dictionary = dictionary,
                        preview = false,
                        streamingSegment = true,
                        appName = currentAppName,
                        appPackage = currentAppPackage,
                    ),
                )
            }.getOrNull()
        }
        if (result is EngineResult.Success) {
            val text = result.data.text.trim()
            if (text.isNotBlank()) {
                committedText = joinTexts(committedText, text)
                // Insertion immédiate du segment, sérialisée avec les autres.
                enqueueInsert {
                    val outcome = TextInserter.insert(
                        context = this@FloatingBubbleService,
                        text = text,
                        mode = settings.insertMode,
                        autoSpace = settings.autoSpace,
                        allowClipboard = false,
                    )
                    if (outcome.inserted) {
                        streamInsertedText = joinTexts(streamInsertedText, text)
                    } else {
                        streamUninsertedText = joinTexts(streamUninsertedText, text)
                    }
                }
                _state.update { it.copy(partialText = committedText) }
                _partialTextState.value = committedText
            }
        } else {
            streamFailedSegments++
            Log.w(TAG, "Segment streaming non transcrit")
        }
    }

    private fun rmsBytes(buffer: ByteArray): Float {
        if (buffer.size < 2) return 0f
        var sum = 0.0
        var count = 0
        var i = 0
        val usable = buffer.size - 1
        while (i < usable) {
            val sample = ((buffer[i + 1].toInt() shl 8) or (buffer[i].toInt() and 0xFF)).toShort().toInt()
            val normalized = sample / 32768f
            sum += normalized * normalized
            count++
            i += 2
        }
        if (count == 0) return 0f
        return kotlin.math.sqrt(sum / count).toFloat().coerceIn(0f, 1f)
    }

    private fun transcribe(wav: ByteArray) {
        transcribeJob?.cancel()
        _state.update { it.copy(phase = BubblePhase.PROCESSING, errorText = "") }
        transcribeJob = scope.launch {
            val input = EngineInput(
                wav = wav,
                settings = settings,
                prompts = prompts,
                dictionary = dictionary,
                appName = currentAppName,
                appPackage = currentAppPackage,
            )
            when (val result = engine.transcribe(input)) {
                is EngineResult.Success -> onTranscribed(result)
                is EngineResult.Failure -> showError(result.message)
            }
        }
    }

    private suspend fun onTranscribed(result: EngineResult.Success) {
        val data = result.data
        // Voie unique : clavier si actif, sinon accessibilité, presse-papiers
        // en dernier recours (voir TextInserter).
        val outcome = TextInserter.insert(
            context = this,
            text = data.text,
            mode = settings.insertMode,
            autoSpace = settings.autoSpace,
            allowClipboard = true,
        )
        val note = outcome.note
        val copied = outcome.copiedToClipboard

        _state.update {
            it.copy(
                phase = BubblePhase.RESULT,
                partialText = "",
                resultText = data.text,
                providerLabel = data.provider.shortLabel,
                model = data.model,
                latencyMs = data.latencyMs,
                insertionNote = note,
                copied = copied,
                accessibilityConnected = DictationAccessibilityService.isConnected,
                usageTokens = data.usage.totalTokens,
                usageAudioSeconds = data.usage.audioSeconds,
                usageNeurons = data.usage.neurons,
                appName = data.appName.ifBlank { currentAppName },
                appPackage = data.appPackage.ifBlank { currentAppPackage },
                promptName = data.promptName,
            )
        }
        expand()
        haptic(if (copied) 10 else 22)
        updateNotification("JoynixScribe est prêt", "Dernière dictée : ${data.latencyMs / 1000.0} s")
        if (copied) Notifications.result(this, data.text, copied = true)

        val app = application as JoynixScribeApp
        app.appScope.launch {
            runCatching {
                settingsStore.addHistory(
                    HistoryEntry(
                        text = data.text,
                        provider = data.provider.id,
                        model = data.model,
                        latencyMs = data.latencyMs,
                        appPackage = data.appPackage.ifBlank {
                            DictationAccessibilityService.lastPackage
                        },
                        injected = !copied,
                    ),
                )
            }
        }

        dismissJob?.cancel()
        dismissJob = scope.launch {
            delay(if (copied) 5_000L else 2_800L)
            dismiss()
        }
    }

    private fun showError(message: String) {
        setDictationState(false, "")
        JoynixKeyboardService.clearComposing()
        _state.update {
            it.copy(phase = BubblePhase.ERROR, errorText = message, partialText = "")
        }
        expand()
        haptic(30)
        updateNotification("JoynixScribe — erreur", message.take(120))
        dismissJob?.cancel()
        dismissJob = scope.launch {
            delay(7_000L)
            if (_state.value.phase == BubblePhase.ERROR) dismiss()
        }
    }

    private fun retry() {
        val wav = lastWav ?: return
        transcribe(wav)
    }

    private fun cancelDictation() {
        recording = false
        pendingStart = false
        timerJob?.cancel()
        previewJob?.cancel()
        streamJob?.cancel()
        streamJob = null
        transcribeJob?.cancel()
        // Fermer Live avant d'annuler la capture pour ne plus émettre d'audio.
        // Les fragments déjà écrits dans le champ restent (impossible à
        // défaire proprement) ; seule la composition provisoire est retirée.
        liveClient?.close()
        liveClient = null
        liveKey = null
        liveActive = false
        liveTakeoverSegments = false
        recorder.pcmCallback = null
        recorder.cancel()
        JoynixKeyboardService.clearComposing()
        setDictationState(false, "")
        _state.update { it.copy(phase = BubblePhase.IDLE, partialText = "") }
        updateNotification()
    }

    private fun dismiss() {
        if (_state.value.phase == BubblePhase.RECORDING) {
            cancelDictation()
            return
        }
        dismissJob?.cancel()
        setDictationState(false, "")
        _state.update {
            it.copy(
                phase = BubblePhase.IDLE,
                partialText = "",
                resultText = "",
                errorText = "",
                insertionNote = "",
                copied = false,
                latencyMs = 0,
                elapsedMs = 0,
                usageTokens = 0,
                usageAudioSeconds = 0.0,
                usageNeurons = 0.0,
                appName = "",
                appPackage = "",
                promptName = "",
            )
        }
        collapse()
    }

    private fun openMenu() {
        dismissJob?.cancel()
        _state.update {
            it.copy(phase = BubblePhase.MENU, accessibilityConnected = DictationAccessibilityService.isConnected)
        }
        expand()
    }

    private fun copyResult() {
        val text = _state.value.resultText
        if (text.isBlank()) return
        copyToClipboard(text)
        _state.update { it.copy(copied = true, insertionNote = "Texte copié") }
        Notifications.result(this, text, copied = true)
        haptic(10)
    }

    private fun copyToClipboard(text: String) = runCatching {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("JoynixScribe", text))
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        runCatching { startActivity(intent) }
    }

    // ---------------------------------------------------------------- window

    private fun expand() {
        if (params == null) return
        val bounds = screenBounds()
        val width = dp(PANEL_WIDTH_DP)
        val current = params ?: return
        if (current.width != width) {
            current.width = width
            current.height = WindowManager.LayoutParams.WRAP_CONTENT
        }
        val anchorX = if (savedX >= 0) savedX else current.x
        val anchorY = if (savedY >= 0) savedY else current.y
        val centerX = anchorX + collapsedSize() / 2
        current.x = (centerX - width / 2).coerceIn(dp(8), (bounds.width() - width - dp(8)).coerceAtLeast(dp(8)))
        current.y = anchorY.coerceIn(dp(12), (bounds.height() - dp(390)).coerceAtLeast(dp(12)))
        updateLayout()
    }

    private fun collapse() {
        if (params == null) return
        val bounds = screenBounds()
        val current = params ?: return
        current.width = collapsedSize()
        current.height = collapsedSize()
        current.x = savedX.coerceIn(0, (bounds.width() - collapsedSize()).coerceAtLeast(0))
        current.y = savedY.coerceIn(0, (bounds.height() - collapsedSize()).coerceAtLeast(0))
        if (savedX < 0 || savedY < 0) {
            current.x = bounds.width() - collapsedSize() - dp(12)
            current.y = (bounds.height() * 0.34f).roundToInt()
        }
        updateLayout()
    }

    private fun resize(width: Int, height: Int) {
        val current = params ?: return
        if (current.width == width && current.height == height) return
        current.width = width
        current.height = height
        updateLayout()
    }

    private fun drag(dx: Float, dy: Float) {
        if (_state.value.phase != BubblePhase.IDLE) return
        val current = params ?: return
        val bounds = screenBounds()
        val size = collapsedSize()
        current.x = (current.x + dx).roundToInt().coerceIn(0, (bounds.width() - size).coerceAtLeast(0))
        current.y = (current.y + dy).roundToInt().coerceIn(0, (bounds.height() - size - dp(8)).coerceAtLeast(0))
        savedX = current.x
        savedY = current.y
        updateLayout()
    }

    private fun snapToEdge() {
        val current = params ?: return
        val bounds = screenBounds()
        val targetX = if (current.x + collapsedSize() / 2 < bounds.width() / 2) dp(12) else bounds.width() - collapsedSize() - dp(12)
        savedX = targetX.coerceAtLeast(0)
        savedY = current.y
        val startX = current.x
        val animator = android.animation.ValueAnimator.ofInt(startX, savedX).apply {
            duration = 160L
            addUpdateListener { animation ->
                current.x = animation.animatedValue as Int
                updateLayout()
            }
        }
        animator.start()
        getSharedPreferences("flowscribe_bubble", MODE_PRIVATE)
            .edit()
            .putInt("x", savedX)
            .putInt("y", savedY)
            .apply()
    }

    private fun updateLayout() {
        val view = overlay?.view ?: return
        val current = params ?: return
        runCatching { windowManager.updateViewLayout(view, current) }
    }

    private fun collapsedSize(): Int = dp(settings.bubbleSizeDp + 8)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun screenBounds(): Rect = runCatching {
        windowManager.currentWindowMetrics.bounds
    }.getOrElse {
        Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    }

    // ---------------------------------------------------------------- misc

    private fun updateNotification(
        title: String = getString(com.botillon.flowscribe.R.string.notification_service_title),
        text: String = getString(com.botillon.flowscribe.R.string.notification_service_text),
    ) {
        runCatching {
            NotificationManagerCompat.from(this).notify(
                Notifications.SERVICE_ID,
                Notifications.bubble(this, title, text, recording),
            )
        }
    }

    private fun haptic(durationMs: Long) {
        if (!settings.haptics) return
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = getSystemService(VibratorManager::class.java)
                manager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun setDictationState(recordingNow: Boolean, partial: String) {
        _recordingState.value = recordingNow
        _partialTextState.value = partial
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            // Historique : ferme la bulle (notification, écran d'accueil).
            ACTION_STOP -> stopSelf()
            // Dictée pilotée par le clavier JoynixScribe.
            ACTION_START_DICTATION -> {
                if (!recording) startRecording()
            }
            ACTION_STOP_DICTATION -> {
                if (recording) scope.launch { stopRecording() }
            }
            ACTION_TOGGLE_DICTATION -> {
                if (recording) scope.launch { stopRecording() } else startRecording()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        setRunning(false)
        setDictationState(false, "")
        liveClient?.close()
        liveClient = null
        recorder.pcmCallback = null
        JoynixKeyboardService.clearComposing()
        observeJob?.cancel()
        timerJob?.cancel()
        previewJob?.cancel()
        transcribeJob?.cancel()
        dismissJob?.cancel()
        recorder.cancel()
        overlay?.let { view ->
            runCatching { windowManager.removeView(view.view) }
            view.destroy()
        }
        overlay = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FlowScribeBubble"
        private const val PANEL_WIDTH_DP = 304

        /** Ferme la bulle (action historique, ne pas renommer). */
        const val ACTION_STOP = "com.botillon.flowscribe.STOP_BUBBLE"

        /** Démarre une dictée (clavier JoynixScribe). */
        const val ACTION_START_DICTATION = "com.botillon.flowscribe.START_DICTATION"

        /** Arrête la dictée en cours et insère le texte. */
        const val ACTION_STOP_DICTATION = "com.botillon.flowscribe.STOP_DICTATION"

        /** Démarre ou arrête la dictée selon l'état courant. */
        const val ACTION_TOGGLE_DICTATION = "com.botillon.flowscribe.TOGGLE_DICTATION"

        /** Segment streaming minimum : ~0,8 s de PCM 16 kHz 16 bits. */
        private const val MIN_SEGMENT_BYTES = 25_600

        /** Silence après parole qui déclenche la découpe d'un segment. */
        private const val SILENCE_SPLIT_MS = 800L

        /** Découpe forcée d'une phrase sans pause. */
        private const val MAX_SEGMENT_MS = 15_000L

        /** Seuil RMS de détection de parole sur les 300 dernières ms. */
        private const val SPEECH_RMS_THRESHOLD = 0.015f

        // État de dictée exposé au panneau du clavier JoynixScribe.
        private val _recordingState = MutableStateFlow(false)
        val recordingState: StateFlow<Boolean> = _recordingState.asStateFlow()

        private val _partialTextState = MutableStateFlow("")
        val partialTextState: StateFlow<String> = _partialTextState.asStateFlow()

        private val _running = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running.asStateFlow()

        @Volatile
        var isRunning: Boolean = false
            private set

        fun setRunning(value: Boolean) {
            isRunning = value
            _running.value = value
        }
    }
}
