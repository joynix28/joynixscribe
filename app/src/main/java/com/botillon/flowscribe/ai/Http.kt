package com.botillon.flowscribe.ai

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object Http {
    // Pool partagé et connexions gardées chaudes 10 minutes : entre deux
    // dictées rapprochées, on évite de refaire DNS + TCP + TLS à chaque fois,
    // ce qui est souvent la plus grosse part de la latence perçue.
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 10, TimeUnit.MINUTES))
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .build()

    fun clientWithTimeout(ms: Long): OkHttpClient = client.newBuilder()
        .callTimeout(ms.coerceIn(800L, 120_000L), TimeUnit.MILLISECONDS)
        .build()

    private val lastWarmUpMs = AtomicLong(0L)

    /**
     * Préchauffe les connexions vers les fournisseurs dès le début de la
     * dictée, pendant que l'utilisateur parle : au moment d'envoyer l'audio,
     * la connexion TLS est déjà dans le pool. Requêtes HEAD sans clé, sans
     * corps, résultat ignoré ; au plus une fois par minute.
     */
    fun warmUpProviders() {
        val now = System.currentTimeMillis()
        val last = lastWarmUpMs.get()
        if (now - last < 60_000L || !lastWarmUpMs.compareAndSet(last, now)) return
        for (host in PROVIDER_HOSTS) {
            val request = Request.Builder().url("https://$host/").head().build()
            client.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit
                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })
        }
    }

    private val PROVIDER_HOSTS = listOf(
        "generativelanguage.googleapis.com", // Gemini + Gemini Live
        "api.groq.com",                      // Groq Whisper
        "api.cloudflare.com",                // Cloudflare Workers AI
    )
}

internal suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            cont.resume(response)
        }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}
