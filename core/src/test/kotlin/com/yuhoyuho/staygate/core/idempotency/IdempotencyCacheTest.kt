package com.yuhoyuho.staygate.core.idempotency

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.junit.jupiter.api.Test
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.json.JsonMapper

/** Redis는 빠른 경로일 뿐이다. 장애가 나도 요청 처리를 막지 않는다 (PLAN 5.3, ADR 0001). */
class IdempotencyCacheTest {

    private val redis = mockk<StringRedisTemplate>()
    private val registry = SimpleMeterRegistry()
    private val cache = IdempotencyCache(redis, JsonMapper.builder().build(), registry)

    @Test
    fun `Redis 조회가 실패하면 캐시 없음으로 보고 오류 지표를 올린다`() {
        every { redis.opsForValue() } throws RedisConnectionFailureException("down")

        assertThat(cache.get("hold:c1", "k1")).isNull()
        assertThat(registry.counter("staygate.idempotency.cache", "result", "error").count()).isEqualTo(1.0)
    }

    @Test
    fun `구분자가 섞인 클라이언트와 키 조합도 서로 다른 캐시 키가 된다`() {
        // 코드 리뷰 #4: "hold:a:b" + "k" 와 "hold:a" + "b:k" 가 같은 Redis 키가 되면 남의 예약 응답을 받는다
        assertThat(cache.redisKey("hold:a:b", "k")).isNotEqualTo(cache.redisKey("hold:a", "b:k"))
        assertThat(cache.redisKey("hold:a", "k")).isEqualTo(cache.redisKey("hold:a", "k")).startsWith("idem:")
    }

    @Test
    fun `Redis 저장이 실패해도 예외를 밖으로 내보내지 않는다`() {
        every { redis.opsForValue() } throws RedisConnectionFailureException("down")

        assertThatCode { cache.put("hold:c1", "k1", CachedResponse("h", 201, "{}")) }.doesNotThrowAnyException()
        assertThat(registry.counter("staygate.idempotency.cache", "result", "error").count()).isEqualTo(1.0)
    }
}
