package com.yuhoyuho.staygate.core.support

import org.springframework.test.context.TestPropertySource

/**
 * 전달 통합 테스트 = 실제 Mongo·Redis + 같은 JVM 시뮬레이터 + 짧은 HTTP 타임아웃 (구현 명세 8.1·8.3).
 * 실제 지연이 필요한 장애(타임아웃·응답 유실)는 core 읽기 타임아웃 300ms, 시뮬레이터 지연 600ms 이상으로 재현한다.
 * 같은 설정을 쓰는 테스트 클래스끼리 Spring 컨텍스트(와 시뮬레이터)를 공유한다.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@IntegrationTest
@WithChannelSimulator
@TestPropertySource(properties = ["staygate.channels.read-timeout=300ms", "staygate.channels.connect-timeout=300ms"])
annotation class DeliveryTest
