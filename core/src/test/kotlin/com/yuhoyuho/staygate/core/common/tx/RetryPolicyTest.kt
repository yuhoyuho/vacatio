package com.yuhoyuho.staygate.core.common.tx

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.random.Random

class RetryPolicyTest {

    private val policy = RetryPolicy(maxRetries = 3, baseBackoff = Duration.ofMillis(10), maxBackoff = Duration.ofMillis(200))

    @Test
    fun `백오프는 0 이상 지수 상한 이하의 full jitter다`() {
        val random = Random(42)
        repeat(1_000) {
            assertThat(policy.backoff(retry = 1, random = random)).isBetween(Duration.ZERO, Duration.ofMillis(10))
            assertThat(policy.backoff(retry = 3, random = random)).isBetween(Duration.ZERO, Duration.ofMillis(40))
        }
    }

    @Test
    fun `백오프 상한은 maxBackoff를 넘지 않는다`() {
        val random = Random(7)
        repeat(1_000) {
            assertThat(policy.backoff(retry = 20, random = random)).isLessThanOrEqualTo(Duration.ofMillis(200))
        }
    }

    @Test
    fun `상한까지 갈 수 있다 - 항상 0을 돌려주는 구현이 아니다`() {
        val random = Random(1)
        val samples = (1..1_000).map { policy.backoff(retry = 3, random = random) }

        assertThat(samples.max()).isGreaterThan(Duration.ofMillis(30))
    }
}
