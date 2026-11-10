package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.LocalDate

/**
 * PLAN 5.1: 매진(409)과 충돌 재시도 소진(503)은 지표로도 구분한다.
 * HOLD 결과마다 staygate.hold.requests{outcome}가 하나씩 올라가야 Grafana에서 실패 원인을 나눠 볼 수 있다.
 */
@IntegrationTest
class HoldMetricsTest(
    @Autowired private val holds: HoldService,
    @Autowired private val inventory: InventoryOperations,
    @Autowired private val meterRegistry: MeterRegistry,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val day = LocalDate.of(2026, 12, 24)

    private fun count(outcome: String) = meterRegistry.find("staygate.hold.requests").tag("outcome", outcome).counter()?.count() ?: 0.0

    private fun hold(key: String, quoteId: String) = runCatching { holds.hold(HoldCommand("c1", key, quoteId)) }

    @Test
    fun `HOLD 결과마다 outcome 태그로 한 번씩 센다`() {
        fx.room("deluxe", day, days = 1, total = 1)
        val quoteId = fx.quote("deluxe", day, day.plusDays(1)).quoteId
        val otherQuoteId = fx.quote("deluxe", day, day.plusDays(1)).quoteId
        val before = listOf("created", "replayed", "sold_out", "key_reused", "quote_not_found", "quote_expired")
            .associateWith(::count)

        hold("m1", quoteId) // created
        hold("m1", quoteId) // replayed
        hold("m1", otherQuoteId) // key_reused
        hold("m2", quoteId) // sold_out (재고 1)
        hold("m3", "no-such-quote") // quote_not_found
        clock.advance(Duration.ofMinutes(15))
        hold("m4", quoteId) // quote_expired

        listOf("created", "replayed", "sold_out", "key_reused", "quote_not_found", "quote_expired").forEach { outcome ->
            assertThat(count(outcome) - before.getValue(outcome)).`as`(outcome).isEqualTo(1.0)
        }
    }
}
