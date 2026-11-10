package com.yuhoyuho.staygate.core.config

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * 만료 워커 등 @Scheduled 작업을 켠다. 테스트는 `staygate.scheduling.enabled=false`로 끄고
 * 워커 메서드를 직접 호출한다 (구현 명세 5.3·7.4). 스케줄러가 테스트 도중 끼어들면 결과가 흔들린다.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = ["staygate.scheduling.enabled"], havingValue = "true", matchIfMissing = true)
class SchedulingConfig
