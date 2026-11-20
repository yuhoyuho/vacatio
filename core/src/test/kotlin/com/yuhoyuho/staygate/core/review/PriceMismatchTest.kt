package com.yuhoyuho.staygate.core.review

import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.support.AdminApi
import com.yuhoyuho.staygate.core.support.Fixtures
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
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper

/**
 * 가격 불일치 (PLAN 5.6, 구현 명세 4.6): 채널이 받은 금액(reportedTotal)과 수신 시점 중앙 가격 합계가 다르면 표시하고 검토 항목을 만든다.
 * 자동 보정은 하지 않고, 재고 확보 결과(CONFIRMED·PENDING_REVIEW)와도 독립이다.
 */
@IntegrationTest
@ModelBChannels
@AutoConfigureMockMvc
class PriceMismatchTest(
    @Autowired mockMvc: MockMvc,
    @Autowired json: JsonMapper,
    @Autowired private val fx: Fixtures,
    @Autowired private val inventory: InventoryOperations,
) : IntegrationTestBase() {

    private val webhook by lazy { ModelBWebhook(mockMvc, json, clock) }
    private val admin by lazy { AdminApi(mockMvc) }

    private fun reservation(ext: String = "airbnb-r-1"): Reservation = fx.reservations().single { it.externalReservationId == ext }

    private fun items(type: ReviewType) = mongoTemplate.findAll(ReviewItem::class.java).filter { it.type == type }

    @Test
    fun `채널 금액이 중앙 가격 합계와 같으면 불일치가 아니다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 3, price = 100_000)

        webhook.send(event(reportedTotal = 200_000))

        assertThat(reservation().priceMismatch).isFalse()
        assertThat(items(ReviewType.PRICE_MISMATCH)).isEmpty()
    }

    @Test
    fun `채널 금액이 다르면 불일치로 표시하고 검토 항목을 만들지만 예약은 그대로 확정한다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 3, price = 100_000)

        webhook.send(event(reportedTotal = 180_000)).andExpect { jsonPath("$.status") { value("CONFIRMED") } }

        val r = reservation()
        assertThat(r.status).isEqualTo(ReservationStatus.CONFIRMED)
        assertThat(r.priceMismatch).isTrue()
        assertThat(r.reportedTotal).isEqualTo(180_000)
        assertThat(r.priceSnapshot.total).isEqualTo(200_000) // 자동 보정 없음
        assertThat(items(ReviewType.PRICE_MISMATCH)).singleElement().satisfies({
            assertThat(it.status).isEqualTo(ReviewStatus.OPEN)
            assertThat(it.reservationId).isEqualTo(r.reservationId)
            assertThat(it.detail).contains("180000").contains("200000")
        })
    }

    @Test
    fun `요금이 없는 숙박일이 있으면 불일치로 본다`() {
        inventory.seed("p1", "rt-1", listOf(CHECK_IN, CHECK_IN.plusDays(1)), 3) // 요금은 등록하지 않는다

        webhook.send(event(reportedTotal = 200_000)).andExpect { jsonPath("$.status") { value("CONFIRMED") } }

        assertThat(reservation().priceMismatch).isTrue()
        assertThat(items(ReviewType.PRICE_MISMATCH).single().detail).contains("요금 없음").contains("2026-12-24").contains("2026-12-25")
    }

    @Test
    fun `확보 실패와 가격 불일치가 함께면 검토 항목이 종류별로 하나씩 생긴다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 1, price = 100_000)
        webhook.send(event(ext = "airbnb-blocker", checkIn = CHECK_IN.plusDays(1), checkOut = CHECK_IN.plusDays(2), reportedTotal = 100_000))

        webhook.send(event(reportedTotal = 1)).andExpect { jsonPath("$.status") { value("PENDING_REVIEW") } }

        val id = reservation().reservationId
        assertThat(mongoTemplate.findAll(ReviewItem::class.java).filter { it.reservationId == id }.map { it.type })
            .containsExactlyInAnyOrder(ReviewType.MODEL_B_CONFLICT, ReviewType.PRICE_MISMATCH)
    }

    @Test
    fun `가격 불일치를 확인하면 항목만 닫히고 예약은 바뀌지 않는다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 3, price = 100_000)
        webhook.send(event(reportedTotal = 1))
        val before = reservation()
        val item = items(ReviewType.PRICE_MISMATCH).single()

        admin.post("/admin/review-queue/${item.id}/acknowledge").andExpect {
            status { isOk() }
            jsonPath("$.item.resolution") { value("ACKNOWLEDGED") }
        }

        assertThat(reservation()).isEqualTo(before)
        assertThat(items(ReviewType.PRICE_MISMATCH).single().status).isEqualTo(ReviewStatus.RESOLVED)
        admin.post("/admin/review-queue/${item.id}/accept").andExpect { jsonPath("$.code") { value("REVIEW_TYPE_MISMATCH") } }
    }
}
