package com.yuhoyuho.staygate.checker

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * Phase 4 검사 (구현 명세 7절, ADR 0013). core 코드 없이 rooms·room_nights·credentials·reservations를 직접 읽어 판정한다.
 * 이 검사들은 같은 트랜잭션에서 바뀌는 문서끼리라 트래픽 중 스냅샷에서도 항상 성립해야 한다.
 * 12/24 15:00 KST = 06:00Z, 12/26 11:00 KST = 02:00Z.
 */
@Testcontainers(disabledWithoutDocker = true)
class DoorlockChecksTest {

    private val seed get() = Seed()
    private val d1 = "2026-12-24"
    private val d2 = "2026-12-25"
    private val from = "2026-12-24T06:00:00Z"
    private val until = "2026-12-26T02:00:00Z"

    @BeforeEach
    fun 초기화() = TestMongo.reset()

    private fun run(): Report = SnapshotReader.read(TestMongo.client, TestMongo.DB) { CheckRunner(doorlockChecks).run(it) }

    private fun Report.of(check: String) = violations.filter { it.check == check }

    /** 앱이 남겼을 일관된 데이터: 배정 2박, 체크아웃(점유 유지·권한 회수), 배정 후 취소(점유 없음·권한 회수), 배정 전 확정. */
    private fun consistent() = seed
        .room("r1", "rt").room("r2", "rt")
        .day("rt", d1, total = 2).day("rt", d2, total = 2)
        .assigned("a", "rt", listOf(d1, d2), "2026-12-26", "ASSIGNED", "r1").roomNight("r1", "rt", d1, "a").roomNight("r1", "rt", d2, "a")
        .credential("a", "r1", "ACTIVE", 1, from, until)
        .assigned("b", "rt", listOf(d1, d2), "2026-12-26", "CHECKED_OUT", "r2").roomNight("r2", "rt", d1, "b").roomNight("r2", "rt", d2, "b")
        .credential("b", "r2", "REVOKED", 2, from, until)
        .assigned("c", "rt", listOf(d1, d2), "2026-12-26", "CANCELLED", "r2").credential("c", "r2", "REVOKED", 2, from, until)
        .assigned("d", "rt", listOf(d2), "2026-12-26", "CONFIRMED", null)

    @Test
    fun `앱이 남겼을 일관된 객실·권한 데이터는 모든 도어락 검사를 통과하고 검사 목록에 들어 있다`() {
        consistent()

        val report = run()

        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
        assertThat(consistencyChecks.map { it.name })
            .contains("room-night-unique", "room-assignment", "rooms-capacity", "credential-window", "credential-desired")
    }

    @Test
    fun `같은 객실 같은 날짜를 두 예약이 쓰면 배정 충돌이다`() {
        consistent()
        seed.roomNight("r1", "rt", d1, "d", id = "dup")

        assertThat(run().of("room-night-unique").map { it.key }).containsExactly("r1:$d1")
    }

    @Test
    fun `배정 예약의 점유가 빠지거나 끝난 예약에 점유가 남거나 객실 타입이 다르면 배정 위반이다`() {
        seed.room("r1", "rt").room("x1", "other").day("rt", d1, total = 2)
            .assigned("a", "rt", listOf(d1), d2, "ASSIGNED", "r1").credential("a", "r1", "ACTIVE", 1, from, "2026-12-25T02:00:00Z") // 점유 없음
            .assigned("c", "rt", listOf(d1), d2, "CANCELLED", "r1").roomNight("r1", "rt", d1, "c") // 취소인데 점유
            .assigned("e", "rt", listOf(d1), d2, "CHECKED_IN", "x1").roomNight("x1", "other", d1, "e") // 다른 타입 객실
            .credential("e", "x1", "ACTIVE", 1, from, "2026-12-25T02:00:00Z")

        assertThat(run().of("room-assignment").map { it.key }).containsExactlyInAnyOrder("a", "c", "e")
    }

    @Test
    fun `재고 총량이 그 타입 객실 수보다 많으면 배정 보장 전제 위반이고 객실이 하나도 없으면 검사하지 않는다`() {
        seed.day("rt", d1, total = 3)
        assertThat(run().of("rooms-capacity")).isEmpty() // 도어락 미사용 (Phase 1~3 데이터)

        seed.room("r1", "rt").room("r2", "rt")
        assertThat(run().of("rooms-capacity").map { it.key }).containsExactly("rt:$d1")
    }

    @Test
    fun `권한 유효기간이 체크인 15시~체크아웃 11시가 아니면 유효기간 위반이다`() {
        consistent()
        seed.assigned("w", "rt", listOf(d1), d2, "ASSIGNED", "r9").room("r9", "rt").roomNight("r9", "rt", d1, "w")
            .credential("w", "r9", "ACTIVE", 1, "2026-12-24T05:00:00Z", "2026-12-25T02:00:00Z") // 1시간 일찍 열림

        assertThat(run().of("credential-window").map { it.key }).containsExactly("w:r9")
    }

    @Test
    fun `배정·숙박 중인데 활성 권한이 없거나 끝난 예약에 활성 권한이 있으면 기대 권한 위반이다`() {
        seed.room("r1", "rt").room("r2", "rt").day("rt", d1, total = 2)
            .assigned("a", "rt", listOf(d1), d2, "ASSIGNED", "r1").roomNight("r1", "rt", d1, "a")
            .credential("a", "r1", "REVOKED", 2, from, "2026-12-25T02:00:00Z") // 배정 중인데 회수
            .assigned("c", "rt", listOf(d1), d2, "CANCELLED", "r2").credential("c", "r2", "ACTIVE", 1, from, "2026-12-25T02:00:00Z") // 취소인데 활성

        assertThat(run().of("credential-desired").map { it.key }).containsExactlyInAnyOrder("a", "c")
    }
}
