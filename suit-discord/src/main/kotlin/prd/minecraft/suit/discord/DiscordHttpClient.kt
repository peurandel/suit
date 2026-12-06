package prd.minecraft.suit.discord

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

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
) {
    suspend fun execute(
        method: String,
        endpointPath: String,
        payloadJson: String? = null
    ): DiscordHttpResponse = withContext(Dispatchers.IO) {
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

        val resp = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        val retryAfter = resp.headers().firstValue("Retry-After").orElse(null)
            ?.trim()?.toDoubleOrNull()?.let { kotlin.math.ceil(it).toLong().coerceAtLeast(1L) }

        DiscordHttpResponse(
            statusCode = resp.statusCode(),
            body = resp.body().orEmpty(),
            retryAfterSeconds = retryAfter
        )
    }
}
