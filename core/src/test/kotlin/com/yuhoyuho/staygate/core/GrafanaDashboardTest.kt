package com.yuhoyuho.staygate.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.io.File

/**
 * Grafana 대시보드가 앱이 실제로 내보내는 지표 이름만 쓰는지 확인한다.
 * 지표 이름을 바꾸고 대시보드를 안 고치면 패널이 조용히 빈 그래프가 되므로 테스트로 막는다.
 */
class GrafanaDashboardTest {

    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "infra").isDirectory }

    @Suppress("UNCHECKED_CAST")
    private val panels: List<Map<String, Any?>> = (
        JsonMapper.builder().build()
            .readValue(File(root, "infra/grafana/provisioning/dashboards/staygate-phase1.json"), Map::class.java) as Map<String, Any?>
        )["panels"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private val exprs: List<String> = panels.flatMap { panel ->
        (panel["targets"] as? List<Map<String, Any?>>).orEmpty().map { it["expr"] as String }
    }

    /** Micrometer → Prometheus 이름 (카운터는 _total). 앱 코드의 지표 이름과 같아야 한다. */
    private val exported = setOf(
        "staygate_hold_requests_total",
        "staygate_tx_retries_total",
        "staygate_tx_retry_exhausted_total",
        "staygate_reservation_transitions_total",
        "staygate_hold_expired_total",
        "staygate_idempotency_cache_total",
        "staygate_invariant_violations_total",
        "http_server_requests_seconds_bucket",
        "http_server_requests_seconds_count",
    )

    @Test
    fun `대시보드 쿼리는 앱이 내보내는 지표 이름만 쓴다`() {
        val used = exprs.flatMap { expr ->
            Regex("""\b(staygate_[a-z_]+|http_server_requests_seconds_[a-z]+)\b""").findAll(expr).map { it.value }.toList()
        }.toSet()

        assertThat(exprs).isNotEmpty()
        assertThat(used).isNotEmpty().isSubsetOf(exported)
    }

    @Test
    fun `매진과 재시도 소진을 따로 보는 패널이 있다`() {
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_hold_requests_total").contains("outcome") }
        assertThat(exprs).anySatisfy { assertThat(it).contains("staygate_tx_retry_exhausted_total") }
    }

    @Test
    fun `대시보드는 provisioning 데이터 소스 uid를 쓴다`() {
        val uids = panels.mapNotNull { (it["datasource"] as? Map<*, *>)?.get("uid") as? String }.toSet()

        assertThat(uids).containsOnly("prometheus")
    }
}
