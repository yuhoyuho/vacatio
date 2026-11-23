package com.yuhoyuho.staygate.core.support

import com.yuhoyuho.staygate.contracts.ChannelSignature
import com.yuhoyuho.staygate.contracts.doorlock.DoorlockApiPaths
import com.yuhoyuho.staygate.doorlocksim.DoorlockSimulatorApplication
import java.time.Instant
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistrar
import org.springframework.test.context.TestPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** core 통합 테스트에서 도어락 시뮬레이터를 같은 JVM에 랜덤 포트로 실제 기동한다 (채널 시뮬레이터와 같은 방식, ADR 0008-5). */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Import(DoorlockSimulatorTestConfig::class)
annotation class WithDoorlockSimulator

/** 도어락 전달 통합 테스트 = 실제 Mongo·Redis + 같은 JVM 도어락 시뮬레이터 + 짧은 HTTP 타임아웃 (응답 유실을 1초 타임아웃으로 재현). */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@IntegrationTest
@WithDoorlockSimulator
@TestPropertySource(properties = ["staygate.doorlock.read-timeout=1s", "staygate.doorlock.connect-timeout=1s"])
annotation class DoorlockDeliveryTest

class DoorlockSimulator(val context: ConfigurableApplicationContext) : AutoCloseable {
    val port: Int = (context as WebServerApplicationContext).webServer!!.port
    val baseUrl = "http://localhost:$port"
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val json = JsonMapper.builder().build()

    /** 장애 해제 + 상태·통계·지연 명령 초기화 (재시작 흉내). */
    fun reset() {
        send("DELETE", "/admin/faults")
        send("POST", "/admin/reset")
    }

    fun faults(settings: String) {
        check(send("PUT", "/admin/faults", settings).statusCode() == 200) { "장애 설정 실패: $settings" }
    }

    fun clearFaults() {
        send("DELETE", "/admin/faults")
    }

    /** 지연 적용 대기 명령을 지금 도착시킨다. */
    fun flushDelayed(): Int = json.readTree(send("POST", "/admin/delayed/flush").body()).get("ran").asInt()

    fun stats(): JsonNode = json.readTree(send("GET", "/admin/stats").body())

    /** 장애 없이 읽는 실제 권한 상태 (credentialId → 항목). */
    fun credentials(): Map<String, JsonNode> =
        json.readTree(send("GET", "/admin/credentials").body()).associateBy { it.get("credentialId").asString() }

    /** core를 거치지 않고 도어락에 직접 서명된 명령을 넣는다 (도어락에만 있는 권한을 만들 때). */
    fun putDirect(credentialId: String, body: String): HttpResponse<String> {
        val path = DoorlockApiPaths.credential(credentialId)
        val request = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header(DoorlockApiPaths.SIGNATURE_HEADER, ChannelSignature.sign("dev-only-doorlock-secret", "PUT", path, body, Instant.now().epochSecond))
            .PUT(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    fun access(deviceId: String, credentialId: String, at: String): JsonNode =
        json.readTree(send("POST", "/doorlock/devices/$deviceId/access", """{"credentialId":"$credentialId","at":"$at"}""").body())

    fun send(method: String, path: String, body: String? = null): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    override fun close() = context.close()
}

@TestConfiguration(proxyBeanMethods = false)
class DoorlockSimulatorTestConfig {

    @Bean(destroyMethod = "close")
    fun doorlockSimulator(): DoorlockSimulator = DoorlockSimulator(
        SpringApplicationBuilder(DoorlockSimulatorApplication::class.java).run(
            "--spring.config.name=${DoorlockSimulatorApplication.CONFIG_NAME}",
            "--server.port=0",
            "--spring.autoconfigure.exclude=" + ChannelSimulatorTestConfig.EXCLUDED_AUTO_CONFIGURATIONS.joinToString(","),
        ),
    )

    @Bean
    fun doorlockSimulatorProperties(simulator: DoorlockSimulator) = DynamicPropertyRegistrar { registry ->
        registry.add("staygate.doorlock.base-url") { simulator.baseUrl }
    }
}
