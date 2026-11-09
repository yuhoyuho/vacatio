package com.yuhoyuho.staygate.core.support

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Gradle(staygate.kotlin-conventions)이 infra/docker-compose.yml의 이미지 태그를 그대로 넘기는지 확인한다.
 * 통합 테스트가 compose와 다른 버전으로 도는 일을 막는다 (ADR 0006).
 */
class ContainerImagePropertyTest {

    private val compose = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "infra/docker-compose.yml") }
        .first { it.isFile }
        .readText()

    @Test
    fun `테스트에 넘어오는 Mongo와 Redis 이미지는 compose 파일의 태그와 같다`() {
        val mongo = System.getProperty("staygate.mongo.image")
        val redis = System.getProperty("staygate.redis.image")

        assertThat(mongo).startsWith("mongo:")
        assertThat(redis).startsWith("redis:")
        assertThat(compose).contains("image: $mongo", "image: $redis")
    }
}
