package com.yuhoyuho.staygate.core.pricing

import com.yuhoyuho.staygate.core.inventory.InventoryDay
import com.yuhoyuho.staygate.core.quote.RateOperations
import com.yuhoyuho.staygate.core.quote.RateSource
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.LocalDate

/**
 * Phase 5 지표: 배치 실행(일시적 실패 → 자동 재시작 포함)과 운영자 변경을 한 번 돌린 뒤 Prometheus 출력에 이름·태그가 있는지 본다.
 * Grafana Phase 5 대시보드(GrafanaPhase5DashboardTest)는 이 이름만 쓴다.
 */
@IntegrationTest
@AutoConfigureMockMvc
@AutoConfigureMetrics
class PricingMetricsTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val runner: PricingRunner,
    @Autowired private val faults: PricingFaults,
    @Autowired private val rates: RateOperations,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private fun scrape(): String = mockMvc.get("/actuator/prometheus").andReturn().response.contentAsString

    @AfterEach
    fun 장애_주입_해제() = faults.arm(0)

    @Test
    fun `충돌·재시작 지표는 일이 생기기 전에도 0으로 나온다`() {
        val metrics = scrape()

        assertThat(metrics).contains("staygate_rates_version_conflicts_total")
        assertThat(metrics).contains("staygate_pricing_auto_restarts_total")
    }

    @Test
    fun `배치 실행·자동 재시작·요금 버전 생성 지표를 상태와 출처 태그로 내보낸다`() {
        val date = LocalDate.of(2026, 12, 24)
        fx.room("rt", date, days = 3, total = 10)
        mongoTemplate.updateMulti(Query(), Update().set("confirmed", 9), InventoryDay::class.java)
        rates.append("rt", date, 120_000, RateSource.MANUAL)
        faults.armTransient(2)

        runner.run(date, trigger = "m1", horizonDays = 3)

        val metrics = scrape()
        assertThat(metrics).containsPattern("""staygate_pricing_runs_total\{[^}]*status="completed"[^}]*} 1\.0""")
        assertThat(metrics).containsPattern("""staygate_pricing_auto_restarts_total\{[^}]*} 1\.0""")
        assertThat(metrics).containsPattern("""staygate_rates_versions_appended_total\{[^}]*source="manual"[^}]*} 1\.0""")
        // 첫 실행의 청크는 2건째에서 롤백됐다 → 롤백된 추가는 세지 않고 커밋된 3건만 센다
        assertThat(metrics).containsPattern("""staygate_rates_versions_appended_total\{[^}]*source="batch"[^}]*} 3\.0""")
    }
}
