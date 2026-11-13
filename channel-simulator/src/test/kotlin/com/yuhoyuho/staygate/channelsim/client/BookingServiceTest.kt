package com.yuhoyuho.staygate.channelsim.client

import com.sun.net.httpserver.HttpServer
import com.yuhoyuho.staygate.channelsim.ChannelSimulatorApplication
import com.yuhoyuho.staygate.channelsim.fault.FaultInjector
import com.yuhoyuho.staygate.channelsim.fault.FaultSettings
import com.yuhoyuho.staygate.contracts.ChannelSignature
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 채널 역할 예약 클라이언트 (구현 명세 5.3). core 대신 가짜 core(JDK HttpServer)를 띄워 보낸 요청을 기록·검증한다.
 * 시뮬레이터 모듈은 core에 의존하지 않으므로 실제 core와의 연결은 실험 스크립트(U9)가 검증한다.
 */
@SpringBootTest(properties = ["spring.config.name=${ChannelSimulatorApplication.CONFIG_NAME}"])
class BookingServiceTest(@Autowired private val bookings: BookingService, @Autowired private val faults: FaultInjector) {

    data class Call(val method: String, val path: String, val body: String, val signature: ChannelSignature.Verification?)

    @BeforeEach
    fun reset() {
        calls.clear()
        responses.clear()
        faults.clear()
        respond("POST", "/quotes", 201, """{"quoteId":"q-1"}""")
        respond("POST", "/holds", 201, """{"reservationId":"r-1","status":"HOLD"}""")
        respond("POST", "/confirm", 200, """{"reservationId":"r-1","status":"CONFIRMED"}""")
        respond("POST", "/cancel", 200, """{"reservationId":"r-1","status":"CANCELLED"}""")
        respond("GET", "/reservations/", 200, """{"reservationId":"r-1","status":"CONFIRMED"}""")
    }

    private fun book(action: BookingAction = BookingAction.CONFIRM) =
        bookings.book(BookingRequest("naver", "rt-1", "2026-12-24", "2026-12-26", action))

    private fun channelCalls(suffix: String, method: String = "POST") =
        calls.filter { it.method == method && it.path.startsWith("/channel-api/") && it.path.endsWith(suffix) }

    @Test
    fun `견적 → HOLD → 확정을 순서대로 부르고 채널 API에는 모두 올바른 서명을 붙인다`() {
        val result = book()

        assertThat(result.outcome).isEqualTo("CONFIRMED")
        assertThat(result.reservationId).isEqualTo("r-1")
        assertThat(result.externalReservationId).startsWith("naver-")
        assertThat(result.anomalies).isEmpty()
        assertThat(calls.map { it.path.substringAfterLast('/') }).containsExactly("quotes", "holds", "confirm")
        assertThat(calls.filter { it.path.startsWith("/channel-api/") }).allSatisfy {
            assertThat(it.signature).isEqualTo(ChannelSignature.Verification.VALID)
        }
        assertThat(channelCalls("/holds").single().body).contains(result.externalReservationId!!).contains("q-1")
    }

    @Test
    fun `HOLD만 하는 시도는 확정하지 않는다`() {
        assertThat(book(BookingAction.HOLD_ONLY).outcome).isEqualTo("HELD")
        assertThat(channelCalls("/confirm")).isEmpty()
    }

    @Test
    fun `확정 뒤 취소하는 시도는 취소까지 부른다`() {
        assertThat(book(BookingAction.CONFIRM_THEN_CANCEL).outcome).isEqualTo("CANCELLED")
        assertThat(channelCalls("/cancel")).hasSize(1)
    }

    @Test
    fun `503을 받으면 같은 요청으로 다시 보낸다`() {
        val attempts = AtomicInteger()
        respond("POST", "/holds") { if (attempts.incrementAndGet() <= 2) 503 to """{"code":"RETRY_LATER"}""" else 201 to """{"reservationId":"r-1","status":"HOLD"}""" }

        val result = book()

        assertThat(result.outcome).isEqualTo("CONFIRMED")
        assertThat(channelCalls("/holds")).hasSize(3)
        assertThat(channelCalls("/holds").map { it.body }.toSet()).hasSize(1) // 같은 externalReservationId = 같은 멱등키
    }

