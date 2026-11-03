package com.yuhoyuho.staygate.checker

import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class CheckRunnerTest {

    private val context = SnapshotContext(database = mockk(), session = mockk())

    private fun check(name: String, vararg violations: Violation) = object : Check {
        override val name = name
        override fun run(context: SnapshotContext) = violations.toList()
    }

    @Test
    fun `검사가 하나도 없으면 0건 검사로 통과한다`() {
        val report = CheckRunner(emptyList()).run(context)

        assertThat(report.checkCount).isZero()
        assertThat(report.exitCode).isEqualTo(0)
        assertThat(report.summary()).isEqualTo("0 checks, 0 violations")
    }

    @Test
    fun `위반이 없으면 종료 코드 0이다`() {
        val report = CheckRunner(listOf(check("a"), check("b"))).run(context)

        assertThat(report.checkCount).isEqualTo(2)
        assertThat(report.violations).isEmpty()
        assertThat(report.exitCode).isEqualTo(0)
    }

    @Test
    fun `위반이 하나라도 있으면 종료 코드 1이고 모든 검사의 위반을 모은다`() {
        val v1 = Violation("over-confirm", "deluxe/2026-12-01", "confirmed 11 > total 10")
        val v2 = Violation("counter", "deluxe/2026-12-02", "held 3 != aggregate 2")
        val report = CheckRunner(listOf(check("over-confirm", v1), check("ok"), check("counter", v2))).run(context)

        assertThat(report.exitCode).isEqualTo(1)
        assertThat(report.violations).containsExactly(v1, v2)
        assertThat(report.summary()).isEqualTo("3 checks, 2 violations")
    }
}
