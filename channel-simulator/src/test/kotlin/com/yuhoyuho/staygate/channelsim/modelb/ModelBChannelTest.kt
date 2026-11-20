package com.yuhoyuho.staygate.channelsim.modelb

import com.sun.net.httpserver.HttpServer
import com.yuhoyuho.staygate.channelsim.ChannelSimulatorApplication
import com.yuhoyuho.staygate.channelsim.fault.FaultInjector
import com.yuhoyuho.staygate.channelsim.fault.FaultSettings
import com.yuhoyuho.staygate.channelsim.receive.ChannelStore
import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 모델 B 채널 (구현 명세 6절, ADR 0012): 채널은 **자기가 마지막으로 받은 노출 재고**로 팔고, 확정 뒤 웹훅으로 core에 알린다.
 * 그래서 노출 재고가 늦게 갱신되면 두 채널이 마지막 1실을 함께 판다(초과 판매 재현). 가짜 core로 보낸 웹훅을 기록·검증한다.
 */
@SpringBootTest(properties = ["spring.config.name=${ChannelSimulatorApplication.CONFIG_NAME}", "channelsim.model-b=airbnb,booking"])
@AutoConfigureMockMvc
class ModelBChannelTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val store: ChannelStore,
    @Autowired private val faults: FaultInjector,
    @Autowired private val modelB: ModelBChannel,
) {
    private val json = JsonMapper.builder().build()

    @BeforeEach
    fun reset() {
        webhooks.clear()
        failNext.set(0)
        faults.clear()
        store.reset()
        modelB.reset()
        expose("airbnb", available = 1)
        expose("booking", available = 1)
    }

    private fun expose(channel: String, available: Int, version: Long = 1) {
        listOf("2026-12-24", "2026-12-25").forEach {
            store.channel(channel)!!.applyInventory("rt-1", it, InventoryCommand("cmd-$channel-$it-$version", available, version))
        }
    }

    private fun book(channel: String = "airbnb", action: String = "CONFIRM") = mockMvc.post("/admin/traffic/book-b") {
        contentType = MediaType.APPLICATION_JSON
        content = """{"channel":"$channel","roomTypeId":"rt-1","checkIn":"2026-12-24","checkOut":"2026-12-26","action":"$action"}"""
    }

    private fun bookResult(channel: String = "airbnb", action: String = "CONFIRM"): JsonNode =
        json.readTree(book(channel, action).andReturn().response.contentAsString)

    /** 비동기 웹훅이 [count]건 도착할 때까지 기다린다 (지연을 재현하려고 잠자는 것이 아니라 도착을 확인하는 폴링). */
    private fun awaitWebhooks(count: Int, timeout: Duration = Duration.ofSeconds(10)): List<Webhook> {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (webhooks.size < count && System.nanoTime() < deadline) Thread.onSpinWait()
        assertThat(webhooks).`as`("웹훅 도착").hasSizeGreaterThanOrEqualTo(count)
        return webhooks.toList()
    }

    private fun settings(channel: String, value: FaultSettings) = faults.set(channel, value)

    @Test
    fun `채널은 자기 노출 재고로 팔고 판 만큼 노출값을 줄인 뒤 서명된 확정 웹훅을 보낸다`() {
        val result = bookResult()

        assertThat(result.get("outcome").asString()).isEqualTo("SOLD")
        val ext = result.get("externalReservationId").asString()
        assertThat(ext).startsWith("airbnb-b-")
        assertThat(store.channel("airbnb")!!.inventory("rt-1", "2026-12-24")!!.available).isZero()
        assertThat(store.channel("airbnb")!!.inventory("rt-1", "2026-12-25")!!.available).isZero()

        val hook = awaitWebhooks(1).single()
        assertThat(hook.path).isEqualTo("/channel-api/airbnb/reservation-events")
        assertThat(hook.signature).isEqualTo(ChannelSignature.Verification.VALID)
        assertThat(hook.body.get("externalReservationId").asString()).isEqualTo(ext)
        assertThat(hook.body.get("externalVersion").asLong()).isEqualTo(1)
        assertThat(hook.body.get("externalStatus").asString()).isEqualTo("CONFIRMED")
        assertThat(hook.body.get("reportedTotal").asLong()).isEqualTo(200_000) // 가짜 core 견적 금액
    }

    @Test
    fun `판매로 바뀐 노출값은 반영 버전을 모름으로 표시해 core가 같은 버전을 다시 보내도 적용된다`() {
        bookResult()
        val sold = store.channel("airbnb")!!.inventory("rt-1", "2026-12-24")!!
        // 채널 자체 판매로 바뀐 값은 어떤 core 버전과도 맞지 않는다 → 대사가 뒤처짐(appliedVersion < core)으로 보고 다시 연다
        assertThat(sold.appliedVersion).isEqualTo(-1)

        // core는 commandId = hash(대상, 리소스, 버전)이라 같은 버전을 다시 보내면 처음과 같은 commandId다 (코드 리뷰)
        val again = store.channel("airbnb")!!.applyInventory("rt-1", "2026-12-24", InventoryCommand("cmd-airbnb-2026-12-24-1", 1, 1))

        assertThat(again.result.name).isEqualTo("APPLIED")
        assertThat(store.channel("airbnb")!!.inventory("rt-1", "2026-12-24")!!.available).isEqualTo(1)
        assertThat(store.channel("airbnb")!!.stats().duplicateApplies).isZero() // 상태를 잃은 뒤 다시 받은 것이지 중복 적용이 아니다
    }

    @Test
    fun `노출 재고가 0이면 팔지 않는다`() {
        bookResult()

        assertThat(bookResult().get("outcome").asString()).isEqualTo("SOLD_OUT_LOCAL")
        assertThat(modelB.stats("airbnb").sold).isEqualTo(1)
        assertThat(modelB.stats("airbnb").soldOutLocal).isEqualTo(1)
    }

    @Test
    fun `두 채널이 같은 마지막 1실을 각자 판다 - 모델 B 초과 판매의 원인`() {
        assertThat(bookResult("airbnb").get("outcome").asString()).isEqualTo("SOLD")
        assertThat(bookResult("booking").get("outcome").asString()).isEqualTo("SOLD")

        assertThat(awaitWebhooks(2).map { it.path.substringAfter("/channel-api/").substringBefore('/') }).containsExactlyInAnyOrder("airbnb", "booking")
    }

    @Test
    fun `모델 A 채널로 book-b를 부르면 409다`() {
        book("naver").andExpect { status { isConflict() } }
    }

    @Test
    fun `확정 후 취소는 버전 2의 취소 웹훅을 보내고 순서 역전 장애면 취소가 먼저 도착한다`() {
        settings("airbnb", FaultSettings(webhookReorderRate = 1.0))

        bookResult(action = "CONFIRM_THEN_CANCEL")

        val hooks = awaitWebhooks(2)
        assertThat(hooks.map { it.body.get("externalVersion").asLong() to it.body.get("externalStatus").asString() })
            .containsExactly(2L to "CANCELLED", 1L to "CONFIRMED")
        assertThat(modelB.stats("airbnb").reordered).isEqualTo(1)
    }

    @Test
    fun `중복 장애면 같은 eventId를 두 번 보낸다`() {
        settings("airbnb", FaultSettings(webhookDuplicateRate = 1.0))

        bookResult()

        val hooks = awaitWebhooks(2)
        assertThat(hooks.map { it.body.get("eventId").asString() }.distinct()).hasSize(1)
    }

    @Test
    fun `core가 503이거나 응답이 유실되면 같은 eventId로 다시 보낸다`() {
        failNext.set(2)

        bookResult()

        val hooks = awaitWebhooks(3)
        assertThat(hooks.map { it.body.get("eventId").asString() }.distinct()).hasSize(1)
        assertThat(modelB.stats("airbnb").webhookRetries).isEqualTo(2)

        webhooks.clear()
        settings("airbnb", FaultSettings(webhookLossRate = 1.0))
        expose("airbnb", available = 1, version = 2)
        bookResult()
        val lost = awaitWebhooks(2)
        assertThat(lost.map { it.body.get("eventId").asString() }.distinct()).hasSize(1)
    }

    @Test
    fun `core가 REJECTING을 보내면 외부에서 취소하고 다음 버전의 취소 웹훅을 보낸다`() {
        val ext = bookResult().get("externalReservationId").asString()
        awaitWebhooks(1)
        val command = """{"commandId":"c-rejecting","externalReservationId":"$ext","status":"REJECTING","version":2}"""

        mockMvc.put("/channels/airbnb/reservations/res-1") {
            contentType = MediaType.APPLICATION_JSON
            content = command
        }.andExpect { status { isOk() } }

        val cancel = awaitWebhooks(2).last()
        assertThat(cancel.body.get("externalReservationId").asString()).isEqualTo(ext)
        assertThat(cancel.body.get("externalVersion").asLong()).isEqualTo(2)
        assertThat(cancel.body.get("externalStatus").asString()).isEqualTo("CANCELLED")
        assertThat(modelB.stats("airbnb").rejectCancels).isEqualTo(1)

        // 같은 명령 재전송(replay)은 취소를 다시 보내지 않는다
        mockMvc.put("/channels/airbnb/reservations/res-1") {
            contentType = MediaType.APPLICATION_JSON
            content = command
        }
        assertThat(modelB.stats("airbnb").rejectCancels).isEqualTo(1)
    }

    data class Webhook(val path: String, val body: JsonNode, val signature: ChannelSignature.Verification)

    companion object {
        private val webhooks = CopyOnWriteArrayList<Webhook>()
        private val failNext = AtomicInteger()
        private val mapper = JsonMapper.builder().build()

        private val stub: HttpServer = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                val body = exchange.requestBody.readAllBytes().decodeToString()
                val (status, payload) = when {
                    path == "/quotes" -> 201 to """{"quoteId":"q-1","total":200000}"""
                    path.endsWith("/reservation-events") -> {
                        val channel = path.removePrefix("/channel-api/").substringBefore('/')
                        val verification = ChannelSignature.verify(
                            "dev-only-$channel-secret", exchange.requestHeaders.getFirst(ChannelSignature.HEADER), "POST", path, body, Instant.now().epochSecond,
                        )
                        webhooks += Webhook(path, mapper.readTree(body), verification)
                        if (failNext.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                            503 to """{"code":"RETRY_LATER"}"""
                        } else {
                            200 to """{"result":"APPLIED","reservationId":"res-1","status":"CONFIRMED"}"""
                        }
                    }
                    else -> 404 to "{}"
                }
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
            registry.add("channelsim.webhook-retry-backoff") { "10ms" }
        }

        @JvmStatic
        @AfterAll
        fun stop() = stub.stop(0)
    }
}
