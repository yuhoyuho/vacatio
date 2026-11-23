package com.yuhoyuho.staygate.core.support

import com.yuhoyuho.staygate.channelsim.ChannelSimulatorApplication
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistrar
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * core 통합 테스트에서 채널 시뮬레이터를 같은 JVM에 랜덤 포트로 실제 기동한다 (ADR 0008-5, 구현 명세 8.3).
 * 메서드 호출이 아니라 실제 HTTP라서 타임아웃·응답 유실이 재현된다. 별도 프로세스 검증은 실험 스크립트·CI가 맡는다.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Import(ChannelSimulatorTestConfig::class)
annotation class WithChannelSimulator

/** 기동한 시뮬레이터. [context]는 시뮬레이터 앱의 컨텍스트이고 core 컨텍스트와 별개다. */
class ChannelSimulator(val context: ConfigurableApplicationContext) : AutoCloseable {
    val port: Int = (context as WebServerApplicationContext).webServer!!.port
    val baseUrl = "http://localhost:$port"
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    /** 장애 설정 해제 + 상태·통계 초기화 (시뮬레이터 재시작 흉내). */
    fun reset() {
        send("DELETE", "/admin/faults")
        send("POST", "/admin/reset")
    }

    fun send(method: String, path: String, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    /** 시뮬레이터가 채널 역할로 부를 core 주소 (core가 랜덤 포트로 뜨는 모델 B 테스트). */
    fun pointTo(corePort: Int) {
        check(send("PUT", "/admin/core", """{"baseUrl":"http://localhost:$corePort"}""").statusCode() == 200) { "core 주소 설정 실패" }
    }

    override fun close() = context.close()
}

@TestConfiguration(proxyBeanMethods = false)
class ChannelSimulatorTestConfig {

    @Bean(destroyMethod = "close")
    fun channelSimulator(): ChannelSimulator = ChannelSimulator(
        // properties()는 기본값(가장 낮은 우선순위)이라 channel-simulator.yml의 server.port: 8081에 진다 → 명령줄 인자로 넘긴다
        SpringApplicationBuilder(ChannelSimulatorApplication::class.java).run(
            "--spring.config.name=${ChannelSimulatorApplication.CONFIG_NAME}",
            "--server.port=0",
            // 모델 B 채널 (ADR 0012-1). 모델 A 전달 테스트에는 영향이 없다 (book-b·REJECTING 처리만 바뀐다)
            "--channelsim.model-b=airbnb,booking",
            "--channelsim.webhook-retry-backoff=20ms",
            // core 테스트 클래스패스에 있는 Mongo·Redis 자동 설정이 시뮬레이터에 끼어들지 않게 한다 (시뮬레이터는 메모리만 쓴다)
            "--spring.autoconfigure.exclude=" + EXCLUDED_AUTO_CONFIGURATIONS.joinToString(","),
        ),
    )

    @Bean
    fun channelSimulatorProperties(simulator: ChannelSimulator) = DynamicPropertyRegistrar { registry ->
        registry.add("staygate.channels.base-url") { simulator.baseUrl }
    }

    companion object {
        /** 도어락 시뮬레이터(DoorlockSimulatorTestConfig)도 같은 목록을 쓴다. */
        val EXCLUDED_AUTO_CONFIGURATIONS = listOf(
            "org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.MongoReactiveAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.health.MongoHealthContributorAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.health.MongoReactiveHealthContributorAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.metrics.MongoMetricsAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoReactiveAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoReactiveRepositoriesAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoRepositoriesAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.DataRedisRepositoriesAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.health.DataRedisHealthContributorAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.health.DataRedisReactiveHealthContributorAutoConfiguration",
            "org.springframework.boot.data.redis.autoconfigure.observation.LettuceObservationAutoConfiguration",
        )
    }
}
