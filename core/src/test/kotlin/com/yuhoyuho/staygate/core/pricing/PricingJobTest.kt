package com.yuhoyuho.staygate.core.pricing

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.inventory.InventoryDay
import com.yuhoyuho.staygate.core.quote.RateOperations
import com.yuhoyuho.staygate.core.quote.RateSource
import com.yuhoyuho.staygate.core.quote.RateVersion
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import java.time.LocalDate

/**
 * 점유율 가격 배치 (ADR 0014 P-3·P-4·P-7): 목표 가격이 현재 가격과 다른 날짜에만 BATCH 버전을 하나 만든다.
 * 같은 실행 키(runDate#trigger)는 다시 실행되지 않는다.
 */
@IntegrationTest
class PricingJobTest(
    @Autowired private val runner: PricingRunner,
    @Autowired private val rates: RateOperations,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val runDate = LocalDate.of(2026, 12, 24)

    /** 재고 카운터만 직접 바꾼다 (가격 판단의 입력만 필요한 테스트). */
    private fun sell(roomTypeId: String, date: LocalDate, held: Int, confirmed: Int) {
        mongoTemplate.updateFirst(
            Query(Criteria.where("roomTypeId").`is`(roomTypeId).and("date").`is`(date.toString())),
            Update().set("held", held).set("confirmed", confirmed),
            InventoryDay::class.java,
        )
    }

    private fun batchVersions(): List<RateVersion> = mongoTemplate.find(
        Query(Criteria.where("source").`is`(RateSource.BATCH.name)).with(Sort.by("roomTypeId", "date")),
        RateVersion::class.java,
    )

    private fun currentPrice(roomTypeId: String, date: LocalDate) = rates.current(roomTypeId, listOf(date))[date]!!.price

    @Test
    fun `점유율 구간이 바뀐 날짜에만 BATCH 버전을 만들고 견적은 새 가격을 쓴다`() {
        fx.room("rt", runDate, days = 4, total = 10, price = 100_000)
        sell("rt", runDate, held = 2, confirmed = 3) // 50% → ×1.15
        sell("rt", runDate.plusDays(1), held = 0, confirmed = 8) // 80% → ×1.30
        sell("rt", runDate.plusDays(2), held = 1, confirmed = 1) // 20% → 그대로

        val run = runner.run(runDate, trigger = "t1", horizonDays = 4)

        assertThat(run.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(run.readCount).isEqualTo(4)
        assertThat(run.writeCount).isEqualTo(2)
        assertThat(run.filterCount).isEqualTo(2)
        assertThat(batchVersions().map { Triple(it.date, it.price, it.version) }).containsExactly(
            Triple("2026-12-24", 115_000L, 2),
            Triple("2026-12-25", 130_000L, 2),
        )
        assertThat(batchVersions()).allSatisfy { assertThat(it.pricingRunKey).isEqualTo("2026-12-24#t1") }
        assertThat(fx.quote("rt", runDate, runDate.plusDays(3)).total).isEqualTo(115_000L + 130_000L + 100_000L)
    }

    @Test
    fun `같은 실행 키로 다시 시작하면 PRICING_RUN_ALREADY_COMPLETED이고 버전이 늘지 않는다`() {
        fx.room("rt", runDate, days = 1, total = 10)
        sell("rt", runDate, held = 0, confirmed = 9)
        runner.run(runDate, trigger = "t1", horizonDays = 1)

        assertThatThrownBy { runner.run(runDate, trigger = "t1", horizonDays = 1) }
            .isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(ErrorCode.PRICING_RUN_ALREADY_COMPLETED) }
        assertThat(batchVersions()).hasSize(1)
    }

    @Test
    fun `다른 trigger로 다시 돌려도 이미 목표 가격인 날짜는 버전을 만들지 않는다`() {
        fx.room("rt", runDate, days = 1, total = 10)
        sell("rt", runDate, held = 0, confirmed = 9)
        runner.run(runDate, trigger = "t1", horizonDays = 1)

        val second = runner.run(runDate, trigger = "t2", horizonDays = 1)

        assertThat(second.writeCount).isZero()
        assertThat(batchVersions()).hasSize(1)
    }

    @Test
    fun `점유율이 내려가면 기준가로 돌아가는 버전을 만든다`() {
        fx.room("rt", runDate, days = 1, total = 10)
        sell("rt", runDate, held = 0, confirmed = 9)
        runner.run(runDate, trigger = "t1", horizonDays = 1)
        sell("rt", runDate, held = 0, confirmed = 2)

        runner.run(runDate, trigger = "t2", horizonDays = 1)

        assertThat(batchVersions().map { it.price to it.version }).containsExactly(130_000L to 2, 100_000L to 3)
        assertThat(currentPrice("rt", runDate)).isEqualTo(100_000L)
    }

    @Test
    fun `운영자가 기준가를 바꾸면 배치는 새 기준가에서 배수를 계산한다`() {
        fx.room("rt", runDate, days = 1, total = 10)
        rates.append("rt", runDate, 200_000, RateSource.MANUAL)
        sell("rt", runDate, held = 5, confirmed = 0)

        runner.run(runDate, trigger = "t1", horizonDays = 1)

        assertThat(currentPrice("rt", runDate)).isEqualTo(230_000L)
        assertThat(batchVersions().single().version).isEqualTo(3)
    }

    @Test
    fun `범위 밖 날짜와 총재고 0인 날짜는 건너뛴다`() {
        fx.room("rt", runDate.minusDays(1), days = 4, total = 10)
        fx.room("empty", runDate, days = 1, total = 0)
        (0..3L).forEach { sell("rt", runDate.minusDays(1).plusDays(it), held = 0, confirmed = 10) }

        val run = runner.run(runDate, trigger = "t1", horizonDays = 2)

        assertThat(batchVersions().map { it.roomTypeId to it.date }).containsExactly("rt" to "2026-12-24", "rt" to "2026-12-25")
        assertThat(run.readCount).isEqualTo(3) // rt 2건 + empty 1건
    }

    @Test
    fun `최근 실행 목록은 실행 키와 상태와 건수를 최신순으로 돌려준다`() {
        fx.room("rt", runDate, days = 1, total = 10)
        sell("rt", runDate, held = 0, confirmed = 9)
        runner.run(runDate, trigger = "t1", horizonDays = 1)
        runner.run(runDate, trigger = "t2", horizonDays = 1)

        val recent = runner.recent(limit = 10)

        assertThat(recent.map { it.runKey }).containsExactly("2026-12-24#t2", "2026-12-24#t1")
        assertThat(recent.map { it.status }).containsOnly(BatchStatus.COMPLETED)
        assertThat(recent.map { it.writeCount }).containsExactly(0L, 1L)
    }

    @Test
    fun `매일 스케줄은 숙소 시간대 오늘을 trigger scheduled로 돌리고 같은 날 두 번째 호출은 건너뛴다`() {
        val today = LocalDate.now(clock.withZone(com.yuhoyuho.staygate.core.common.time.PROPERTY_ZONE))
        fx.room("rt", today, days = 1, total = 10)
        sell("rt", today, held = 0, confirmed = 9)

        runner.runScheduled()
        runner.runScheduled()

        assertThat(runner.recent(limit = 10).map { it.runKey to it.status }).containsExactly("$today#scheduled" to BatchStatus.COMPLETED)
        assertThat(batchVersions()).hasSize(1)
    }
}
