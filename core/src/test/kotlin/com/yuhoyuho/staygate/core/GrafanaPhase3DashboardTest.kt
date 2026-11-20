package com.yuhoyuho.staygate.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.File

/**
 * Phase 3 대시보드(모델 B·리뷰 큐·운영자 처리)가 앱이 실제로 내보내는 지표 이름만 쓰는지 확인한다.
 * 이름 목록은 ModelBMetricsTest가 실제 Prometheus 출력으로 확인한 것과 같다.
 */
class GrafanaPhase3DashboardTest {

    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "infra").isDirectory }

    @Suppress("UNCHECKED_CAST")
    private val dashboard: Map<String, Any?> = JsonMapper.builder().build()
        .readValue(File(root, "infra/grafana/provisioning/dashboards/staygate-phase3.json"), Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private val panels: List<Map<String, Any?>> = dashboard["panels"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private val exprs: List<String> = panels.flatMap { panel ->
        (panel["targets"] as? List<Map<String, Any?>>).orEmpty().map { it["expr"] as String }
    }

    private val exported = setOf(
        "staygate_inbound_events_total",
        "staygate_modelb_detection_seconds_bucket",
        "staygate_modelb_detection_seconds_count",
        "staygate_modelb_processing_seconds_bucket",
        "staygate_modelb_price_mismatch_total",
        "staygate_review_open",
        "staygate_review_resolved_total",
        "staygate_admin_actions_total",
        "staygate_reservation_transitions_total",
        "channelsim_modelb_sold_total",
    )

    @Test
    fun `대시보드 쿼리는 앱이 내보내는 지표 이름만 쓴다`() {
        val used = exprs.flatMap { expr -> Regex("""\b((staygate|channelsim)_[a-z_]+)\b""").findAll(expr).map { it.value }.toList() }.toSet()

        assertThat(dashboard["uid"]).isEqualTo("staygate-phase3")
        assertThat(used).isNotEmpty().isSubsetOf(exported)
    }

    @Test
    fun `탐지 지연 p95·리뷰 큐 크기·인바운드 결과 패널이 있다`() {
        assertThat(exprs).anySatisfy { assertThat(it).contains("histogram_quantile(0.95").contains("staygate_modelb_detection_seconds_bucket") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_review_open") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_inbound_events_total").contains("result") }
    }

    @Test
    fun `대시보드는 provisioning 데이터 소스 uid를 쓴다`() {
        assertThat(panels.mapNotNull { (it["datasource"] as? Map<*, *>)?.get("uid") as? String }.toSet()).containsOnly("prometheus")
    }
}
