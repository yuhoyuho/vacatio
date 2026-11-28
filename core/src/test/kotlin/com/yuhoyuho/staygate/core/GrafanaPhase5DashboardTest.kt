package com.yuhoyuho.staygate.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.File

/**
 * Phase 5 대시보드(가격 배치 실행·자동 재시작·요금 버전 추가·충돌)가 앱이 실제로 내보내는 지표 이름만 쓰는지 확인한다.
 * 이름 목록은 PricingMetricsTest가 실제 Prometheus 출력으로 확인한 것과 같다.
 */
class GrafanaPhase5DashboardTest {

    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "infra").isDirectory }

    @Suppress("UNCHECKED_CAST")
    private val dashboard: Map<String, Any?> = JsonMapper.builder().build()
        .readValue(File(root, "infra/grafana/provisioning/dashboards/staygate-phase5.json"), Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private val panels: List<Map<String, Any?>> = dashboard["panels"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private val exprs: List<String> = panels.flatMap { panel ->
        (panel["targets"] as? List<Map<String, Any?>>).orEmpty().map { it["expr"] as String }
    }

    private val exported = setOf(
        "staygate_pricing_runs_total",
        "staygate_pricing_auto_restarts_total",
        "staygate_rates_versions_appended_total",
        "staygate_rates_version_conflicts_total",
    )

    @Test
    fun `대시보드 쿼리는 앱이 내보내는 지표 이름만 쓴다`() {
        val used = exprs.flatMap { expr -> Regex("""\b(staygate_[a-z_0-9]+)\b""").findAll(expr).map { it.value }.toList() }.toSet()

        assertThat(dashboard["uid"]).isEqualTo("staygate-phase5")
        assertThat(used).isNotEmpty().isSubsetOf(exported)
    }

    @Test
    fun `배치 실행 상태·자동 재시작·출처별 요금 버전·버전 충돌 패널이 있다`() {
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_pricing_runs_total").contains("by (status)") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_pricing_auto_restarts_total") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_rates_versions_appended_total").contains("by (source)") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_rates_version_conflicts_total") }
    }

    @Test
    fun `대시보드는 provisioning 데이터 소스 uid를 쓴다`() {
        assertThat(panels.mapNotNull { (it["datasource"] as? Map<*, *>)?.get("uid") as? String }.toSet()).containsOnly("prometheus")
    }
}
