package com.yuhoyuho.staygate.core.inventory

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDate

class StayDatesTest {

    @Test
    fun `숙박일은 체크인 포함 체크아웃 제외 반개구간이다`() {
        val nights = StayDates.nights(LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 13))

        assertThat(nights).containsExactly(
            LocalDate.of(2026, 11, 10),
            LocalDate.of(2026, 11, 11),
            LocalDate.of(2026, 11, 12),
        )
    }

    @Test
    fun `체크아웃이 체크인보다 늦지 않으면 거절한다`() {
        val day = LocalDate.of(2026, 11, 10)

        assertThatThrownBy { StayDates.nights(day, day) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { StayDates.nights(day, day.minusDays(1)) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `저장용 날짜 문자열은 yyyy-MM-dd이고 그대로 되돌릴 수 있다`() {
        val day = LocalDate.of(2026, 1, 5)

        assertThat(StayDates.key(day)).isEqualTo("2026-01-05")
        assertThat(StayDates.parse("2026-01-05")).isEqualTo(day)
    }

    @Test
    fun `문자열 날짜는 사전순 정렬이 날짜순 정렬과 같다`() {
        val days = listOf(LocalDate.of(2026, 12, 31), LocalDate.of(2026, 2, 1), LocalDate.of(2027, 1, 1))

        assertThat(days.map(StayDates::key).sorted()).isEqualTo(days.sorted().map(StayDates::key))
    }
}
