package com.botillon.flowscribe.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import com.botillon.flowscribe.data.MicMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class Recording(
    val wav: ByteArray,
    val durationMs: Long,
    val pcmBytes: Int,
)

/**
 * Capture PCM 16 bits mono 16 kHz directement en mémoire : pas de fichier temporaire,
 * snapshot possible pendant l'enregistrement pour l'aperçu live, WAV construit à la fin.
 *
 * Le mode micro ([MicMode]) choisit la source de capture : sur certains
 * téléphones, le chemin « voix » (VOICE_RECOGNITION / VOICE_COMMUNICATION)
 * applique un antibruit système qui dégrade la dictée, alors que la source
 * MIC de l'enregistreur ou la source brute UNPROCESSED sont propres.
 */
class AudioRecorder(context: Context) {

    private val appContext: Context = context.applicationContext

    // Capture stockée en morceaux : pcmSlice() ne recopie plus tout
    // l'enregistrement à chaque cycle du streaming (avant : O(n) par appel).
    private val pcmChunks = ArrayList<ByteArray>()
    private var pcmTotalBytes = 0
    // Anneau des N dernières secondes : évite de copier l'intégralité de la
    // capture pour un aperçu live, ce qui coûtait O(n) à chaque cycle.
    private val tailCapacity = 22 * 16_000 * 2
    private val tail = ByteArray(tailCapacity)
    private var tailHead = 0
    private var tailSize = 0
    private val lock = Any()

    private var record: AudioRecord? = null

    // Effets de prétraitement désactivés en modes RECORDER / RAW : références
    // gardées pendant toute la capture, libérées dans stop() / cancel().
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var gainControl: AutomaticGainControl? = null

    private var readJob: Job? = null
    private var scope: CoroutineScope? = null
    @Volatile private var capturing = false
    private var startedAt = 0L

    /**
     * Callback PCM temps réel (streaming Gemini Live) : reçoit des copies de
     * ~100 ms de PCM 16 bits mono 16 kHz au fil de la capture. L'enregistrement
     * complet continue en parallèle (repli fichier / historique). À poser
     * avant [start] ; remettre à null après l'arrêt.
     */
    @Volatile
    var pcmCallback: ((ByteArray) -> Unit)? = null

    // Accumulateur de chunks ~100 ms, touché uniquement par le thread de lecture.
    private val pendingPcm = ByteArrayOutputStream(PCM_CHUNK_BYTES * 2)

