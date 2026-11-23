package com.yuhoyuho.staygate.checker

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * 모델 B 검사 (구현 명세 7절, ADR 0012):
 * - ledger-reservation: 모델 B는 확보를 SECURE로 기록한다. PENDING_REVIEW·REJECTING·REJECTED는 원장이 없어야 한다
 * - external-state: 외부 CANCELLED ⇔ 내부 CANCELLED·REJECTED. 모델 B 예약에는 외부 상태가 있어야 한다
 */
@Testcontainers(disabledWithoutDocker = true)
class ModelBChecksTest {

    private val seed get() = Seed()
    private val d1 = "2026-12-24"

    @BeforeEach
    fun 초기화() = TestMongo.reset()

    private fun run(): Report = SnapshotReader.read(TestMongo.client, TestMongo.DB) { CheckRunner(registeredChecks).run(it) }

    private fun Report.of(check: String) = violations.filter { it.check == check }

    /** 앱이 남겼을 일관된 모델 B 데이터: 확보 CONFIRMED, 보류 PENDING_REVIEW, 확보 뒤 외부 취소, 보류 중 외부 취소, 거절 완료, 거절 중, 예약 없는 외부 취소. */
    private fun consistentModelB() = seed
        .modelB("b1", "rt", listOf(d1), "CONFIRMED").externalState("airbnb", "airbnb-b1", 1, "CONFIRMED", "b1")
        .ledger("rt", d1, 1, "b1", "SECURE", 0, 1)
        .modelB("b2", "rt", listOf(d1), "PENDING_REVIEW").externalState("airbnb", "airbnb-b2", 1, "CONFIRMED", "b2")
        .modelB("b3", "rt", listOf(d1), "CANCELLED").externalState("airbnb", "airbnb-b3", 2, "CANCELLED", "b3")
        .ledger("rt", d1, 2, "b3", "SECURE", 0, 1).ledger("rt", d1, 3, "b3", "CANCEL", 0, -1)
        .modelB("b4", "rt", listOf(d1), "CANCELLED").externalState("airbnb", "airbnb-b4", 2, "CANCELLED", "b4")
        .modelB("b5", "rt", listOf(d1), "REJECTED").externalState("airbnb", "airbnb-b5", 2, "CANCELLED", "b5")
        .modelB("b6", "rt", listOf(d1), "REJECTING").externalState("airbnb", "airbnb-b6", 1, "CONFIRMED", "b6")
        .externalState("airbnb", "airbnb-never", 2, "CANCELLED", null)
        .day("rt", d1, total = 2, confirmed = 1, version = 3) // b1·b3가 동시에 확보한 순간이 있으므로 총재고 2

    @Test
    fun `앱이 남겼을 일관된 모델 B 데이터는 모든 검사를 통과한다`() {
        consistentModelB()

        val report = run()

        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
        assertThat(report.checkCount).isEqualTo(registeredChecks.size)
        assertThat(registeredChecks.map { it.name }).contains("external-state")
    }

    @Test
    fun `숙박이 시작된 뒤의 외부 취소는 core가 바꾸지 않으므로 외부 상태 위반이 아니다`() {
        seed.modelB("b1", "rt", listOf(d1), "CHECKED_IN").externalState("airbnb", "airbnb-b1", 2, "CANCELLED", "b1")
            .ledger("rt", d1, 1, "b1", "SECURE", 0, 1)
            .modelB("b2", "rt", listOf(d1), "CHECKED_OUT").externalState("airbnb", "airbnb-b2", 2, "CANCELLED", "b2")
            .ledger("rt", d1, 2, "b2", "SECURE", 0, 1)
            .day("rt", d1, total = 2, confirmed = 2, version = 2)

        assertThat(run().of("external-state")).isEmpty()
    }

    @Test
    fun `외부는 취소됐는데 내부가 아직 활성이면 외부 상태 위반이다`() {
        seed.modelB("b1", "rt", listOf(d1), "CONFIRMED").externalState("airbnb", "airbnb-b1", 2, "CANCELLED", "b1")
            .ledger("rt", d1, 1, "b1", "SECURE", 0, 1)
            .modelB("b2", "rt", listOf(d1), "PENDING_REVIEW").externalState("airbnb", "airbnb-b2", 2, "CANCELLED", "b2")
            .modelB("b3", "rt", listOf(d1), "REJECTING").externalState("airbnb", "airbnb-b3", 2, "CANCELLED", "b3")
            .day("rt", d1, total = 1, confirmed = 1, version = 1)

        assertThat(run().of("external-state").map { it.key }).containsExactlyInAnyOrder("b1", "b2", "b3")
    }

    @Test
    fun `내부는 끝났는데 외부가 아직 확정이면 외부 상태 위반이다`() {
        seed.modelB("b1", "rt", listOf(d1), "REJECTED").externalState("airbnb", "airbnb-b1", 1, "CONFIRMED", "b1")
            .day("rt", d1, total = 1)

        assertThat(run().of("external-state").map { it.key }).containsExactly("b1")
    }

    @Test
    fun `모델 B 예약에 외부 상태가 없거나 다른 예약을 가리키면 위반이다`() {
        seed.modelB("b1", "rt", listOf(d1), "PENDING_REVIEW")
            .modelB("b2", "rt", listOf(d1), "PENDING_REVIEW").externalState("airbnb", "airbnb-b2", 1, "CONFIRMED", "someone-else")
            .day("rt", d1, total = 1)

        assertThat(run().of("external-state").map { it.key }).containsExactlyInAnyOrder("b1", "b2")
    }

    @Test
    fun `확보하지 않은 모델 B 상태에 원장이 있으면 원장 대응 위반이다`() {
        seed.modelB("b1", "rt", listOf(d1), "PENDING_REVIEW").externalState("airbnb", "airbnb-b1", 1, "CONFIRMED", "b1")
            .ledger("rt", d1, 1, "b1", "SECURE", 0, 1)
            .day("rt", d1, total = 1, confirmed = 1, version = 1)

        assertThat(run().of("ledger-reservation").map { it.key }).containsExactly("b1")
    }

    @Test
    fun `모델 B 확정 예약이 모델 A처럼 HOLD·CONFIRM을 남겼거나 모델 A 예약이 SECURE를 남기면 원장 대응 위반이다`() {
        seed.modelB("b1", "rt", listOf(d1), "CONFIRMED").externalState("airbnb", "airbnb-b1", 1, "CONFIRMED", "b1")
            .ledger("rt", d1, 1, "b1", "HOLD", 1, 0).ledger("rt", d1, 2, "b1", "CONFIRM", -1, 1)
            .reservation("a1", "rt", listOf(d1), "CONFIRMED")
            .ledger("rt", d1, 3, "a1", "SECURE", 0, 1)
            .day("rt", d1, total = 2, confirmed = 2, version = 3)

        assertThat(run().of("ledger-reservation").map { it.key }).containsExactlyInAnyOrder("b1", "a1")
    }
}
