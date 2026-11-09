package com.yuhoyuho.staygate.checker

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * PLAN 7절 독립 검사기: 앱 코드와 별개로 Mongo를 직접 읽어 판정한다.
 * 검사마다 일관된 데이터는 통과하고, 일부러 어긋나게 만든 데이터는 그 검사가 보고해야 한다 (ADR 0005 검증 방법).
 */
@Testcontainers(disabledWithoutDocker = true)
class InventoryChecksTest {

    private val seed get() = Seed()

    @BeforeEach
    fun 초기화() = TestMongo.reset()

    private fun run(): Report = SnapshotReader.read(TestMongo.client, TestMongo.DB) { CheckRunner(phase1Checks).run(it) }

    private fun Report.of(check: String) = violations.filter { it.check == check }

    @Test
    fun `앱이 남겼을 일관된 데이터는 모든 검사를 통과한다`() {
        // consistent는 예약마다 HOLD 직후 다음 전이를 기록한다 → 동시에 잡히는 최대치는 HOLD 1 + 확정 2 + 진행 중 1 = 4
        seed.consistent("deluxe", "2026-12-24", total = 4, statuses = listOf("HOLD", "CONFIRMED", "CONFIRMED", "EXPIRED", "CANCELLED"))
            .consistent("suite", "2026-12-24", total = 2, statuses = listOf("CONFIRMED", "CANCELLED"))

        val report = run()

        assertThat(report.violations).isEmpty()
        assertThat(report.checkCount).isEqualTo(5)
    }

    @Test
    fun `여러 날짜 예약도 숙박일마다 원장과 카운터를 맞춰 보면 통과한다`() {
        seed.reservation("r1", "deluxe", listOf("2026-12-24", "2026-12-25"), "CONFIRMED")
        listOf("2026-12-24", "2026-12-25").forEach { date ->
            seed.ledger("deluxe", date, 1, "r1", "HOLD", 1, 0)
                .ledger("deluxe", date, 2, "r1", "CONFIRM", -1, 1)
                .day("deluxe", date, total = 1, held = 0, confirmed = 1, version = 2)
        }

        assertThat(run().violations).isEmpty()
    }

    @Test
    fun `체크아웃한 예약은 재고를 돌려주지 않으므로 확정 계열로 집계한다`() {
        // 코드 리뷰 #6: 묵은 숙박일도 판매된 날이다. CHECKED_OUT을 "원장 없어야 함"으로 보면 정상 데이터를 위반으로 판정한다
        seed.reservation("r1", "deluxe", listOf("2026-12-24"), "CHECKED_OUT")
            .ledger("deluxe", "2026-12-24", 1, "r1", "HOLD", 1, 0)
            .ledger("deluxe", "2026-12-24", 2, "r1", "CONFIRM", -1, 1)
            .day("deluxe", "2026-12-24", total = 1, confirmed = 1, version = 2)

        assertThat(run().violations).isEmpty()
    }

    @Test
    fun `확정 계열 예약 수량이 총재고를 넘으면 초과 확정이다`() {
        seed.day("deluxe", "2026-12-24", total = 1, confirmed = 1)
            .reservation("r1", "deluxe", listOf("2026-12-24"), "CONFIRMED")
            .reservation("r2", "deluxe", listOf("2026-12-24"), "CONFIRMED")

        val violations = run().of("over-confirm")

        assertThat(violations).singleElement().satisfies({ assertThat(it.key).isEqualTo("deluxe:2026-12-24") })
    }

    @Test
    fun `카운터가 음수이거나 합이 총재고를 넘으면 범위 위반이다`() {
        seed.day("a", "2026-12-24", total = 2, held = -1, confirmed = 0)
            .day("b", "2026-12-24", total = 2, held = 1, confirmed = 2)

        assertThat(run().of("counter-range").map { it.key }).containsExactlyInAnyOrder("a:2026-12-24", "b:2026-12-24")
    }

