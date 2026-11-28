package com.yuhoyuho.staygate.checker

import org.assertj.core.api.Assertions.assertThat
import org.bson.types.ObjectId
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * 가격 스냅샷·요금 버전 검사 (PLAN 6절 Phase 5, ADR 0014 P-10). 판정 기준은 현재 DB 가격이 아니라 견적이다.
 * - price-snapshot: 견적이 있는 예약의 스냅샷 = 견적의 날짜별 가격·요금 버전·합계
 * - rate-version-ref: 스냅샷이 가리키는 요금 버전이 있고 같은 객실 타입·날짜·가격이다
 * - rate-version-unique: (객실 타입, 날짜, 버전)과 (객실 타입, 날짜, 실행 키) 중복 0
 */
@Testcontainers(disabledWithoutDocker = true)
class PriceSnapshotChecksTest {

    private val seed get() = Seed()
    private val d1 = "2026-12-24"
    private val d2 = "2026-12-25"
    private val v1 = ObjectId()
    private val v2 = ObjectId()
    private val v3 = ObjectId()

    @BeforeEach
    fun 초기화() = TestMongo.reset()

    private fun run(): Report = SnapshotReader.read(TestMongo.client, TestMongo.DB) { CheckRunner(registeredChecks).run(it) }

    private fun Report.of(check: String) = violations.filter { it.check == check }

    /** 앱이 남겼을 일관된 데이터: 시드 → 견적 q1 → 배치가 가격을 올림 → 새 가격 견적 q2. 예약은 각자 받은 견적 가격이다. */
    private fun consistent() = seed
        .rate(v1, "rt", d1, 100_000, 1).rate(v2, "rt", d2, 100_000, 1)
        .rate(v3, "rt", d1, 130_000, 2, runKey = "2026-12-01#scheduled")
        .quote("q1", "rt", listOf(Triple(d1, 100_000L, v1.toHexString()), Triple(d2, 100_000L, v2.toHexString())))
        .quote("q2", "rt", listOf(Triple(d1, 130_000L, v3.toHexString())))
        .priced("r1", "rt", "q1", listOf(Triple(d1, 100_000L, v1.toHexString()), Triple(d2, 100_000L, v2.toHexString())))
        .priced("r2", "rt", "q2", listOf(Triple(d1, 130_000L, v3.toHexString())))
        .priced("b1", "rt", quoteId = null, listOf(Triple(d1, 130_000L, v3.toHexString())))

    @Test
    fun `앱이 남겼을 일관된 가격 데이터는 모든 검사를 통과하고 가격 검사 3종이 등록돼 있다`() {
        consistent()

        val report = run()

        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
        assertThat(registeredChecks.map { it.name }).contains("price-snapshot", "rate-version-ref", "rate-version-unique")
    }

    @Test
    fun `스냅샷 가격이 견적과 다르면 현재 요금과 같더라도 price-snapshot 위반이다`() {
        consistent()
        // q1(100,000원)으로 잡았는데 스냅샷이 현재 요금(130,000원, v3)을 담음 = HOLD가 견적이 아니라 현재 가격을 썼다
        seed.priced("bad", "rt", "q1", listOf(Triple(d1, 130_000L, v3.toHexString()), Triple(d2, 100_000L, v2.toHexString())))

        assertThat(run().of("price-snapshot").map { it.key }).containsExactly("bad")
    }

    @Test
    fun `합계·요금 버전 목록이 견적과 다르거나 견적이 없으면 price-snapshot 위반이다`() {
        consistent()
        val nightly = listOf(Triple(d1, 100_000L, v1.toHexString()), Triple(d2, 100_000L, v2.toHexString()))
        seed.priced("wrong-total", "rt", "q1", nightly, total = 210_000)
            .priced("wrong-ids", "rt", "q1", nightly, rateVersionIds = listOf(v1.toHexString()))
            .priced("no-quote", "rt", "q-missing", nightly)
            .priced("other-room", "rt-other", "q1", nightly)

        assertThat(run().of("price-snapshot").map { it.key })
            .containsExactlyInAnyOrder("wrong-total", "wrong-ids", "no-quote", "other-room")
    }

    @Test
    fun `스냅샷이 없는 요금 버전이나 다른 날짜·가격의 버전을 가리키면 rate-version-ref 위반이다`() {
        consistent()
        seed.priced("dangling", "rt", quoteId = null, listOf(Triple(d1, 100_000L, ObjectId().toHexString())))
            .priced("wrong-date", "rt", quoteId = null, listOf(Triple(d2, 100_000L, v1.toHexString())))
            .priced("wrong-price", "rt", quoteId = null, listOf(Triple(d1, 99_000L, v1.toHexString())))

        assertThat(run().of("rate-version-ref").map { it.key }).containsExactlyInAnyOrder("dangling", "wrong-date", "wrong-price")
    }

    @Test
    fun `같은 버전 번호나 같은 실행 키가 두 번 있으면 rate-version-unique 위반이다`() {
        consistent()
        seed.rate(ObjectId(), "rt", d2, 120_000, 1)
            .rate(ObjectId(), "rt", d1, 140_000, 3, runKey = "2026-12-01#scheduled")

        assertThat(run().of("rate-version-unique").map { it.key })
            .containsExactlyInAnyOrder("rt:2026-12-25 v1", "rt:2026-12-24 2026-12-01#scheduled")
    }

    @Test
    fun `가격 스냅샷이 없는 예약 문서는 판정하지 않는다 (Phase 1 검사기 시드)`() {
        seed.reservation("r0", "rt", listOf(d1), "REJECTED")

        assertThat(run().of("price-snapshot") + run().of("rate-version-ref")).isEmpty()
    }
}
