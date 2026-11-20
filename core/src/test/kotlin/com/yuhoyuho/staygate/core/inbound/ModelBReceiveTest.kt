package com.yuhoyuho.staygate.core.inbound

import com.mongodb.client.MongoClient
import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.channel.ChannelApiPaths
import com.yuhoyuho.staygate.contracts.channel.ChannelModel
import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.inventory.InventoryLedgerEntry
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.outbox.AggregateType
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.review.ReviewItem
import com.yuhoyuho.staygate.core.review.ReviewResolution
import com.yuhoyuho.staygate.core.review.ReviewStatus
import com.yuhoyuho.staygate.core.review.ReviewType
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IndependentChecker
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.ModelBChannels
import com.yuhoyuho.staygate.core.support.ModelBEvents.CHECK_IN
import com.yuhoyuho.staygate.core.support.ModelBEvents.event
import com.yuhoyuho.staygate.core.support.ModelBWebhook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import tools.jackson.databind.json.JsonMapper

/**
 * 모델 B 수신 (ADR 0002·0012, 구현 명세 4.2~4.4): 확보 성공 → CONFIRMED(원장 SECURE), 실패 → PENDING_REVIEW(재고·원장 변화 0).
 * 모델 B는 외부 초과 판매를 막지 못한다. 보장은 "중앙 재고는 넘치지 않고, 초과 판매는 모두 PENDING_REVIEW로 탐지"다.
 */
