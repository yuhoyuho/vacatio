package com.yuhoyuho.staygate.checker

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Testcontainers 테스트는 Docker가 없으면 건너뛰므로, 이미지 태그 전달은 Docker 없이 따로 확인한다.
 * Gradle(staygate.kotlin-conventions)이 infra/docker-compose.yml의 mongo 태그를 그대로 넘겨야 한다.
 */
class MongoImagePropertyTest {

    @Test
    fun `테스트에 넘어오는 Mongo 이미지는 compose 파일의 태그와 같다`() {
        val image = System.getProperty("staygate.mongo.image")
        val compose = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "infra/docker-compose.yml") }
            .first { it.isFile }
            .readText()

        assertThat(image).startsWith("mongo:")
        assertThat(compose).contains("image: $image")
    }
}
