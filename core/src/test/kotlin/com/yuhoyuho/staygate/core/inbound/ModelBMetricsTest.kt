package com.yuhoyuho.staygate.core.inbound

import com.yuhoyuho.staygate.core.review.ReviewItem
import com.yuhoyuho.staygate.core.review.ReviewType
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
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.json.JsonMapper

/**
 * Phase 3 지표 (구현 명세 10절 P9): 모델 B 흐름을 한 번 돌린 뒤 Prometheus 출력에 이름·태그가 그대로 있는지 본다.
 * Grafana Phase 3 대시보드(GrafanaPhase3DashboardTest)는 이 이름만 쓴다.
 */
@IntegrationTest
@ModelBChannels
@AutoConfigureMockMvc
@AutoConfigureMetrics
class ModelBMetricsTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired json: JsonMapper,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val webhook by lazy { ModelBWebhook(mockMvc, json, clock) }

    private fun scrape(): String = mockMvc.get("/actuator/prometheus").andReturn().response.contentAsString

    @Test
    fun `모델 B 수신·탐지·리뷰 큐·운영자 처리 지표를 채널·결과 태그와 함께 내보낸다`() {
        fx.room("rt-1", CHECK_IN, days = 1, total = 1)
        val oneNight = CHECK_IN.plusDays(1)
        webhook.send(event(ext = "airbnb-ok", checkOut = oneNight))
        webhook.send(event(ext = "airbnb-conflict", checkOut = oneNight, reportedTotal = 1)) // 매진 + 가격 불일치
        webhook.send(event(ext = "airbnb-conflict", checkOut = oneNight, reportedTotal = 1)) // 같은 eventId 재수신
        webhook.send(event(ext = "airbnb-gone", version = 2, status = com.yuhoyuho.staygate.contracts.channel.ExternalStatus.CANCELLED, checkOut = oneNight))
        webhook.send(event(ext = "airbnb-gone", version = 1, checkOut = oneNight)) // 순서 역전 → STALE
        val conflict = mongoTemplate.findAll(ReviewItem::class.java).single { it.type == ReviewType.MODEL_B_CONFLICT }
        AdminApi(mockMvc).post("/admin/review-queue/${conflict.id}/reject").andExpect { status { isOk() } }

        val metrics = scrape()

        listOf("applied", "conflict", "duplicate", "stale").forEach { result ->
            assertThat(metrics).`as`(result).containsPattern("""staygate_inbound_events_total\{[^}]*channel="airbnb"[^}]*result="$result"""")
        }
        assertThat(metrics).containsPattern("""staygate_modelb_detection_seconds_bucket\{[^}]*channel="airbnb"""")
        assertThat(metrics).contains("staygate_modelb_processing_seconds_count")
        assertThat(metrics).containsPattern("""staygate_modelb_price_mismatch_total\{[^}]*channel="airbnb"""")
        assertThat(metrics).containsPattern("""staygate_review_open\{[^}]*type="PRICE_MISMATCH"[^}]*} 1\.0""")
        assertThat(metrics).containsPattern("""staygate_review_open\{[^}]*type="MODEL_B_CONFLICT"[^}]*} 0\.0""")
        assertThat(metrics).containsPattern("""staygate_review_resolved_total\{[^}]*resolution="REJECTED"[^}]*type="MODEL_B_CONFLICT"""")
        assertThat(metrics).containsPattern("""staygate_admin_actions_total\{[^}]*action="review_reject"[^}]*outcome="ok"""")
    }
}
