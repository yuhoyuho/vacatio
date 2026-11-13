package com.yuhoyuho.staygate.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.File

/**
 * Phase 2 대시보드(전파·전달·대사)가 앱이 실제로 내보내는 지표 이름만 쓰는지 확인한다 (구현 명세 10절).
 * 이름이 어긋나면 패널이 조용히 빈 그래프가 되므로 테스트로 막는다 (Phase 1 GrafanaDashboardTest와 같은 방식).
 */
class GrafanaPhase2DashboardTest {

    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "infra").isDirectory }

    @Suppress("UNCHECKED_CAST")
    private val panels: List<Map<String, Any?>> = (
        JsonMapper.builder().build()
            .readValue(File(root, "infra/grafana/provisioning/dashboards/staygate-phase2.json"), Map::class.java) as Map<String, Any?>
        )["panels"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private val exprs: List<String> = panels.flatMap { panel ->
        (panel["targets"] as? List<Map<String, Any?>>).orEmpty().map { it["expr"] as String }
    }

    /** Micrometer → Prometheus 이름 (카운터 _total, 타이머 _seconds_*). core·시뮬레이터 코드의 지표 이름과 같아야 한다. */
    private val exported = setOf(
        "staygate_outbox_dispatched_total",
        "staygate_outbox_undispatched",
        "staygate_delivery_attempts_total",
        "staygate_delivery_propagation_seconds_bucket",
        "staygate_delivery_propagation_seconds_count",
        "staygate_delivery_pending",
        "staygate_delivery_dlq",
        "staygate_reconciliation_mismatches",
        "staygate_reconciliation_reopened_total",
        "staygate_reconciliation_errors_total",
        "staygate_channel_requests_total",
        "channelsim_faults_total",
        "channelsim_bookings_total",
        "channelsim_booking_anomalies_total",
    )

    @Test
    fun `대시보드 쿼리는 앱이 내보내는 지표 이름만 쓴다`() {
        val used = exprs.flatMap { expr ->
            Regex("""\b((staygate|channelsim)_[a-z_]+)\b""").findAll(expr).map { it.value }.toList()
        }.toSet()

        assertThat(exprs).isNotEmpty()
        assertThat(used).isNotEmpty().isSubsetOf(exported)
    }

    @Test
    fun `채널별 전파 지연 p95 패널이 있다`() {
        // PLAN 6절: 정상 시 outbox 전파 지연 p95 < 2초, 한 채널 장애 중에도 다른 채널 영향 없음 → 채널별로 본다
        assertThat(exprs).anySatisfy {
            assertThat(it).contains("histogram_quantile(0.95").contains("staygate_delivery_propagation_seconds_bucket").contains("destination")
        }
    }

    @Test
    fun `대기 작업·DLQ·대사 불일치를 보는 패널이 있다`() {
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_delivery_pending") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_delivery_dlq") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_reconciliation_mismatches") }
    }

    @Test
    fun `대시보드는 provisioning 데이터 소스 uid를 쓴다`() {
        val uids = panels.mapNotNull { (it["datasource"] as? Map<*, *>)?.get("uid") as? String }.toSet()

        assertThat(uids).containsOnly("prometheus")
    }
}