    @Test
    fun `재고 카운터가 예약 집계와 다르면 카운터 불일치다`() {
        seed.consistent("deluxe", "2026-12-24", total = 5, statuses = listOf("HOLD"))
        TestMongo.database.getCollection("inventory_days")
            .updateOne(org.bson.Document("roomTypeId", "deluxe"), org.bson.Document("\$set", org.bson.Document("held", 2)))

        assertThat(run().of("counter-match")).singleElement().satisfies({ assertThat(it.detail).contains("held=2", "HOLD 예약=1") })
    }

    @Test
    fun `원장 버전에 빈틈이 있으면 이력 재생 위반이다`() {
        seed.reservation("r1", "deluxe", listOf("2026-12-24"), "CONFIRMED")
            .ledger("deluxe", "2026-12-24", 1, "r1", "HOLD", 1, 0)
            .ledger("deluxe", "2026-12-24", 3, "r1", "CONFIRM", -1, 1)
            .day("deluxe", "2026-12-24", total = 1, confirmed = 1, version = 3)

        assertThat(run().of("ledger-replay")).isNotEmpty().allSatisfy { assertThat(it.detail).contains("버전") }
    }

    @Test
    fun `최종 상태는 정상이어도 한때 총재고를 넘었던 이력은 이력 재생이 잡는다`() {
        // 총재고 1에 두 예약이 동시에 확정됐다가 하나가 취소된 이력: 최종 카운터만 보면 정상이다
        seed.reservation("r1", "deluxe", listOf("2026-12-24"), "CONFIRMED")
            .reservation("r2", "deluxe", listOf("2026-12-24"), "CANCELLED")
            .ledger("deluxe", "2026-12-24", 1, "r1", "HOLD", 1, 0)
            .ledger("deluxe", "2026-12-24", 2, "r2", "HOLD", 1, 0)
            .ledger("deluxe", "2026-12-24", 3, "r1", "CONFIRM", -1, 1)
            .ledger("deluxe", "2026-12-24", 4, "r2", "CANCEL", -1, 0)
            .day("deluxe", "2026-12-24", total = 1, confirmed = 1, version = 4)

        val report = run()

        assertThat(report.of("counter-range") + report.of("counter-match") + report.of("over-confirm")).isEmpty()
        assertThat(report.of("ledger-replay")).singleElement().satisfies({ assertThat(it.detail).contains("version=2") })
    }

    @Test
    fun `원장 누적값이 재고 카운터와 다르면 이력 재생 위반이다`() {
        seed.reservation("r1", "deluxe", listOf("2026-12-24"), "HOLD")
            .ledger("deluxe", "2026-12-24", 1, "r1", "HOLD", 1, 0)
            .day("deluxe", "2026-12-24", total = 5, held = 1, version = 1)
        TestMongo.database.getCollection("inventory_days")
            .updateOne(org.bson.Document("roomTypeId", "deluxe"), org.bson.Document("\$set", org.bson.Document("version", 2)))

        assertThat(run().of("ledger-replay")).isNotEmpty()
    }

    @Test
    fun `예약 상태에 맞는 원장 항목이 숙박일 수만큼 없으면 원장-예약 불일치다`() {
        // CONFIRMED인데 CONFIRM 원장이 없다 (재고는 held에 남아 있음)
        seed.reservation("r1", "deluxe", listOf("2026-12-24"), "CONFIRMED")
            .ledger("deluxe", "2026-12-24", 1, "r1", "HOLD", 1, 0)
            .day("deluxe", "2026-12-24", total = 5, held = 1, version = 1)

        assertThat(run().of("ledger-reservation")).singleElement().satisfies({ assertThat(it.key).isEqualTo("r1") })
    }

    @Test
    fun `예약이 없는 원장 항목은 원장-예약 불일치다`() {
        seed.ledger("deluxe", "2026-12-24", 1, "ghost", "HOLD", 1, 0)
            .day("deluxe", "2026-12-24", total = 5, held = 1, version = 1)

        assertThat(run().of("ledger-reservation").map { it.key }).contains("ghost")
    }
}
