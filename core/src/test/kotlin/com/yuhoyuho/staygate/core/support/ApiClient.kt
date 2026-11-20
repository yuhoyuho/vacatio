package com.yuhoyuho.staygate.core.support

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.channel.ChannelApiPaths
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

data class ApiResponse(val status: Int, val body: JsonNode) {
    val code: String? get() = body.get("code")?.asString()
    fun text(field: String): String = body.get(field).asString()
}

/** 동시성 테스트용 실제 HTTP 클라이언트. 스레드 안전하다. */
class ApiClient(port: Int) {
    private val base = "http://localhost:$port"
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val json = JsonMapper.builder().build()

    fun quote(roomTypeId: String, checkIn: String, checkOut: String): ApiResponse =
        post("/quotes", """{"roomTypeId":"$roomTypeId","checkIn":"$checkIn","checkOut":"$checkOut"}""")

    fun hold(clientId: String, idempotencyKey: String, quoteId: String): ApiResponse =
        post("/reservations/holds", """{"quoteId":"$quoteId"}""", "X-Client-Id" to clientId, "Idempotency-Key" to idempotencyKey)

    fun confirm(reservationId: String): ApiResponse = post("/reservations/$reservationId/confirm", "")

    fun cancel(reservationId: String): ApiResponse = post("/reservations/$reservationId/cancel", "")

    /** 운영자 API POST (X-Admin-Token 개발용 기본값). */
    fun admin(path: String, body: String = ""): ApiResponse = post(path, body, AdminApi.HEADER to AdminApi.DEV_TOKEN)

    /** 서명된 모델 B 예약 이벤트 웹훅 (ADR 0012-2). [epochSeconds]는 테스트 시계 값을 넘긴다. */
    fun reservationEvent(channel: String, body: String, epochSeconds: Long): ApiResponse {
        val path = ChannelApiPaths.reservationEvents(channel)
        return post(path, body, ChannelSignature.HEADER to ChannelSignature.sign("dev-only-$channel-secret", "POST", path, body, epochSeconds))
    }

    private fun post(path: String, body: String, vararg headers: Pair<String, String>): ApiResponse {
        val request = HttpRequest.newBuilder(URI.create(base + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return ApiResponse(response.statusCode(), json.readTree(response.body().ifBlank { "{}" }))
    }
}
