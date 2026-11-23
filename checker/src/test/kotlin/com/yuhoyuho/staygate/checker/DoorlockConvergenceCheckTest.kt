package com.yuhoyuho.staygate.checker

import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers
import java.net.InetSocketAddress

/**
 * 도어락 실제 상태 검사 (구현 명세 7절, ADR 0013). core 권한 문서와 도어락 시뮬레이터의 장애 없는 관리 조회를 직접 비교한다.
 * - doorlock-resurrection(안전성, 항상 0): 시뮬레이터 이력에 REVOKED → ACTIVE 적용이 있음
 * - doorlock-window(안전성, 항상 0): 도어락 권한의 유효기간이 core 권한과 다름, 또는 core가 모르는 활성 권한
 * - doorlock-convergence(수렴 후 판정): 도어락 상태·버전이 core 기대 상태와 다름
 * 시뮬레이터는 가짜 서버로 대신한다. 권한은 유효기간이 먼 미래라 "끝난 지 하루 지난 권한 제외" 범위 안에 있다.
 */
@Testcontainers(disabledWithoutDocker = true)
class DoorlockConvergenceCheckTest {

    @Volatile private var credentials = "[]"
    @Volatile private var resurrections = 0
    private lateinit var server: HttpServer

    private val from = "2099-12-24T06:00:00Z"
    private val until = "2099-12-26T02:00:00Z"

    @BeforeEach
    fun 초기화() {
        TestMongo.reset()
        server = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
            createContext("/admin/credentials") { ex -> respond(ex, credentials) }
            createContext("/admin/stats") { ex -> respond(ex, """{"resurrections":$resurrections}""") }
            start()
        }
        Seed().credential("a", "r1", "ACTIVE", 1, from, until).credential("b", "r2", "REVOKED", 2, from, until)
    }

    @AfterEach
    fun 정리() = server.stop(0)

    private fun respond(ex: com.sun.net.httpserver.HttpExchange, body: String) {
        val bytes = body.toByteArray()
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun entry(id: String, state: String, version: Long, validFrom: String = from, validUntil: String = until) =
        """{"credentialId":"$id","deviceId":"dl","state":"$state","appliedVersion":$version,"validFrom":"$validFrom","validUntil":"$validUntil"}"""

    private fun run(): List<Violation> {
        val base = "http://localhost:${server.address.port}"
        return SnapshotReader.read(TestMongo.client, TestMongo.DB) { ctx ->
            DoorlockSafetyCheck(base).run(ctx) + DoorlockConvergenceCheck(base).run(ctx)
        }
    }

    @Test
    fun `CLI 검사 목록은 모델 B·도어락 검사를 포함하고 도어락 주소가 있으면 시뮬레이터 검사를 더한다`() {
        // Phase 3까지 CLI(checksFor)는 phase1Checks만 써서 external-state를 돌리지 않았다 (Phase 4에서 발견해 고침)
        assertThat(checksFor(emptyMap()).map { it.name }).contains("external-state", "room-night-unique", "credential-desired")
            .doesNotContain("doorlock-safety", "doorlock-convergence")
        assertThat(checksFor(mapOf("STAYGATE_DOORLOCK_SIM_URL" to "http://localhost:8082")).map { it.name })
            .contains("doorlock-safety", "doorlock-convergence")
    }

    @Test
    fun `안전성 검사는 스냅샷 전에 읽은 도어락 상태로 판정한다 - 스냅샷 뒤 발급된 권한을 core가 모르는 권한으로 보지 않는다`() {
        // 실험에서 찾은 거짓 양성: Mongo 스냅샷 → (그 사이 배정·발급·전달) → 도어락 조회 순서면 새 권한이 "core가 모르는 활성 권한"으로 보였다.
        // 도어락을 먼저 읽으면, 거기 있는 권한은 그보다 먼저 커밋됐으므로 뒤의 스냅샷에 반드시 있다
        credentials = "[${entry("a:r1", "ACTIVE", 1)},${entry("b:r2", "REVOKED", 2)}]"
        val check = DoorlockSafetyCheck("http://localhost:${server.address.port}")
        check.prepare()
        credentials = "[${entry("a:r1", "ACTIVE", 1)},${entry("b:r2", "REVOKED", 2)},${entry("late:x", "ACTIVE", 1)}]" // 준비 뒤에 생긴 권한

        val violations = SnapshotReader.read(TestMongo.client, TestMongo.DB) { check.run(it) }

        assertThat(violations).isEmpty()
    }

    @Test
    fun `도어락이 core 기대 상태와 같으면 위반이 없다`() {
        credentials = "[${entry("a:r1", "ACTIVE", 1)},${entry("b:r2", "REVOKED", 2)}]"

        assertThat(run()).isEmpty()
    }

    @Test
    fun `도어락에 없거나 뒤처지거나 상태가 다르면 수렴 위반이다`() {
        credentials = "[${entry("b:r2", "ACTIVE", 1)}]" // a 없음, b는 회수가 아직 안 감

        assertThat(run().filter { it.check == "doorlock-convergence" }.map { it.key }).containsExactlyInAnyOrder("a:r1", "b:r2")
        assertThat(run().filter { it.check != "doorlock-convergence" }).isEmpty()
    }

    @Test
    fun `되살아난 권한이 한 번이라도 있으면 안전성 위반이다`() {
        credentials = "[${entry("a:r1", "ACTIVE", 1)},${entry("b:r2", "REVOKED", 2)}]"
        resurrections = 1

        assertThat(run().map { it.check }).containsExactly("doorlock-resurrection")
    }

    @Test
    fun `도어락 유효기간이 core와 다르거나 core가 모르는 활성 권한이 있으면 안전성 위반이다`() {
        credentials = "[${entry("a:r1", "ACTIVE", 1, validUntil = "2099-12-27T02:00:00Z")},${entry("b:r2", "REVOKED", 2)},${entry("stray:x", "ACTIVE", 1)}]"

        assertThat(run().filter { it.check == "doorlock-window" }.map { it.key }).containsExactlyInAnyOrder("a:r1", "stray:x")
    }
}