    // Génération de capture : empêche le flush d'une capture annulée d'envoyer
    // son audio à la session suivante en cas de redémarrage rapide.
    @Volatile
    private var captureGeneration = 0

    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    val isRecording: Boolean get() = capturing

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope, micMode: MicMode = MicMode.RAW): Boolean {
        if (capturing) return true
        val sampleRate = WavEncoder.SAMPLE_RATE
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return false
        val bufferBytes = max(minBuffer, sampleRate / 5 * 2)

        val candidates = sourceCandidates(micMode)
        Log.i(
            TAG,
            "Démarrage capture mode=$micMode sources=${candidates.joinToString { sourceName(it) }}",
        )
        var created: AudioRecord? = null
        var chosenSource = -1
        for (source in candidates) {
            val candidate = try {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferBytes * 2)
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord($source) impossible: ${e.message}")
                null
            }
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                created = candidate
                chosenSource = source
                break
            }
            candidate?.release()
        }
        val recorder = created ?: return false

        synchronized(lock) { pcmChunks.clear(); pcmTotalBytes = 0 }
        synchronized(lock) { tailSize = 0; tailHead = 0 }
        pendingPcm.reset()
        record = recorder
        this.scope = scope
        startedAt = System.currentTimeMillis()
        capturing = true

        Log.i(TAG, "Source choisie mode=$micMode source=${sourceName(chosenSource)}")
        // Avant startRecording : même le début de phrase doit être sans traitement.
        if (micMode != MicMode.STANDARD) {
            disablePreprocessingEffects(recorder.audioSessionId)
        }

        val started = runCatching { recorder.startRecording() }.isSuccess
        if (!started) {
            capturing = false
            releasePreprocessingEffects()
            runCatching { recorder.release() }
            record = null
            return false
        }

        val generation = ++captureGeneration
        readJob = scope.launch(Dispatchers.IO) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(bufferBytes)
            var lastLevelAt = 0L
            var smoothed = 0f
            try {
                while (isActive && capturing) {
                    val read = runCatching { recorder.read(buffer, 0, buffer.size) }.getOrDefault(0)
                    if (read <= 0) {
                        if (read < 0) break
                        // Évite un busy-wait CPU si AudioRecord renvoie 0 de façon répétée.
                        if (read == 0) delay(5)
                        continue
                    }
                    synchronized(lock) {
                        pcmChunks.add(buffer.copyOf(read))
                        pcmTotalBytes += read
                    }
                    appendToTail(buffer, read)
                    emitPcmChunks(buffer, read)

                    val now = System.currentTimeMillis()
                    if (now - lastLevelAt >= 55L) {
                        lastLevelAt = now
                        val instant = rms(buffer, read)
                        smoothed = if (instant > smoothed) {
                            smoothed * 0.35f + instant * 0.65f
                        } else {
                            smoothed * 0.72f + instant * 0.28f
                        }
                        _level.value = smoothed.coerceIn(0f, 1f)
                    }
                }
            } finally {
                // Dernier fragment (< 100 ms) : indispensable pour que la fin
                // de phrase parte aussi en streaming avant audioStreamEnd.
                if (generation == captureGeneration) flushPendingPcm()
                _level.value = 0f
            }
        }
        return true
    }

    /**
     * WAV prêt à envoyer (silence coupé) pour l'aperçu live.
     * On ne renvoie que la fin de la captation : l'aperçu reste utile et coûte
     * beaucoup moins cher qu'un envoi de tout l'enregistrement à chaque cycle.
     */
    fun snapshotWav(windowSeconds: Int = 9): ByteArray? {
        if (!capturing) return null
        val copy: ByteArray
        synchronized(lock) {
            if (tailSize == 0) return null
            val wanted = (windowSeconds.coerceIn(4, 20) * 16_000 * 2).coerceAtMost(tailSize)
            copy = ByteArray(wanted)
            // tailHead pointe sur la prochaine écriture.
            val start = (tailHead - wanted + tailCapacity) % tailCapacity
            if (start + wanted <= tailCapacity) {
                System.arraycopy(tail, start, copy, 0, wanted)
            } else {
                val first = tailCapacity - start
                System.arraycopy(tail, start, copy, 0, first)
                System.arraycopy(tail, 0, copy, first, wanted - first)
            }
        }
        if (copy.size < WavEncoder.SAMPLE_RATE / 2) return null
        val evenSize = copy.size - (copy.size % 2)
        val trimmed = WavEncoder.trimSilence(copy.copyOf(evenSize))
        return WavEncoder.encode(trimmed)
    }

    suspend fun stop(): Recording? {
        val recorder = record ?: return null
        capturing = false
        runCatching { recorder.stop() }
        readJob?.cancelAndJoin()
        readJob = null
        releasePreprocessingEffects()
        runCatching { recorder.release() }
        record = null
        _level.value = 0f

        val copy = synchronized(lock) { concatPcmLocked() }
        synchronized(lock) { pcmChunks.clear(); pcmTotalBytes = 0; tailSize = 0; tailHead = 0 }
        val evenSize = copy.size - (copy.size % 2)
        if (evenSize < WavEncoder.SAMPLE_RATE / 4) return null
        val pcmAudio = copy.copyOf(evenSize)
        val duration = (pcmAudio.size.toLong() * 1000L) / (WavEncoder.SAMPLE_RATE * 2)
        val trimmed = WavEncoder.trimSilence(pcmAudio)
        return Recording(
            wav = WavEncoder.encode(trimmed),
            durationMs = max(duration, (System.currentTimeMillis() - startedAt)),
            pcmBytes = trimmed.size,
        )
    }

    fun cancel() {
        captureGeneration++
        capturing = false
        val recorder = record
        record = null
        scope = null
        runCatching { recorder?.stop() }
        readJob?.cancel()
        readJob = null
        releasePreprocessingEffects()
        runCatching { recorder?.release() }
        synchronized(lock) { pcmChunks.clear(); pcmTotalBytes = 0; tailSize = 0; tailHead = 0 }
        _level.value = 0f
    }

    val elapsedMs: Long
        get() = if (startedAt == 0L) 0L else System.currentTimeMillis() - startedAt

    fun pcmSize(): Int = synchronized(lock) { pcmTotalBytes }

    /** Copie de la plage [startByte, endByte) sans recopier toute la capture. */
    fun pcmSlice(startByte: Int, endByte: Int): ByteArray = synchronized(lock) {
        val start = startByte.coerceIn(0, pcmTotalBytes)
        val end = endByte.coerceIn(start, pcmTotalBytes)
        if (end <= start) return@synchronized ByteArray(0)
        val out = ByteArray(end - start)
        var chunkStart = 0
        var written = 0
        for (chunk in pcmChunks) {
            val chunkEnd = chunkStart + chunk.size
            if (chunkEnd > start && chunkStart < end) {
                val from = maxOf(start, chunkStart) - chunkStart
                val to = minOf(end, chunkEnd) - chunkStart
                System.arraycopy(chunk, from, out, written, to - from)
                written += to - from
                if (written >= out.size) break
            }
            chunkStart = chunkEnd
        }
        out
    }

    /**
     * Sources essayées dans l'ordre selon le mode. UNPROCESSED n'est tentée
     * que si le téléphone déclare la supporter : sinon Android la fait
     * retomber silencieusement sur DEFAULT, avec traitement inconnu.
     */
    private fun sourceCandidates(micMode: MicMode): IntArray = when (micMode) {
        MicMode.STANDARD -> intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        MicMode.RECORDER -> intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
        )
        MicMode.RAW -> if (isUnprocessedSupported()) {
            intArrayOf(
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
            )
        } else {
            Log.i(TAG, "UNPROCESSED non supportée sur cet appareil, repli MIC")
            intArrayOf(
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
            )
        }
    }

    private fun isUnprocessedSupported(): Boolean {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        val supported = audioManager
            .getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        Log.i(TAG, "Support UNPROCESSED déclaré par l'appareil : $supported")
        return supported
    }

    /**
     * Coupe antibruit, annulation d'écho et gain automatique sur la session
     * de capture. Certains téléphones insèrent ces effets par défaut selon
     * la source : on logue l'état initial, puis on désactive si besoin.
     */
    private fun disablePreprocessingEffects(audioSessionId: Int) {
        noiseSuppressor = disableEffect(
            name = "NoiseSuppressor",
            available = NoiseSuppressor.isAvailable(),
        ) { NoiseSuppressor.create(audioSessionId) }
        echoCanceler = disableEffect(
            name = "AcousticEchoCanceler",
            available = AcousticEchoCanceler.isAvailable(),
        ) { AcousticEchoCanceler.create(audioSessionId) }
        gainControl = disableEffect(
            name = "AutomaticGainControl",
            available = AutomaticGainControl.isAvailable(),
        ) { AutomaticGainControl.create(audioSessionId) }
    }

    private fun <T : AudioEffect> disableEffect(
        name: String,
        available: Boolean,
        create: () -> T?,
    ): T? {
        if (!available) {
            Log.i(TAG, "Effet $name non disponible sur cet appareil")
            return null
        }
        val effect = runCatching { create() }
            .onFailure { Log.w(TAG, "Effet $name impossible à créer: ${it.message}") }
            .getOrNull() ?: return null
        val wasEnabled = runCatching { effect.enabled }.getOrDefault(false)
        if (wasEnabled) {
            val result = runCatching { effect.setEnabled(false) }
                .onFailure { Log.w(TAG, "Effet $name impossible à désactiver: ${it.message}") }
                .getOrDefault(AudioEffect.ERROR)
            Log.i(
                TAG,
                "Effet $name activé par défaut, désactivation demandée " +
                    "(résultat=$result, activé maintenant=${runCatching { effect.enabled }.getOrNull()})",
            )
        } else {
            Log.i(TAG, "Effet $name déjà désactivé par défaut")
        }
        return effect
    }

    private fun releasePreprocessingEffects() {
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { gainControl?.release() }
        gainControl = null
    }

    private fun sourceName(source: Int): String = when (source) {
        MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        else -> "source_$source"
    }

    private fun concatPcmLocked(): ByteArray {
        val out = ByteArray(pcmTotalBytes)
        var offset = 0
        for (chunk in pcmChunks) {
            System.arraycopy(chunk, 0, out, offset, chunk.size)
            offset += chunk.size
        }
        return out
    }

    /** Découpe le flux lu en chunks de ~100 ms pour le callback temps réel. */
    private fun emitPcmChunks(buffer: ByteArray, read: Int) {
        val callback = pcmCallback ?: return
        pendingPcm.write(buffer, 0, read)
        while (pendingPcm.size() >= PCM_CHUNK_BYTES) {
            val all = pendingPcm.toByteArray()
            val chunk = all.copyOf(PCM_CHUNK_BYTES)
            pendingPcm.reset()
            if (all.size > PCM_CHUNK_BYTES) {
                pendingPcm.write(all, PCM_CHUNK_BYTES, all.size - PCM_CHUNK_BYTES)
            }
            runCatching { callback(chunk) }
        }
    }

    private fun flushPendingPcm() {
        val callback = pcmCallback
        if (callback != null && pendingPcm.size() > 0) {
            val rest = pendingPcm.toByteArray()
            // PCM 16 bits : ne jamais envoyer un nombre impair d'octets.
            val even = rest.size - (rest.size % 2)
            if (even > 0) runCatching { callback(rest.copyOf(even)) }
        }
        pendingPcm.reset()
    }

    private fun appendToTail(buffer: ByteArray, read: Int) {
        synchronized(lock) {
            var i = 0
            while (i < read) {
                tail[tailHead] = buffer[i]
                tailHead = (tailHead + 1) % tailCapacity
                if (tailSize < tailCapacity) tailSize++
                i++
            }
        }
    }
    private fun rms(buffer: ByteArray, length: Int): Float {
        var sum = 0.0
        var count = 0
        var i = 0
        val usable = min(length, buffer.size) - 1
        while (i < usable) {
            val sample = ((buffer[i + 1].toInt() shl 8) or (buffer[i].toInt() and 0xFF)).toShort().toInt()
            val normalized = sample / 32768f
            sum += normalized * normalized
            count++
            i += 2
        }
        if (count == 0) return 0f
        val value = sqrt(sum / count).toFloat()
        // Compression douce : la parole normale reste lisible sans saturer.
        return (value * 4.2f).coerceIn(0f, 1f)
    }

    private companion object {
        const val TAG = "FlowScribeAudio"

        /** 100 ms de PCM 16 kHz mono 16 bits. */
        const val PCM_CHUNK_BYTES = 3_200
    }
}
