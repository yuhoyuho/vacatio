package com.yuhoyuho.staygate.core.support

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.testcontainers.containers.GenericContainer
import org.testcontainers.mongodb.MongoDBContainer
import org.testcontainers.utility.DockerImageName
import java.time.Instant

/**
 * 이미지 태그는 Gradle이 infra/docker-compose.yml에서 읽어 넘긴다 (유일한 출처, ADR 0006). 하드코딩하지 않는다.
 */
@TestConfiguration(proxyBeanMethods = false)
class TestContainersConfig {

    @Bean
    @ServiceConnection
    fun mongoContainer(): MongoDBContainer =
        // Testcontainers 2.x는 replica set이 기본값이 아니다 → 트랜잭션에 withReplicaSet() 필수.
        MongoDBContainer(image("staygate.mongo.image")).withReplicaSet()

    @Bean
    @ServiceConnection(name = "redis")
    fun redisContainer(): RedisContainer = RedisContainer(image("staygate.redis.image")).withExposedPorts(6379)

    /** 모든 "지금"은 이 시계에서 나온다. 테스트는 시계를 앞으로 옮겨 만료를 재현한다 (구현 명세 7.4). */
    @Bean
    @Primary
    fun mutableClock(): MutableClock = MutableClock(DEFAULT_NOW)

    companion object {
        val DEFAULT_NOW: Instant = Instant.parse("2026-12-01T03:00:00Z")

        private fun image(property: String): String =
            System.getProperty(property) ?: error("$property 시스템 속성이 없습니다 (Gradle로 실행)")
    }
}

/** GenericContainer<Nothing>을 쓰면 with* 체이닝이 Nothing을 돌려줘 런타임 예외가 나므로 자기 타입을 고정한다. */
class RedisContainer(image: String) : GenericContainer<RedisContainer>(DockerImageName.parse(image))
