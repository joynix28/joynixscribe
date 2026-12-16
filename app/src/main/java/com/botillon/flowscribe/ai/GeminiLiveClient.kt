package com.botillon.flowscribe.ai

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * Client Gemini Live Transcribe (WebSocket) — modèle `gemini-transcribe-live-1`.
 *
 * Protocole (doc AI Studio « Live Transcribe », vérifiée le 2026-12-14) :
 * - connexion `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage
 *   .v1beta.GenerativeService.BidiGenerateContent`, clé en en-tête `x-goog-api-key`
 *   (jamais dans l'URL, jamais journalisée) ;
 * - premier message `setup` (modèle, TEXT, inputAudioTranscription) ;
 * - audio PCM16 mono 16 kHz en base64, chunks ~100 ms ;
 * - fin par `{"realtimeInput":{"audioStreamEnd":true}}` ;
 * - réponses `serverContent.interimInputTranscription.text` (partiel) et
 *   `serverContent.inputTranscription.text` (final ; en mode SMART, transcript
 *   cumulatif de la session), `turnComplete` / `generationComplete`,
 *   `setupComplete`, `goAway`, `usageMetadata` éventuel.
 * Session ~10 min maximum côté serveur.
 *
 * Les callbacks sont invoqués depuis les threads OkHttp : l'appelant doit
 * rebasculer sur son dispatcher (le service bulle le fait sur Main).
 */
class GeminiLiveClient(
    private val apiKey: String,
    /** Codes BCP-47, ex. ["fr-FR"] ; vide = détection automatique. */
    private val languageCodes: List<String>,
    private val customVocabulary: List<String>,
    /** "SMART" (ponctuation/nettoyage, cumulatif) ou "VERBATIM" (deltas). */
    private val mode: String = MODE_SMART,
    private val scope: CoroutineScope,
    private val onInterim: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    /** message lisible + code HTTP si connu (401/403/429 pour le cooldown). */
    private val onError: (String, Int?) -> Unit,
    private val onUsageTokens: (Long) -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var setupComplete = false

    @Volatile
    private var finishRequested = false

    @Volatile
    private var closed = false

    @Volatile
    private var errorReported = false

    /** Audio capturé avant setupComplete : envoyé dès que la session est prête. */
    private val pendingAudio = ArrayDeque<ByteArray>()
    private var pendingAudioBytes = 0

    private var setupTimeoutJob: Job? = null

    /** Complété quand la session est terminée après [finish] (ou en erreur). */
    private val done = CompletableDeferred<Unit>()

    fun start() {
        if (webSocket != null || closed) return
        val request = Request.Builder()
            .url(WS_URL)
            .header("x-goog-api-key", apiKey)
            .build()
        webSocket = wsClient.newWebSocket(request, listener)

        // Sans setupComplete rapide, la session est inutilisable : on signale
        // l'erreur pour que l'appelant retombe sur le moteur fichier/segments
        // sans perdre la dictée (l'enregistrement complet continue en parallèle).
        setupTimeoutJob = scope.launch {
            delay(SETUP_TIMEOUT_MS)
            if (!setupComplete && !closed) {
                reportError("Gemini Live ne répond pas", null)
                closeInternal()
            }
        }
    }

    /** Envoie un chunk PCM (~100 ms). Thread-safe, jamais bloquant. */
    fun sendAudio(pcm: ByteArray) {
        if (closed || pcm.isEmpty()) return
        if (!setupComplete) {
            synchronized(pendingAudio) {
                if (pendingAudioBytes + pcm.size > MAX_PENDING_AUDIO_BYTES) {
                    // Session trop lente à s'établir : on jette le plus ancien
                    // plutôt que de gonfler la mémoire. Le repli fichier garde
                    // l'intégralité de l'audio de toute façon.
                    while (pendingAudio.isNotEmpty() &&
                        pendingAudioBytes + pcm.size > MAX_PENDING_AUDIO_BYTES
                    ) {
                        pendingAudioBytes -= pendingAudio.removeFirst().size
                    }
                }
                pendingAudio.addLast(pcm)
                pendingAudioBytes += pcm.size
            }
            return
        }
        sendAudioNow(pcm)
    }

    /**
     * Signale la fin de l'audio et attend le transcript final / turnComplete.
     * @return true si la session s'est terminée proprement avant le timeout.
     */
    suspend fun finishAndAwait(timeoutMs: Long): Boolean {
        finishRequested = true
        if (setupComplete) {
            sendJson(buildJsonObject {
                put("realtimeInput", buildJsonObject { put("audioStreamEnd", true) })
            })
        }
        // Si setup n'est pas encore terminé, audioStreamEnd partira juste
        // après le flush de l'audio en attente (voir onSetupComplete).
        val completed = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            done.await()
            true
        } ?: false
        closeInternal()
        return completed
    }

    /** Fermeture immédiate (annulation, erreur, fin de dictée). */
    fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        if (closed) return
        closed = true
        setupTimeoutJob?.cancel()
        setupTimeoutJob = null
        synchronized(pendingAudio) {
            pendingAudio.clear()
            pendingAudioBytes = 0
        }
        runCatching { webSocket?.close(1000, null) }
        webSocket = null
        if (!done.isCompleted) done.complete(Unit)
    }

    private fun reportError(message: String, httpCode: Int?) {
        if (errorReported || closed) return
        errorReported = true
        Log.w(TAG, "Gemini Live en erreur (code=${httpCode ?: "?"})")
        runCatching { onError(message, httpCode) }
    }

    private fun sendAudioNow(pcm: ByteArray) {
        val payload = buildJsonObject {
            put("realtimeInput", buildJsonObject {
                put("audio", buildJsonObject {
                    put("data", Base64.encodeToString(pcm, Base64.NO_WRAP))
                    put("mimeType", "audio/pcm;rate=16000")
                })
            })
        }
        sendJson(payload)
    }

    private fun sendJson(payload: kotlinx.serialization.json.JsonObject) {
        val socket = webSocket ?: return
        val sent = runCatching { socket.send(payload.toString()) }.getOrDefault(false)
        if (!sent && !closed) {
            reportError("Connexion Gemini Live interrompue", null)
        }
    }

    private fun onSetupComplete() {
        setupComplete = true
        setupTimeoutJob?.cancel()
        setupTimeoutJob = null
        val queued: List<ByteArray>
        synchronized(pendingAudio) {
            queued = pendingAudio.toList()
            pendingAudio.clear()
            pendingAudioBytes = 0
        }
        queued.forEach { sendAudioNow(it) }
        if (finishRequested) {
            sendJson(buildJsonObject {
                put("realtimeInput", buildJsonObject { put("audioStreamEnd", true) })
            })
        }
        Log.i(TAG, "Gemini Live prêt (${queued.size} chunks en attente envoyés)")
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val setup = buildJsonObject {
                put("setup", buildJsonObject {
                    put("model", "models/$MODEL")
                    put("generationConfig", buildJsonObject {
                        put("responseModalities", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("TEXT")) })
                    })
                    put("inputAudioTranscription", buildJsonObject {
                        put("languageCodes", buildJsonArray {
                            languageCodes.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                        })
                        if (customVocabulary.isNotEmpty()) {
                            put("customVocabulary", buildJsonArray {
                                customVocabulary.forEach {
                                    add(kotlinx.serialization.json.JsonPrimitive(it))
                                }
                            })
                        }
                        put("mode", mode)
                    })
                })
            }
            webSocket.send(setup.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleMessage(text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            val message = when (code) {
                401, 403 -> "Clé Gemini refusée pour Live"
                429 -> "Quota Gemini Live atteint"
                else -> "Connexion Gemini Live impossible"
            }
            // Ne jamais journaliser l'URL ni l'en-tête : la clé y transite.
            reportError(message, code)
            closeInternal()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!finishRequested && !setupComplete) {
                reportError("Session Gemini Live fermée avant démarrage", null)
            }
            closeInternal()
        }
    }

    private fun handleMessage(text: String) {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: return

        if (root.containsKey("setupComplete")) {
            onSetupComplete()
            return
        }

        root["error"]?.let { error ->
            val obj = runCatching { error.jsonObject }.getOrNull()
            val code = obj?.get("code")?.jsonPrimitive?.longOrNull?.toInt()
            val message = obj?.get("message")?.jsonPrimitive?.contentOrNull
                ?: "Erreur Gemini Live"
            reportError(message.take(160), code)
            closeInternal()
            return
        }

        root["usageMetadata"]?.let { usage ->
            val total = runCatching {
                usage.jsonObject["totalTokenCount"]?.jsonPrimitive?.longOrNull
            }.getOrNull()
            if (total != null && total > 0) runCatching { onUsageTokens(total) }
        }

        if (root.containsKey("goAway")) {
            // Le serveur va fermer la session (~10 min) : si l'utilisateur
            // parle encore, l'appelant retombera sur l'audio complet.
            Log.i(TAG, "Gemini Live : goAway reçu")
            if (!finishRequested) {
                reportError("Session Gemini Live expirée", null)
            }
        }

        val serverContent = root["serverContent"]?.let {
            runCatching { it.jsonObject }.getOrNull()
        } ?: return

        serverContent["interimInputTranscription"]?.let { interim ->
            val value = runCatching {
                interim.jsonObject["text"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            if (!value.isNullOrBlank()) runCatching { onInterim(value) }
        }

        serverContent["inputTranscription"]?.let { final ->
            val value = runCatching {
                final.jsonObject["text"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            if (!value.isNullOrBlank()) {
                runCatching { onFinal(value) }
                if (finishRequested && !done.isCompleted) {
                    // Final reçu après audioStreamEnd : courte grâce pour un
                    // éventuel dernier fragment, sans attendre tout le timeout
                    // si turnComplete ne vient pas.
                    scope.launch {
                        delay(450)
                        if (!done.isCompleted) done.complete(Unit)
                    }
                }
            }
        }

        val turnDone = serverContent["turnComplete"]?.jsonPrimitive?.contentOrNull == "true" ||
            serverContent["generationComplete"]?.jsonPrimitive?.contentOrNull == "true"
        if (turnDone && finishRequested && !done.isCompleted) {
            done.complete(Unit)
        }
    }

    companion object {
        const val MODEL = "gemini-transcribe-live-1"
        const val MODE_SMART = "SMART"
        const val MODE_VERBATIM = "VERBATIM"

        private const val TAG = "FlowScribeLive"
        private const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/" +
                "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val SETUP_TIMEOUT_MS = 6_000L

        /** ~30 s d'audio en attente maximum avant setupComplete. */
        private const val MAX_PENDING_AUDIO_BYTES = 960_000

        // Client dédié : le client HTTP partagé a un callTimeout de 30 s qui
        // tuerait la WebSocket en pleine dictée.
        // newBuilder() partage le pool de connexions du client HTTP :
        // la WebSocket réutilise la connexion TLS préchauffée vers Google.
        private val wsClient: OkHttpClient = Http.client.newBuilder()
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
