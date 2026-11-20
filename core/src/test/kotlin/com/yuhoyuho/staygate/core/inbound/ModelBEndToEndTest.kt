package com.yuhoyuho.staygate.core.inbound

import com.mongodb.client.MongoClient
import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.core.delivery.DeliveryWorker
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reconciliation.ChannelReconciler
import com.yuhoyuho.staygate.core.reconciliation.ReconciliationTrigger
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.review.ReviewItem
import com.yuhoyuho.staygate.core.review.ReviewType
import com.yuhoyuho.staygate.core.support.ApiClient
import com.yuhoyuho.staygate.core.support.ChannelSimulator
import com.yuhoyuho.staygate.core.support.ConcurrencyTest
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IndependentChecker
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.ModelBChannels
import com.yuhoyuho.staygate.core.support.WithChannelSimulator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * 모델 B 끝까지 (구현 명세 6·8.2절): core → 채널 재고 전송 → 채널이 자기 노출 재고로 판매 → 확정 웹훅 → core 확보/보류
 * → 운영자 거절 → REJECTING 전송 → 채널 취소 웹훅 → REJECTED. 양방향 모두 실제 HTTP다 (시뮬레이터는 같은 JVM, ADR 0008-5).
 */
@ConcurrencyTest
@WithChannelSimulator
@ModelBChannels
class ModelBEndToEndTest(
    @LocalServerPort private val port: Int,
    @Autowired private val simulator: ChannelSimulator,
    @Autowired private val fx: Fixtures,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val reconciler: ChannelReconciler,
    @Autowired private val mongoClient: MongoClient,
) : IntegrationTestBase() {

    private val json = JsonMapper.builder().build()
    private val api by lazy { ApiClient(port) }
    private val day = LocalDate.of(2026, 12, 24)
    private val modelB = listOf("airbnb", "booking")

    @BeforeEach
    fun 시뮬레이터_연결() {
        simulator.reset()
        simulator.pointTo(port)
        // 시뮬레이터는 실제 시각으로 서명한다 → core 시계도 실제 시각에 맞춘다 (서명 허용 시각 차 300초)
        clock.setTo(Instant.now())
    }

    /** 대사가 채널에 없는 재고를 다시 열고, 워커가 모델 B 채널에 보낸다 → 채널이 노출 재고를 갖는다. */
    private fun exposeToModelBChannels() {
        reconciler.runOnce(ReconciliationTrigger.MANUAL)
        dispatcher.runOnce()
        modelB.forEach { worker.runOnce(it) }
    }

    private fun bookB(channel: String, action: String = "CONFIRM"): JsonNode = json.readTree(
        simulator.send(
            "POST", "/admin/traffic/book-b",
            """{"channel":"$channel","roomTypeId":"rt-1","checkIn":"$day","checkOut":"${day.plusDays(1)}","action":"$action"}""",
        ).body(),
    )

    private fun stats(channel: String): JsonNode = json.readTree(simulator.send("GET", "/admin/model-b/stats").body()).get(channel)

    /** 조건이 맞을 때까지 기다린다 (비동기 웹훅의 도착 확인용 폴링, 지연 재현용 sleep이 아니다). */
    private fun await(what: String, timeout: Duration = Duration.ofSeconds(20), condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "$what 를 기다리다 시간 초과" }
            Thread.sleep(20)
        }
    }

    private fun idle() = await("웹훅 처리") { modelB.all { stats(it).get("outstanding").asLong() == 0L } }

    private fun assertCheckerClean() {
        val report = IndependentChecker.run(mongoClient, mongoTemplate)
        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
    }

    @Test
    fun `두 채널이 마지막 1실을 각자 팔면 하나는 CONFIRMED, 하나는 PENDING_REVIEW이고 중앙 재고는 넘치지 않는다`() {
        fx.room("rt-1", day, days = 1, total = 1)
        exposeToModelBChannels()

        assertThat(bookB("airbnb").get("outcome").asString()).isEqualTo("SOLD")
        assertThat(bookB("booking").get("outcome").asString()).isEqualTo("SOLD") // booking은 아직 노출 1을 보고 있다
        idle()

        val modelBReservations = fx.reservations().filter { it.channel in modelB }
        assertThat(modelBReservations).hasSize(2) // 외부 확정 2건 모두 받았다
        assertThat(modelBReservations.map { it.status }).containsExactlyInAnyOrder(ReservationStatus.CONFIRMED, ReservationStatus.PENDING_REVIEW)
        assertThat(fx.day("rt-1", day)).extracting("held", "confirmed").containsExactly(0, 1)
        // 탐지율 = PENDING_REVIEW / (외부 확정 − 확보 가능 재고) = 1 / (2 − 1)
        val sold = modelB.sumOf { stats(it).get("sold").asLong() }
        assertThat(modelBReservations.count { it.status == ReservationStatus.PENDING_REVIEW }.toLong()).isEqualTo(sold - 1)
        assertThat(mongoTemplate.findAll(ReviewItem::class.java).map { it.type }).containsExactly(ReviewType.MODEL_B_CONFLICT)
        assertCheckerClean()
    }

    @Test
    fun `거절하면 채널에 REJECTING이 가고 채널이 외부 취소 웹훅을 보내 REJECTED로 끝난다`() {
        fx.room("rt-1", day, days = 1, total = 1)
        exposeToModelBChannels()
        bookB("airbnb")
        bookB("booking")
        idle()
        val pending = fx.reservations().single { it.status == ReservationStatus.PENDING_REVIEW }
        val item = mongoTemplate.findAll(ReviewItem::class.java).single()

        assertThat(api.admin("/admin/review-queue/${item.id}/reject").status).isEqualTo(200)
        dispatcher.runOnce()
        worker.runOnce(pending.channel!!)
        idle()

        await("REJECTED") { fx.reservations().single { it.reservationId == pending.reservationId }.status == ReservationStatus.REJECTED }
        assertThat(stats(pending.channel!!).get("rejectCancels").asLong()).isEqualTo(1)
        val state = mongoTemplate.findAll(ExternalReservationState::class.java).single { it.reservationId == pending.reservationId }
        assertThat(state.lastExternalStatus).isEqualTo(ExternalStatus.CANCELLED)
        assertThat(state.lastExternalVersion).isEqualTo(2)
        assertThat(fx.day("rt-1", day).confirmed).isEqualTo(1) // CONFIRMED 쪽은 그대로
        assertCheckerClean()
    }

    @Test
    fun `채널이 취소 v2를 생성 v1보다 먼저 보내도 예약이 생기지 않는다`() {
        fx.room("rt-1", day, days = 1, total = 3)
        exposeToModelBChannels()
        check(simulator.send("PUT", "/admin/faults/airbnb", """{"webhookReorderRate":1.0}""").statusCode() == 200)

        val ext = bookB("airbnb", action = "CONFIRM_THEN_CANCEL").get("externalReservationId").asString()
        idle()

        assertThat(fx.reservations().filter { it.externalReservationId == ext }).isEmpty()
        val state = mongoTemplate.findAll(ExternalReservationState::class.java).single { it.externalReservationId == ext }
        assertThat(state.lastExternalStatus).isEqualTo(ExternalStatus.CANCELLED)
        assertThat(state.lastExternalVersion).isEqualTo(2)
        assertThat(stats("airbnb").get("reordered").asLong()).isEqualTo(1)
        assertThat(fx.day("rt-1", day)).extracting("held", "confirmed").containsExactly(0, 0)
        assertCheckerClean()
    }

    @Test
    fun `채널이 판매로 줄인 노출값은 대사가 core 값으로 다시 맞춘다`() {
        fx.room("rt-1", day, days = 1, total = 5)
        exposeToModelBChannels()
        bookB("airbnb")
        idle()
        // airbnb는 판매 후 로컬로 4, core는 확보 후 4 → 같다. booking은 아직 5를 노출 중이고 core는 4다
        val coreAvailable = fx.day("rt-1", day).exposedAvailable()
        assertThat(coreAvailable).isEqualTo(4)

        exposeToModelBChannels() // 확보로 생긴 재고 이벤트 + 대사
        dispatcher.runOnce()
        modelB.forEach { worker.runOnce(it) }

        modelB.forEach { ch ->
            val exposed = json.readTree(simulator.send("GET", "/channels/$ch/inventory/rt-1/$day").body()).get("available").asInt()
            assertThat(exposed).`as`(ch).isEqualTo(coreAvailable)
        }
    }

    @Test
    fun `판매가 core 재고를 바꾸지 않아도(PENDING_REVIEW) 채널이 줄인 노출값을 대사가 core 값으로 맞춘다`() {
        fx.room("rt-1", day, days = 1, total = 1)
        exposeToModelBChannels()
        bookB("airbnb")
        bookB("booking") // 확보 실패 → PENDING_REVIEW. core 재고 버전은 그대로다
        idle()
        assertThat(fx.reservations().count { it.status == ReservationStatus.PENDING_REVIEW }).isEqualTo(1)

        exposeToModelBChannels() // 재고 이벤트 전송 + 대사(채널 판매로 반영 버전을 모르게 된 날짜를 다시 연다)
        reconciler.runOnce(ReconciliationTrigger.MANUAL)
        dispatcher.runOnce()
        modelB.forEach { worker.runOnce(it) }

        val coreAvailable = fx.day("rt-1", day).exposedAvailable()
        modelB.forEach { ch ->
            val entry = json.readTree(simulator.send("GET", "/channels/$ch/inventory/rt-1/$day").body())
            assertThat(entry.get("available").asInt()).`as`("$ch 노출").isEqualTo(coreAvailable)
            assertThat(entry.get("appliedVersion").asLong()).`as`("$ch 버전").isEqualTo(fx.day("rt-1", day).version)
        }
        assertThat(json.readTree(simulator.send("GET", "/admin/stats").body()).get("booking").get("duplicateApplies").asLong()).isZero()
    }

    @Test
    fun `웹훅 중복과 응답 유실 재전송이 섞여도 예약은 외부 확정마다 하나다`() {
        fx.room("rt-1", day, days = 1, total = 10)
        exposeToModelBChannels()
        check(simulator.send("PUT", "/admin/faults/airbnb", """{"webhookDuplicateRate":1.0,"webhookLossRate":1.0}""").statusCode() == 200)

        val exts = (1..5).map { bookB("airbnb").get("externalReservationId").asString() }
        idle()

        assertThat(stats("airbnb").get("webhooksSent").asLong()).isGreaterThanOrEqualTo(15) // 이벤트마다 중복 1 + 원본 1 + 재전송 1
        assertThat(fx.reservations().filter { it.channel == "airbnb" }.map { it.externalReservationId }).containsExactlyInAnyOrderElementsOf(exts)
        assertThat(mongoTemplate.findAll(InboundEvent::class.java)).hasSize(5)
        assertThat(fx.day("rt-1", day).confirmed).isEqualTo(5)
        assertCheckerClean()
    }
}
