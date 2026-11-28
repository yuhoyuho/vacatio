package com.yuhoyuho.staygate.core.pricing

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** 점유율 가격 공식 (ADR 0014 P-3): 기준가 × 구간 배수, 100원 단위 HALF_UP. */
class PricingPolicyTest {

    private val policy = PricingPolicy.parse("0:1.00,0.5:1.15,0.8:1.30")

    @Test
    fun `점유율 구간마다 기준가에 배수를 곱한다`() {
        assertThat(policy.target(basePrice = 100_000, sold = 0, total = 10)).isEqualTo(100_000L)
        assertThat(policy.target(basePrice = 100_000, sold = 4, total = 10)).isEqualTo(100_000L)
        assertThat(policy.target(basePrice = 100_000, sold = 5, total = 10)).isEqualTo(115_000L)
        assertThat(policy.target(basePrice = 100_000, sold = 7, total = 10)).isEqualTo(115_000L)
        assertThat(policy.target(basePrice = 100_000, sold = 8, total = 10)).isEqualTo(130_000L)
        assertThat(policy.target(basePrice = 100_000, sold = 10, total = 10)).isEqualTo(130_000L)
    }

    @Test
    fun `결과는 100원 단위로 반올림한다`() {
        // 123_456 × 1.15 = 141_974.4 → 142_000
        assertThat(policy.target(basePrice = 123_456, sold = 5, total = 10)).isEqualTo(142_000L)
        // 99_950 × 1.00 = 99_950 → 100_000 (HALF_UP)
        assertThat(policy.target(basePrice = 99_950, sold = 0, total = 10)).isEqualTo(100_000L)
        // 99_949 → 99_900
        assertThat(policy.target(basePrice = 99_949, sold = 0, total = 10)).isEqualTo(99_900L)
    }

    @Test
    fun `총재고가 0이면 가격을 정하지 않는다`() {
        assertThat(policy.target(basePrice = 100_000, sold = 0, total = 0)).isNull()
    }

    @Test
    fun `구간은 0부터 시작하고 오름차순이어야 한다`() {
        assertThatThrownBy { PricingPolicy.parse("0.5:1.15") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { PricingPolicy.parse("0:1.0,0.8:1.3,0.5:1.15") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { PricingPolicy.parse("0:0") }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
