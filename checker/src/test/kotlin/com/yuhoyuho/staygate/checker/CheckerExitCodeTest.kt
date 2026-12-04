package com.yuhoyuho.staygate.checker

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers

/** 종료 코드 계약: 0 위반 없음 / 1 위반 있음 / 2 판정 불가(실행 오류·검사 대상 없음). */
@Testcontainers(disabledWithoutDocker = true)
class CheckerExitCodeTest {

    @BeforeEach
    fun 초기화() = TestMongo.reset()

    @Test
    fun `검사 대상 재고가 하나도 없으면 위반 없음(0)이 아니라 판정 불가(2)다`() {
        // 엉뚱한 DB(기본 주소 불일치 등)를 보고 "위반 없음"으로 끝나는 일을 막는다 (Phase 0 리뷰 이월 항목)
        assertThat(runChecker(TestMongo.uri, registeredChecks)).isEqualTo(2)
    }

    @Test
    fun `일관된 데이터면 0이다`() {
        Seed().consistent("deluxe", "2026-12-24", total = 2, statuses = listOf("HOLD", "CONFIRMED"))

        assertThat(runChecker(TestMongo.uri, registeredChecks)).isEqualTo(0)
    }

    @Test
    fun `위반이 하나라도 있으면 1이다`() {
        Seed().day("deluxe", "2026-12-24", total = 1, held = 2)

        assertThat(runChecker(TestMongo.uri, registeredChecks)).isEqualTo(1)
    }

    @Test
    fun `검사 중 Error(메모리 부족 등)가 나도 위반(1)이 아니라 판정 불가(2)다`() {
        // EC2 재측정에서 발견: driver(4GB) 기본 힙으로 10분치 문서를 읽다 OutOfMemoryError → JVM 기본 종료 코드 1 → "위반"으로 판정됐다
        Seed().consistent("deluxe", "2026-12-24", total = 2, statuses = listOf("CONFIRMED"))
        val exploding = object : Check {
            override val name = "exploding"
            override fun run(context: SnapshotContext): List<Violation> = throw OutOfMemoryError("Java heap space (simulated)")
        }

        assertThat(runChecker(TestMongo.uri, listOf(exploding))).isEqualTo(2)
    }
}
