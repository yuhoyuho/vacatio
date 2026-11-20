package com.yuhoyuho.staygate.channelsim.client

import com.yuhoyuho.staygate.contracts.ChannelSignature
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration

/**
 * 채널 역할로 core를 부를 때의 설정 (`channelsim.core.*`, 구현 명세 5.3).
 * 비밀키는 core의 `staygate.channels.secrets.*`와 같아야 한다. 기본값은 양쪽 모두 `dev-only-{ch}-secret`.
 */
@ConfigurationProperties("channelsim.core")
data class CoreClientProperties(
    val baseUrl: String = "http://localhost:8080",
    val secrets: Map<String, String> = emptyMap(),
    val timeout: Duration = Duration.ofSeconds(10),
    val retryLimit: Int = 5,
) {
    fun secret(channel: String): String = secrets[channel] ?: "dev-only-$channel-secret"
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CoreClientProperties::class)
class CoreClientConfig

/** core 호출. 채널 API(`/channel-api/...`)는 HMAC 서명을 붙이고, 견적(`/quotes`)은 공개 API라 서명하지 않는다. */
@Component
class CoreClient(private val properties: CoreClientProperties, private val json: JsonMapper) {

    /** core 주소. 기본은 설정값이고, core가 랜덤 포트로 뜨는 통합 테스트만 `PUT /admin/core`로 바꾼다. */
    @Volatile
    private var target: String = properties.baseUrl

    val baseUrl: String get() = target

    fun redirect(baseUrl: String) {
        target = baseUrl.trimEnd('/')
    }

    data class Response(val status: Int, val body: JsonNode?) {
        val code: String? get() = body?.get("code")?.asString()

        fun text(field: String): String? = body?.get(field)?.takeUnless { it.isNull }?.asString()
    }

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private val clock: Clock = Clock.systemUTC()

    fun quote(roomTypeId: String, checkIn: String, checkOut: String): Response =
        send("POST", "/quotes", """{"roomTypeId":"$roomTypeId","checkIn":"$checkIn","checkOut":"$checkOut"}""", signature = null)

    fun signed(channel: String, method: String, path: String, body: String = ""): Response =
        send(method, path, body, ChannelSignature.sign(properties.secret(channel), method, path, body, clock.instant().epochSecond))

    /** 연결 실패·타임아웃은 상태 0으로 돌려준다 (재시도 판단은 호출 측). */
    private fun send(method: String, path: String, body: String, signature: String?): Response {
        val request = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(properties.timeout)
            .header("Content-Type", "application/json")
            .apply { signature?.let { header(ChannelSignature.HEADER, it) } }
            .method(method, if (method == "GET") HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
            .build()
        return try {
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            Response(response.statusCode(), response.body().takeIf { it.isNotBlank() }?.let { runCatching { json.readTree(it) }.getOrNull() })
        } catch (e: IOException) {
            Response(0, null)
        }
    }
}