@IntegrationTest
@ModelBChannels
@AutoConfigureMockMvc
class ModelBReceiveTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired json: JsonMapper,
    @Autowired private val fx: Fixtures,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val mongoClient: MongoClient,
) : IntegrationTestBase() {

    private val webhook by lazy { ModelBWebhook(mockMvc, json, clock) }
    private val night1 = CHECK_IN
    private val night2 = CHECK_IN.plusDays(1)

    private fun reservation(ext: String = "airbnb-r-1"): Reservation = fx.reservations().single { it.externalReservationId == ext }

    private fun ledgerOf(reservationId: String) =
        mongoTemplate.findAll(InventoryLedgerEntry::class.java).filter { it.reservationId == reservationId }

    private fun reviewItems() = mongoTemplate.findAll(ReviewItem::class.java)

    private fun assertCheckerClean() {
        val report = IndependentChecker.run(mongoClient, mongoTemplate)
        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
    }

    /** night2만 매진시킨다: 다른 외부 예약이 night2 한 박을 먼저 확보한다. */
    private fun sellOutNight2() {
        webhook.send(event(ext = "airbnb-blocker", checkIn = night2, checkOut = night2.plusDays(1))).andExpect {
            jsonPath("$.status") { value("CONFIRMED") }
        }
    }

    @Test
    fun `재고가 있으면 외부 확정을 CONFIRMED로 받고 숙박일마다 SECURE로 확정 재고를 올린다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 3)

        webhook.send(event(reportedTotal = 200_000)).andExpect {
            status { isOk() }
            jsonPath("$.result") { value("APPLIED") }
            jsonPath("$.status") { value("CONFIRMED") }
        }

        val r = reservation()
        assertThat(r.status).isEqualTo(ReservationStatus.CONFIRMED)
        assertThat(r.channelModel).isEqualTo(ChannelModel.B)
        assertThat(r.channel).isEqualTo("airbnb")
        assertThat(r.quoteId).isNull()
        assertThat(r.reportedTotal).isEqualTo(200_000)
        assertThat(r.priceSnapshot.total).isEqualTo(200_000) // Fixtures 1박 100,000 × 2
        assertThat(r.nights).containsExactly("2026-12-24", "2026-12-25")
        listOf(night1, night2).forEach { assertThat(fx.day("rt-1", it)).extracting("held", "confirmed", "version").containsExactly(0, 1, 1L) }
        assertThat(ledgerOf(r.reservationId)).hasSize(2).allSatisfy {
            assertThat(it.transition).isEqualTo(LedgerTransition.SECURE)
            assertThat(it.heldDelta).isZero()
            assertThat(it.confirmedDelta).isEqualTo(1)
        }
        assertThat(fx.outbox().filter { it.aggregateType == AggregateType.RESERVATION }.map { it.type }).containsExactly("CONFIRMED")
        assertThat(mongoTemplate.findAll(ExternalReservationState::class.java).single().reservationId).isEqualTo(r.reservationId)
        assertThat(reviewItems()).isEmpty()
        assertCheckerClean()
    }

    @Test
    fun `숙박일 하나라도 확보하지 못하면 PENDING_REVIEW이고 그 예약의 재고와 원장 변화는 0이다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 1)
        sellOutNight2()
        val night1Before = fx.day("rt-1", night1)
        val night2Before = fx.day("rt-1", night2)

        webhook.send(event()).andExpect {
            status { isOk() } // 재고 부족도 200 (D-8)
            jsonPath("$.result") { value("APPLIED") }
            jsonPath("$.status") { value("PENDING_REVIEW") }
        }

        val r = reservation()
        assertThat(r.status).isEqualTo(ReservationStatus.PENDING_REVIEW)
        assertThat(ledgerOf(r.reservationId)).isEmpty()
        // 확보 트랜잭션을 버렸으므로 night1의 확보(+1)도 남지 않는다 (D-3)
        assertThat(fx.day("rt-1", night1)).isEqualTo(night1Before)
        assertThat(fx.day("rt-1", night2)).isEqualTo(night2Before)
        assertThat(reviewItems()).singleElement().satisfies({
            assertThat(it.type).isEqualTo(ReviewType.MODEL_B_CONFLICT)
            assertThat(it.status).isEqualTo(ReviewStatus.OPEN)
            assertThat(it.reservationId).isEqualTo(r.reservationId)
            assertThat(it.detail).contains("2026-12-25").doesNotContain("2026-12-24")
        })
        assertThat(mongoTemplate.findAll(InboundEvent::class.java).filter { it.externalReservationId == "airbnb-r-1" }).singleElement()
            .extracting("status").isEqualTo("PENDING_REVIEW")
        assertCheckerClean()
    }

    @Test
    fun `PENDING_REVIEW 예약은 채널 전달 작업을 만들지 않는다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 1)
        sellOutNight2()
        webhook.send(event())
        val pending = reservation()

        dispatcher.runOnce()

        val reservationJobs = mongoTemplate.findAll(OutboxDelivery::class.java).filter { it.resourceType == ResourceType.RESERVATION }
        assertThat(reservationJobs.map { it.resourceKey }).doesNotContain(pending.reservationId)
        assertThat(reservationJobs.map { it.resourceKey }).contains(reservation("airbnb-blocker").reservationId) // CONFIRMED는 보낸다
    }

    @Test
    fun `외부 취소는 CONFIRMED 예약의 재고를 한 번만 돌려준다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 3)
        webhook.send(event())
        val cancel = event(version = 2, status = ExternalStatus.CANCELLED)

        webhook.send(cancel).andExpect { jsonPath("$.status") { value("CANCELLED") } }
        webhook.send(cancel).andExpect { jsonPath("$.result") { value("DUPLICATE") } }
        webhook.send(event(version = 3, status = ExternalStatus.CANCELLED)).andExpect {
            jsonPath("$.result") { value("APPLIED") }
            jsonPath("$.status") { value("CANCELLED") }
        }

        val r = reservation()
        assertThat(r.status).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(ledgerOf(r.reservationId).groupingBy { it.transition }.eachCount())
            .containsExactlyInAnyOrderEntriesOf(mapOf(LedgerTransition.SECURE to 2, LedgerTransition.CANCEL to 2))
        listOf(night1, night2).forEach { assertThat(fx.day("rt-1", it)).extracting("held", "confirmed").containsExactly(0, 0) }
        assertCheckerClean()
    }

    @Test
    fun `PENDING_REVIEW 예약에 외부 취소가 오면 재고 변화 없이 CANCELLED이고 리뷰 항목이 저절로 닫힌다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 1)
        sellOutNight2()
        webhook.send(event())
        val before = listOf(fx.day("rt-1", night1), fx.day("rt-1", night2))

        webhook.send(event(version = 2, status = ExternalStatus.CANCELLED)).andExpect { jsonPath("$.status") { value("CANCELLED") } }

        val r = reservation()
        assertThat(r.status).isEqualTo(ReservationStatus.CANCELLED)
        assertThat(ledgerOf(r.reservationId)).isEmpty()
        assertThat(listOf(fx.day("rt-1", night1), fx.day("rt-1", night2))).isEqualTo(before)
        assertThat(reviewItems()).singleElement().satisfies({
            assertThat(it.status).isEqualTo(ReviewStatus.RESOLVED)
            assertThat(it.resolution).isEqualTo(ReviewResolution.EXTERNALLY_CANCELLED)
        })
        assertCheckerClean()
    }

    @Test
    fun `PENDING_REVIEW 예약에 더 높은 버전의 외부 확정이 와도 재고가 풀렸든 아니든 자동으로 확보하지 않는다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 1)
        sellOutNight2()
        webhook.send(event())
        // 막던 예약이 취소돼 재고가 풀렸다
        webhook.send(event(ext = "airbnb-blocker", version = 2, status = ExternalStatus.CANCELLED, checkIn = night2, checkOut = night2.plusDays(1)))

        webhook.send(event(version = 2)).andExpect {
            jsonPath("$.result") { value("APPLIED") }
            jsonPath("$.status") { value("PENDING_REVIEW") }
        }

        val r = reservation()
        assertThat(r.status).isEqualTo(ReservationStatus.PENDING_REVIEW)
        assertThat(r.version).isEqualTo(1)
        assertThat(ledgerOf(r.reservationId)).isEmpty()
        assertThat(mongoTemplate.findAll(ExternalReservationState::class.java).single { it.externalReservationId == "airbnb-r-1" }.lastExternalVersion).isEqualTo(2)
        assertCheckerClean()
    }

    @Test
    fun `같은 외부 예약이 다른 숙박 내용으로 다시 확정되면 422이고 아무것도 바꾸지 않는다`() {
        fx.room("rt-1", CHECK_IN, days = 3, total = 3)
        webhook.send(event())

        webhook.send(event(version = 2, checkOut = CHECK_IN.plusDays(3))).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("STAY_CHANGE_NOT_SUPPORTED") }
        }

        assertThat(reservation().nights).hasSize(2)
        assertThat(mongoTemplate.findAll(ExternalReservationState::class.java).single().lastExternalVersion).isEqualTo(1)
    }

    @Test
    fun `공개 취소 API로는 모델 B 예약을 취소할 수 없다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 3)
        webhook.send(event())
        val r = reservation()

        mockMvc.request(HttpMethod.POST, "/reservations/${r.reservationId}/cancel").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("CHANNEL_MODEL_MISMATCH") }
        }

        assertThat(reservation().status).isEqualTo(ReservationStatus.CONFIRMED)
        listOf(night1, night2).forEach { assertThat(fx.day("rt-1", it).confirmed).isEqualTo(1) }
        assertCheckerClean()
    }

    @Test
    fun `외부 취소로 끝난 예약에 더 높은 버전의 재확정이 오면 422이고 외부 상태도 바꾸지 않는다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 3)
        webhook.send(event())
        webhook.send(event(version = 2, status = ExternalStatus.CANCELLED))

        webhook.send(event(version = 3)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("EXTERNAL_REOPEN_NOT_SUPPORTED") }
        }

        assertThat(reservation().status).isEqualTo(ReservationStatus.CANCELLED)
        val state = mongoTemplate.findAll(ExternalReservationState::class.java).single()
        assertThat(state.lastExternalVersion).isEqualTo(2)
        assertThat(state.lastExternalStatus).isEqualTo(ExternalStatus.CANCELLED)
        assertCheckerClean()
    }

    @Test
    fun `외부 취소되면 같은 예약의 가격 불일치 항목도 함께 닫힌다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 3)
        webhook.send(event(reportedTotal = 1))

        webhook.send(event(version = 2, status = ExternalStatus.CANCELLED))

        assertThat(reviewItems()).singleElement().satisfies({
            assertThat(it.type).isEqualTo(ReviewType.PRICE_MISMATCH)
            assertThat(it.status).isEqualTo(ReviewStatus.RESOLVED)
            assertThat(it.resolution).isEqualTo(ReviewResolution.EXTERNALLY_CANCELLED)
        })
    }

    @Test
    fun `모델 B 채널은 HOLD·확정·취소 API를 쓸 수 없다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 3)
        val quoteId = fx.quote("rt-1", night1, night1.plusDays(2)).quoteId
        fun signed(path: String, body: String) = mockMvc.request(HttpMethod.POST, path) {
            contentType = MediaType.APPLICATION_JSON
            content = body
            header(ChannelSignature.HEADER, ChannelSignature.sign("dev-only-airbnb-secret", "POST", path, body, clock.instant().epochSecond))
        }

        signed(ChannelApiPaths.holds("airbnb"), """{"externalReservationId":"airbnb-a-1","quoteId":"$quoteId"}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("CHANNEL_MODEL_MISMATCH") }
        }
        signed("/channel-api/airbnb/reservations/airbnb-a-1/confirm", "").andExpect { jsonPath("$.code") { value("CHANNEL_MODEL_MISMATCH") } }
        signed("/channel-api/airbnb/reservations/airbnb-a-1/cancel", "").andExpect { jsonPath("$.code") { value("CHANNEL_MODEL_MISMATCH") } }

        assertThat(fx.reservations()).isEmpty()
        // 모델 A 채널은 그대로 HOLD를 쓴다
        val naverPath = ChannelApiPaths.holds("naver")
        val naverBody = """{"externalReservationId":"naver-1","quoteId":"$quoteId"}"""
        mockMvc.request(HttpMethod.POST, naverPath) {
            contentType = MediaType.APPLICATION_JSON
            content = naverBody
            header(ChannelSignature.HEADER, ChannelSignature.sign("dev-only-naver-secret", "POST", naverPath, naverBody, clock.instant().epochSecond))
        }.andExpect { status { isCreated() } }
    }
}
