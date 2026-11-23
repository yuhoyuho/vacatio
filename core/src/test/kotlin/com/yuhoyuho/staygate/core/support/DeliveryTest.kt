package com.yuhoyuho.staygate.core.support

import org.springframework.test.context.TestPropertySource

/**
 * 전달 통합 테스트 = 실제 Mongo·Redis + 같은 JVM 시뮬레이터 + 짧은 HTTP 타임아웃 (구현 명세 8.1·8.3).
 * 실제 지연이 필요한 장애(타임아웃·응답 유실)는 core 읽기 타임아웃 1s, 시뮬레이터 지연 2s로 재현한다.
 * 300ms로 두었더니 부하가 걸린 테스트 JVM(앱 2개 + 컨테이너)에서 타임아웃이 주제가 아닌 테스트까지 가짜 TIMEOUT을 받았다 (20회 중 3회).
 * 같은 설정을 쓰는 테스트 클래스끼리 Spring 컨텍스트(와 시뮬레이터)를 공유한다.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@IntegrationTest
@WithChannelSimulator
// 도어락도 같은 워커로 보내므로(ADR 0013-8) lease 판정에 들어간다 → 같은 짧은 타임아웃을 쓴다
@TestPropertySource(
    properties = [
        "staygate.channels.read-timeout=1s", "staygate.channels.connect-timeout=1s",
        "staygate.doorlock.read-timeout=1s", "staygate.doorlock.connect-timeout=1s",
    ],
)
annotation class DeliveryTest
