package com.yuhoyuho.staygate.core.common.time

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** 숙소 현지 시간대. 숙박일은 이 시간대의 날짜다 (PLAN 5.1, ADR 0007-1). */
val PROPERTY_ZONE: ZoneId = ZoneId.of("Asia/Seoul")

/**
 * 저장할 "지금". Mongo Date는 밀리초까지만 저장하므로 미리 잘라 둔다.
 * 자르지 않으면 처음 응답(나노초)과 저장 후 다시 읽은 멱등 재전송 응답(밀리초)이 달라진다.
 */
fun Clock.nowMillis(): Instant = instant().truncatedTo(ChronoUnit.MILLIS)

/**
 * 모든 "지금"은 주입된 Clock에서 얻는다. Instant.now()·LocalDate.now() 직접 호출 금지 (구현 명세 7.4).
 * 테스트는 @Primary MutableClock으로 바꿔 끼운다.
 */
@Configuration(proxyBeanMethods = false)
class TimeConfig {

    @Bean
    fun systemClock(): Clock = Clock.systemUTC()
}
