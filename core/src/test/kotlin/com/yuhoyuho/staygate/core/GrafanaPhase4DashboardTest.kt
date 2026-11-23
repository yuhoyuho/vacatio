package com.yuhoyuho.staygate.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.File

/**
 * Phase 4 대시보드(객실 배정·도어락 전달·회수 확인·대사)가 앱이 실제로 내보내는 지표 이름만 쓰는지 확인한다.
 * 이름 목록은 DoorlockMetricsTest가 실제 Prometheus 출력으로 확인한 것과 같다.
 */
class GrafanaPhase4DashboardTest {

    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "infra").isDirectory }

    @Suppress("UNCHECKED_CAST")
    private val dashboard: Map<String, Any?> = JsonMapper.builder().build()
        .readValue(File(root, "infra/grafana/provisioning/dashboards/staygate-phase4.json"), Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private val panels: List<Map<String, Any?>> = dashboard["panels"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private val exprs: List<String> = panels.flatMap { panel ->
        (panel["targets"] as? List<Map<String, Any?>>).orEmpty().map { it["expr"] as String }
    }

    private val exported = setOf(
        "staygate_room_assignment_total",
        "staygate_delivery_propagation_seconds_bucket",
        "staygate_delivery_propagation_seconds_count",
        "staygate_delivery_attempts_total",
        "staygate_delivery_pending",
        "staygate_delivery_dlq",
        "staygate_doorlock_issue_confirmation_seconds_bucket",
        "staygate_doorlock_revoke_confirmation_seconds_bucket",
        "staygate_doorlock_revoke_unconfirmed",
        "staygate_reconciliation_mismatches",
        "staygate_review_open",
        "doorlocksim_faults_total",
    )

    @Test
    fun `대시보드 쿼리는 앱이 내보내는 지표 이름만 쓴다`() {
        val used = exprs.flatMap { expr -> Regex("""\b((staygate|doorlocksim)_[a-z_0-9]+)\b""").findAll(expr).map { it.value }.toList() }.toSet()

        assertThat(dashboard["uid"]).isEqualTo("staygate-phase4")
        assertThat(used).isNotEmpty().isSubsetOf(exported)
    }

    @Test
    fun `5분 내 반영 비율·회수 확인 지연·미확인 회수·도어락 대사 패널이 있다`() {
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_delivery_propagation_seconds_bucket").contains("le=\"300.0\"").contains("destination=\"doorlock\"") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("histogram_quantile(0.95").contains("staygate_doorlock_revoke_confirmation_seconds_bucket") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_doorlock_revoke_unconfirmed") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_reconciliation_mismatches").contains("channel=\"doorlock\"") }
    }

    @Test
    fun `대시보드는 provisioning 데이터 소스 uid를 쓴다`() {
        assertThat(panels.mapNotNull { (it["datasource"] as? Map<*, *>)?.get("uid") as? String }.toSet()).containsOnly("prometheus")
    }
}
