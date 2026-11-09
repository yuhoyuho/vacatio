package com.yuhoyuho.staygate.core.common.time

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.ZoneId

/** 숙소 현지 시간대. 숙박일은 이 시간대의 날짜다 (PLAN 5.1, ADR 0007-1). */
val PROPERTY_ZONE: ZoneId = ZoneId.of("Asia/Seoul")

/**
 * 모든 "지금"은 주입된 Clock에서 얻는다. Instant.now()·LocalDate.now() 직접 호출 금지 (구현 명세 7.4).
 * 테스트는 @Primary MutableClock으로 바꿔 끼운다.
 */
@Configuration(proxyBeanMethods = false)
class TimeConfig {

    @Bean
    fun systemClock(): Clock = Clock.systemUTC()
}
