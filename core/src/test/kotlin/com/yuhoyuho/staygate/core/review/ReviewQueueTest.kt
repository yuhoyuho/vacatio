package com.yuhoyuho.staygate.core.review

import com.mongodb.client.MongoClient
import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.inventory.InventoryLedgerEntry
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.support.AdminApi
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IndependentChecker
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.ModelBChannels
import com.yuhoyuho.staygate.core.support.ModelBEvents.CHECK_IN
import com.yuhoyuho.staygate.core.support.ModelBEvents.event
import com.yuhoyuho.staygate.core.support.ModelBWebhook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper

/**
 * 리뷰 큐 (구현 명세 4.5, PLAN 5.2·6절): 수용은 재고를 원자적으로 다시 확보하고, 거절은 채널의 외부 취소를 확인할 때까지 REJECTING이다.
 * 모든 처리는 항목 OPEN 조건부 → 두 번 눌러도, 수용·거절이 동시에 와도 하나만 성공한다.
 */
@IntegrationTest
@ModelBChannels
@AutoConfigureMockMvc
class ReviewQueueTest(
    @Autowired mockMvc: MockMvc,
    @Autowired json: JsonMapper,
    @Autowired private val fx: Fixtures,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val mongoClient: MongoClient,
) : IntegrationTestBase() {

    private val webhook by lazy { ModelBWebhook(mockMvc, json, clock) }
    private val admin by lazy { AdminApi(mockMvc) }
    private val night1 = CHECK_IN
    private val night2 = CHECK_IN.plusDays(1)

    /** 2박 재고 1. night2를 다른 외부 예약이 먼저 확보 → airbnb-r-1은 PENDING_REVIEW. */
    @BeforeEach
    fun 보류_예약() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 1)
        webhook.send(event(ext = "airbnb-blocker", checkIn = night2, checkOut = night2.plusDays(1)))
        webhook.send(event()).andExpect { jsonPath("$.status") { value("PENDING_REVIEW") } }
    }

    private fun pending(): Reservation = fx.reservations().single { it.externalReservationId == "airbnb-r-1" }

    private fun item(type: ReviewType = ReviewType.MODEL_B_CONFLICT): ReviewItem =
        mongoTemplate.findAll(ReviewItem::class.java).single { it.reservationId == pending().reservationId && it.type == type }

    private fun ledgerOf(id: String) = mongoTemplate.findAll(InventoryLedgerEntry::class.java).filter { it.reservationId == id }

    private fun releaseBlocker() =
        webhook.send(event(ext = "airbnb-blocker", version = 2, status = ExternalStatus.CANCELLED, checkIn = night2, checkOut = night2.plusDays(1)))

    private fun assertCheckerClean() {
        val report = IndependentChecker.run(mongoClient, mongoTemplate)
        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
    }

    @Test
    fun `OPEN 항목을 예약 요약과 함께 조회한다`() {
        admin.get("/admin/review-queue?status=OPEN").andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].type") { value("MODEL_B_CONFLICT") }
            jsonPath("$.items[0].reservation.status") { value("PENDING_REVIEW") }
            jsonPath("$.items[0].reservation.externalReservationId") { value("airbnb-r-1") }
        }
    }

    @Test
    fun `재고가 풀린 뒤 수용하면 모든 숙박일을 확보해 CONFIRMED가 되고 그때부터 채널에 보낸다`() {
        releaseBlocker()
        val id = item().id

        admin.post("/admin/review-queue/$id/accept").andExpect {
            status { isOk() }
            jsonPath("$.item.status") { value("RESOLVED") }
            jsonPath("$.item.resolution") { value("ACCEPTED") }
            jsonPath("$.reservation.status") { value("CONFIRMED") }
        }

        val r = pending()
        assertThat(r.status).isEqualTo(ReservationStatus.CONFIRMED)
        assertThat(r.version).isEqualTo(2)
        assertThat(ledgerOf(r.reservationId).map { it.transition }).containsExactly(LedgerTransition.SECURE, LedgerTransition.SECURE)
        dispatcher.runOnce()
        assertThat(mongoTemplate.findAll(OutboxDelivery::class.java).filter { it.resourceType == ResourceType.RESERVATION && it.resourceKey == r.reservationId })
            .singleElement().extracting("destination", "targetVersion").containsExactly("airbnb", 2L)
        assertCheckerClean()
    }

    @Test
    fun `숙박일 하나라도 매진이면 수용은 409 SOLD_OUT이고 모든 날짜·항목·예약이 그대로다`() {
        val id = item().id
        val before = listOf(fx.day("rt-1", night1), fx.day("rt-1", night2))

        admin.post("/admin/review-queue/$id/accept").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("SOLD_OUT") }
        }

        assertThat(listOf(fx.day("rt-1", night1), fx.day("rt-1", night2))).isEqualTo(before) // night1의 확보도 되돌려졌다
        assertThat(pending().status).isEqualTo(ReservationStatus.PENDING_REVIEW)
        assertThat(pending().version).isEqualTo(1)
        assertThat(ledgerOf(pending().reservationId)).isEmpty()
        assertThat(item().status).isEqualTo(ReviewStatus.OPEN)
        assertCheckerClean()
    }

    @Test
    fun `거절하면 REJECTING을 채널에 취소 요청으로 보내고 채널의 취소 웹훅이 와야 REJECTED가 된다`() {
        val id = item().id

        admin.post("/admin/review-queue/$id/reject").andExpect {
            status { isOk() }
            jsonPath("$.item.resolution") { value("REJECTED") }
            jsonPath("$.reservation.status") { value("REJECTING") }
        }
        assertThat(pending().status).isEqualTo(ReservationStatus.REJECTING)
        dispatcher.runOnce()
        assertThat(mongoTemplate.findAll(OutboxDelivery::class.java).filter { it.resourceKey == pending().reservationId })
            .singleElement().extracting("destination", "targetVersion").containsExactly("airbnb", 2L)

        webhook.send(event(version = 2, status = ExternalStatus.CANCELLED)).andExpect { jsonPath("$.status") { value("REJECTED") } }

        assertThat(pending().status).isEqualTo(ReservationStatus.REJECTED)
        assertThat(ledgerOf(pending().reservationId)).isEmpty()
        assertCheckerClean()
    }

    @Test
    fun `이미 처리한 항목을 다시 처리하면 409 REVIEW_ALREADY_RESOLVED다`() {
        val id = item().id
        admin.post("/admin/review-queue/$id/reject").andExpect { status { isOk() } }

        admin.post("/admin/review-queue/$id/reject").andExpect { jsonPath("$.code") { value("REVIEW_ALREADY_RESOLVED") } }
        admin.post("/admin/review-queue/$id/accept").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("REVIEW_ALREADY_RESOLVED") }
        }
        assertThat(pending().status).isEqualTo(ReservationStatus.REJECTING)
    }

    @Test
    fun `채널이 먼저 취소한 예약은 수용도 거절도 할 수 없다`() {
        val id = item().id
        webhook.send(event(version = 2, status = ExternalStatus.CANCELLED))

        admin.post("/admin/review-queue/$id/accept").andExpect { jsonPath("$.code") { value("REVIEW_ALREADY_RESOLVED") } }
        admin.post("/admin/review-queue/$id/reject").andExpect { jsonPath("$.code") { value("REVIEW_ALREADY_RESOLVED") } }
        assertThat(pending().status).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(item().resolution).isEqualTo(ReviewResolution.EXTERNALLY_CANCELLED)
    }

    @Test
    fun `종류에 맞지 않는 처리는 409이고 없는 항목은 404다`() {
        admin.post("/admin/review-queue/${item().id}/acknowledge").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("REVIEW_TYPE_MISMATCH") }
        }
        admin.post("/admin/review-queue/no-such-item/accept").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("REVIEW_NOT_FOUND") }
        }
        assertThat(item().status).isEqualTo(ReviewStatus.OPEN)
    }
}
