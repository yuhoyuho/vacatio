package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.support.AdminApi
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import com.yuhoyuho.staygate.core.support.ModelBChannels
import com.yuhoyuho.staygate.core.support.ModelBEvents.CHECK_IN
import com.yuhoyuho.staygate.core.support.ModelBEvents.event
import com.yuhoyuho.staygate.core.support.ModelBWebhook
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/**
 * 예약 타임라인 (PLAN 5.8, ADR 0012-9): 상태 전이(Outbox)·재고 원장·전달 작업·외부 상태·인바운드 이벤트·리뷰 항목을 시간순으로 모은다.
 * 새 이력 컬렉션 없이 기존 기록만 쓴다.
 */
@IntegrationTest
@ModelBChannels
@AutoConfigureMockMvc
class TimelineTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val json: JsonMapper,
    @Autowired private val fx: Fixtures,
    @Autowired private val holds: HoldService,
    @Autowired private val transitions: TransitionService,
    @Autowired private val dispatcher: OutboxDispatcher,
) : IntegrationTestBase() {

    private val admin by lazy { AdminApi(mockMvc) }
    private val webhook by lazy { ModelBWebhook(mockMvc, json, clock) }

    private fun timeline(id: String): JsonNode = json.readTree(admin.get("/admin/reservations/$id/timeline").andReturn().response.contentAsString)

    private fun JsonNode.kinds(): List<String> = get("entries").toList().map { it.get("kind").asString() }

    @Test
    fun `모델 A 예약은 상태 전이와 재고 원장이 시간순으로 나온다`() {
        fx.room("rt-1", CHECK_IN, days = 1, total = 3)
        val id = holds.hold(HoldCommand("c1", "k-1", fx.quote("rt-1", CHECK_IN, CHECK_IN.plusDays(1)).quoteId)).body.reservationId
        clock.advance(Duration.ofSeconds(5))
        transitions.confirm(id)
        clock.advance(Duration.ofSeconds(5))
        transitions.cancel(id)

        val t = timeline(id)

        assertThat(t.get("reservation").get("status").asString()).isEqualTo("CANCELLED")
        val entries: List<JsonNode> = t.get("entries").toList()
        val stateAndStock = entries.map { it.get("kind").asString() to it.get("detail").asString() }
            .filter { it.first in setOf("STATUS", "INVENTORY") }
            .map { "${it.first}:${it.second.substringBefore(' ')}" }
        assertThat(stateAndStock)
            .containsExactly("STATUS:HOLD", "INVENTORY:HOLD", "STATUS:CONFIRMED", "INVENTORY:CONFIRM", "STATUS:CANCELLED", "INVENTORY:CANCEL")
        val times: List<String> = entries.map { it.get("at").asString() }
        assertThat(times).isEqualTo(times.sorted())
    }

    @Test
    fun `모델 B 예약은 받은 이벤트·외부 상태·리뷰 항목·전달 작업까지 함께 나온다`() {
        fx.room("rt-1", CHECK_IN, days = 2, total = 1)
        webhook.send(event(ext = "airbnb-blocker", checkIn = CHECK_IN.plusDays(1), checkOut = CHECK_IN.plusDays(2)))
        webhook.send(event())
        val pending = fx.reservations().single { it.externalReservationId == "airbnb-r-1" }
        val itemId = mongoTemplate.findAll(com.yuhoyuho.staygate.core.review.ReviewItem::class.java).single().id
        clock.advance(Duration.ofSeconds(5))
        admin.post("/admin/review-queue/$itemId/reject").andExpect { status { isOk() } }
        dispatcher.runOnce()
        clock.advance(Duration.ofSeconds(5))
        webhook.send(event(version = 2, status = ExternalStatus.CANCELLED))

        val t = timeline(pending.reservationId)

        assertThat(t.get("reservation").get("status").asString()).isEqualTo("REJECTED")
        assertThat(t.kinds()).contains("INBOUND", "STATUS", "REVIEW_OPENED", "REVIEW_RESOLVED", "EXTERNAL_STATE", "DELIVERY")
        assertThat(t.kinds()).doesNotContain("INVENTORY") // 모델 B 보류·거절은 재고를 건드리지 않는다
        val statuses = t.get("entries").toList().filter { it.get("kind").asString() == "STATUS" }.map { it.get("detail").asString().substringBefore(' ') }
        assertThat(statuses).containsExactly("PENDING_REVIEW", "REJECTING", "REJECTED")
        val inbound = t.get("entries").toList().filter { it.get("kind").asString() == "INBOUND" }.map { it.get("detail").asString() }
        assertThat(inbound).hasSize(2).anySatisfy { assertThat(it).contains("CONFIRMED").contains("v1") }
            .anySatisfy { assertThat(it).contains("CANCELLED").contains("v2") }
        val times: List<String> = t.get("entries").toList().map { it.get("at").asString() }
        assertThat(times).isEqualTo(times.sorted())
    }
}
