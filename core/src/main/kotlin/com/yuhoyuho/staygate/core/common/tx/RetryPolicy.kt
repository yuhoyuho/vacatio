package com.yuhoyuho.staygate.core.common.tx

import java.time.Duration
import kotlin.random.Random

/**
 * 쓰기 충돌 재시도 정책 (PLAN 5.1, ADR 0007-8): 최초 1회 + 최대 [maxRetries]회.
 * 백오프는 full jitter: `[0, min(maxBackoff, baseBackoff × 2^(retry-1))]` 구간의 균등 난수.
 * 같은 날짜에 몰린 요청들이 같은 간격으로 다시 부딪히지 않게 흩어 놓는다.
 */
data class RetryPolicy(
    val maxRetries: Int = 3,
    val baseBackoff: Duration = Duration.ofMillis(10),
    val maxBackoff: Duration = Duration.ofMillis(200),
) {
    init {
        require(maxRetries >= 0) { "maxRetries는 0 이상이어야 합니다" }
    }

    /** [retry]는 1부터 센다 (첫 재시도 = 1). */
    fun backoff(retry: Int, random: Random): Duration {
        val exponent = (retry - 1).coerceIn(0, 30)
        val ceilingMillis = minOf(maxBackoff.toMillis(), baseBackoff.toMillis() shl exponent)
        return Duration.ofMillis(random.nextLong(ceilingMillis + 1))
    }
}
