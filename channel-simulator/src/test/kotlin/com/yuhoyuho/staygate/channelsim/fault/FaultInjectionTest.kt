package com.yuhoyuho.staygate.channelsim.fault

import com.yuhoyuho.staygate.channelsim.ChannelSimulatorApplication
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment
import org.springframework.boot.test.web.server.LocalServerPort
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration

/**
 * 장애 주입 (구현 명세 5.2). 실제 HTTP 타임아웃이 필요해서 랜덤 포트 + 짧은 지연으로 재현한다.
 * 클라이언트 읽기 타임아웃 300ms, 시뮬레이터 지연 800ms (core 기본값 2s / 3s의 축소판).
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = ["spring.config.name=${ChannelSimulatorApplication.CONFIG_NAME}"],
)
class FaultInjectionTest(@LocalServerPort private val port: Int) {

    private val http = HttpClient.newHttpClient()

    private fun send(method: String, path: String, body: String? = null, timeout: Duration = Duration.ofSeconds(10)): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI.create("http://localhost:$port$path"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun faults(channel: String, json: String) = assertThat(send("PUT", "/admin/faults/$channel", json).statusCode()).isEqualTo(200)

    private fun putInventory(commandId: String, available: Int, version: Long, channel: String = "naver", timeout: Duration = Duration.ofSeconds(10)) =
        send("PUT", "/channels/$channel/inventory/rt-1/2026-12-24", """{"commandId":"$commandId","available":$available,"version":$version}""", timeout)

    private fun exposed(channel: String = "naver"): String? =
        send("GET", "/channels/$channel/inventory/rt-1/2026-12-24").takeIf { it.statusCode() == 200 }?.body()

    /** 시뮬레이터의 실제 지연 작업이 끝나기를 기다린다 (시간 경과 흉내가 아니다). */
    private fun eventually(timeout: Duration = Duration.ofSeconds(5), condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "$timeout 안에 조건이 만족되지 않았습니다" }
            Thread.sleep(20)
        }
    }

    @BeforeEach
    fun reset() {
        send("DELETE", "/admin/faults")
        send("POST", "/admin/reset")
    }

    @Test
    fun `실패 주입은 즉시 500을 돌려주고 상태를 바꾸지 않는다`() {
        faults("naver", """{"failureRate":1.0}""")

        assertThat(putInventory("c1", 3, 1).statusCode()).isEqualTo(500)
        assertThat(exposed()).isNull()
    }

    @Test
    fun `계약 오류 주입은 400을 돌려주고 상태를 바꾸지 않는다`() {
        faults("naver", """{"rejectRate":1.0}""")

        assertThat(putInventory("c1", 3, 1).statusCode()).isEqualTo(400)
        assertThat(exposed()).isNull()
    }

    @Test
    fun `타임아웃 주입은 클라이언트 타임아웃보다 오래 끌고 상태를 바꾸지 않는다`() {
        faults("naver", """{"timeoutRate":1.0,"timeoutDelayMs":800}""")

        assertThatThrownBy { putInventory("c1", 3, 1, timeout = Duration.ofMillis(300)) }.isInstanceOf(HttpTimeoutException::class.java)
        Thread.sleep(800) // 시뮬레이터 쪽 지연이 끝난 뒤에도 적용되지 않았는지 본다
        assertThat(exposed()).isNull()
    }

    @Test
    fun `응답 유실 주입은 적용한 뒤 응답만 늦춰 클라이언트가 타임아웃을 받는다`() {
        faults("naver", """{"responseLossRate":1.0,"lossDelayMs":800}""")

        assertThatThrownBy { putInventory("c1", 3, 1, timeout = Duration.ofMillis(300)) }.isInstanceOf(HttpTimeoutException::class.java)

        // 처리는 됐는데 응답만 유실된 상태 → 같은 commandId 재시도는 저장된 결과를 돌려준다 (PLAN 5.4 "응답 유실")
        assertThat(exposed()).contains("\"appliedVersion\":1")
        send("DELETE", "/admin/faults")
        val retry = putInventory("c1", 3, 1)
        assertThat(retry.statusCode()).isEqualTo(200)
        assertThat(retry.body()).contains("\"replayed\":true")
    }

    @Test
    fun `지연 적용 주입은 지금은 500을 주고 나중에 그 명령을 적용한다`() {
        faults("naver", """{"delayedApplyRate":1.0,"applyDelayMs":300}""")

        assertThat(putInventory("c1", 3, 1).statusCode()).isEqualTo(500)
        assertThat(exposed()).isNull()

        eventually { exposed()?.contains("\"appliedVersion\":1") == true }
    }

    @Test
    fun `늦게 도착한 오래된 명령은 그 사이 반영된 최신 값을 되돌리지 못한다`() {
        // 순서 역전 재현: v1이 지연되는 동안 v2가 먼저 반영된다 → 뒤늦은 v1은 STALE
        faults("naver", """{"delayedApplyRate":1.0,"applyDelayMs":300}""")
        putInventory("c1", 3, 1)
        send("DELETE", "/admin/faults")
        assertThat(putInventory("c2", 2, 2).statusCode()).isEqualTo(200)

        eventually { send("GET", "/admin/stats").body().contains("\"stale\":1") }
        assertThat(exposed()).contains("\"available\":2").contains("\"appliedVersion\":2")
    }

    @Test
    fun `채널 재고 조회도 실패 장애를 받지만 관리용 조회는 장애 없이 실제 상태를 보여준다`() {
        putInventory("c1", 3, 1)
        faults("naver", """{"failureRate":1.0}""")

        // 대사는 채널의 공개 조회를 쓴다 → 장애를 그대로 겪는다
        assertThat(send("GET", "/channels/naver/inventory").statusCode()).isEqualTo(500)
        // 독립 검사기는 관리용 조회로 시뮬레이터의 실제 상태를 읽는다 → 판정이 장애에 흔들리지 않는다
        val admin = send("GET", "/admin/channels/naver/inventory")
        assertThat(admin.statusCode()).isEqualTo(200)
        assertThat(admin.body()).contains("\"available\":3")
    }

    @Test
    fun `한 채널의 장애는 다른 채널에 영향을 주지 않는다`() {
        faults("naver", """{"failureRate":1.0}""")

        assertThat(putInventory("c1", 3, 1, channel = "naver").statusCode()).isEqualTo(500)
        assertThat(putInventory("c1", 3, 1, channel = "agoda").statusCode()).isEqualTo(200)
    }

    @Test
    fun `전체 채널에 한 번에 장애를 설정할 수 있다`() {
        faults("*", """{"failureRate":1.0}""")

        assertThat(putInventory("c1", 3, 1, channel = "agoda").statusCode()).isEqualTo(500)
        assertThat(putInventory("c1", 3, 1, channel = "trip").statusCode()).isEqualTo(500)
    }

    @Test
    fun `시드를 고정하면 같은 확률 설정에서 같은 장애 순서가 재현된다`() {
        fun run(): List<Int> {
            send("PUT", "/admin/faults/seed", """{"seed":7}""")
            faults("naver", """{"failureRate":0.5}""")
            return (1..30).map { putInventory("c$it", 1, it.toLong()).statusCode() }
        }

        val first = run()
        send("POST", "/admin/reset")
        val second = run()

        assertThat(first).isEqualTo(second).contains(200, 500)
    }

    @Test
    fun `주입한 장애는 종류별로 통계에 남는다`() {
        faults("naver", """{"failureRate":1.0}""")
        putInventory("c1", 3, 1)
        putInventory("c2", 3, 2)

        assertThat(send("GET", "/admin/stats").body()).contains("\"FAIL\":2")
    }

    @Test
    fun `잘못된 확률 값은 400이고 알 수 없는 채널은 404다`() {
        assertThat(send("PUT", "/admin/faults/naver", """{"failureRate":1.5}""").statusCode()).isEqualTo(400)
        assertThat(send("PUT", "/admin/faults/naver", """{"failureRate":0.6,"timeoutRate":0.6}""").statusCode()).isEqualTo(400)
        assertThat(send("PUT", "/admin/faults/unknown", """{"failureRate":0.1}""").statusCode()).isEqualTo(404)
    }
}