    @Test
    fun `매진이면 확정하지 않고 SOLD_OUT으로 끝난다`() {
        respond("POST", "/holds", 409, """{"code":"SOLD_OUT"}""")

        assertThat(book().outcome).isEqualTo("SOLD_OUT")
        assertThat(channelCalls("/confirm")).isEmpty()
    }

    @Test
    fun `확정 응답이 유실되면 조회로 결과를 확인하고 이미 확정이면 다시 보내지 않는다`() {
        faults.set("naver", FaultSettings(confirmResponseLossRate = 1.0))

        assertThat(book().outcome).isEqualTo("CONFIRMED")
        assertThat(channelCalls("/confirm")).hasSize(1)
        assertThat(calls.filter { it.method == "GET" }).hasSize(1)
    }

    @Test
    fun `확정 응답이 유실됐고 조회해 보니 아직 HOLD면 같은 확정을 다시 보낸다`() {
        faults.set("naver", FaultSettings(confirmResponseLossRate = 1.0))
        respond("GET", "/reservations/", 200, """{"reservationId":"r-1","status":"HOLD"}""")

        assertThat(book().outcome).isEqualTo("CONFIRMED")
        assertThat(channelCalls("/confirm")).hasSize(2)
    }

    @Test
    fun `중복 장애면 같은 요청을 두 번 보낸다`() {
        faults.set("naver", FaultSettings(duplicateRate = 1.0))

        book()

        assertThat(channelCalls("/holds")).hasSize(2)
        assertThat(channelCalls("/confirm")).hasSize(2)
    }

    @Test
    fun `오래된 생성 요청을 다시 보내 같은 예약이 오면 이상 없음, 새 예약이 오면 이상으로 기록한다`() {
        faults.set("naver", FaultSettings(replayOldRate = 1.0))
        assertThat(book().anomalies).isEmpty()
        assertThat(channelCalls("/holds")).hasSize(2)

        val n = AtomicInteger()
        respond("POST", "/holds") { 201 to """{"reservationId":"r-${n.incrementAndGet()}","status":"HOLD"}""" }
        assertThat(book().anomalies).containsExactly("replay-created-new")
    }

    private fun respond(method: String, suffix: String, status: Int, body: String) = respond(method, suffix) { status to body }

    private fun respond(method: String, suffix: String, handler: () -> Pair<Int, String>) {
        responses["$method $suffix"] = handler
    }

    companion object {
        private val calls = CopyOnWriteArrayList<Call>()
        private val responses = ConcurrentHashMap<String, () -> Pair<Int, String>>()

        /** 가짜 core. 경로 끝(GET은 경로 중간)으로 응답을 고르고, 채널 API 요청의 서명을 실제 시각으로 검증한다. */
        private val stub: HttpServer = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
            createContext("/") { exchange ->
                val method = exchange.requestMethod
                val path = exchange.requestURI.path
                val body = exchange.requestBody.readAllBytes().decodeToString()
                val signature = if (path.startsWith("/channel-api/")) {
                    val channel = path.removePrefix("/channel-api/").substringBefore('/')
                    ChannelSignature.verify(
                        "dev-only-$channel-secret", exchange.requestHeaders.getFirst(ChannelSignature.HEADER), method, path, body, Instant.now().epochSecond,
                    )
                } else {
                    null
                }
                calls += Call(method, path, body, signature)
                val handler = responses.entries.firstOrNull { (key, _) ->
                    val (m, suffix) = key.split(' ', limit = 2)
                    m == method && (path.endsWith(suffix) || (m == "GET" && path.contains(suffix)))
                }?.value
                val (status, payload) = handler?.invoke() ?: (404 to "{}")
                val bytes = payload.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

        @JvmStatic
        @DynamicPropertySource
        fun coreUrl(registry: DynamicPropertyRegistry) {
            registry.add("channelsim.core.base-url") { "http://localhost:${stub.address.port}" }
        }

        @JvmStatic
        @AfterAll
        fun stop() = stub.stop(0)
    }
}
