package prd.minecraft.suit.discord

import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.Closeable
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class DiscordHttpResponse(
    val statusCode: Int,
    val body: String,
    val retryAfterSeconds: Long? = null
) {
    val isSuccess: Boolean get() = statusCode in 200..299
    val isRateLimited: Boolean get() = statusCode == 429
    val isServerError: Boolean get() = statusCode >= 500
}

/**
 * Zero-JDA Discord REST v10 transport built purely on Java 25 `java.net.http.HttpClient` (`REQ-DSC-001`).
 */
class DiscordRestClient(
    private val botToken: String,
    private val baseUrl: String = "https://discord.com/api/v10",
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(10))
        .build()
) : Closeable {
    suspend fun execute(
        method: String,
        endpointPath: String,
        payloadJson: String? = null
    ): DiscordHttpResponse {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanPath = if (endpointPath.startsWith("/")) endpointPath else "/$endpointPath"
        val builder = HttpRequest.newBuilder()
            .uri(URI.create("$cleanBase$cleanPath"))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bot $botToken")
            .header("User-Agent", "SuitMod-Discord/1.0 (Java25)")

        val normalizedMethod = method.uppercase()
        val bodyPublisher = if (normalizedMethod in setOf("POST", "PUT", "PATCH") && payloadJson != null) {
            builder.header("Content-Type", "application/json")
            HttpRequest.BodyPublishers.ofString(payloadJson)
        } else {
            HttpRequest.BodyPublishers.noBody()
        }
        builder.method(normalizedMethod, bodyPublisher)
        val request = builder.build()

        val resp = suspendCancellableCoroutine { cont ->
            val future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            cont.invokeOnCancellation { future.cancel(true) }
            future.whenComplete { response, throwable ->
                if (throwable != null) {
                    val cause = (throwable as? CompletionException)?.cause ?: throwable
                    if (cont.isActive) {
                        cont.resumeWithException(cause)
                    }
                } else if (cont.isActive) {
                    cont.resume(response)
                }
            }
        }
        val retryAfter = resp.headers().firstValue("Retry-After").orElse(null)
            ?.trim()?.toDoubleOrNull()?.let { kotlin.math.ceil(it).toLong().coerceAtLeast(1L) }

        return DiscordHttpResponse(
            statusCode = resp.statusCode(),
            body = resp.body().orEmpty(),
            retryAfterSeconds = retryAfter
        )
    }

    fun shutdownNow() {
        runCatching { httpClient.shutdownNow() }
    }

    override fun close() {
        try {
            httpClient.shutdownNow()
        } finally {
            httpClient.close()
        }
    }
}
