package com.yuhoyuho.staygate.core.support

import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * 실제 Mongo(단일 노드 replica set)와 Redis 컨테이너로 Spring 컨텍스트를 띄운다.
 * - 컨테이너는 TestContainersConfig의 빈이라, 같은 설정의 테스트 클래스끼리 Spring 컨텍스트 캐시로 공유된다.
 * - 스케줄러(만료 워커 등)는 끈다. 테스트는 워커 메서드를 직접 호출한다 (구현 명세 7.4).
 * - Docker가 없으면 건너뛰지만, CI는 skip이 1건이라도 있으면 실패한다.
 *
 * 테스트 클래스는 IntegrationTestBase를 상속해 DB 정리·시계 초기화를 함께 쓴다.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@SpringBootTest(properties = ["staygate.scheduling.enabled=false"])
@Testcontainers(disabledWithoutDocker = true)
@Import(TestContainersConfig::class, Fixtures::class)
annotation class IntegrationTest
