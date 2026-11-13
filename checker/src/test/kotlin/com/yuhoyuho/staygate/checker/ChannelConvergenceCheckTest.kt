package com.yuhoyuho.staygate.checker

import com.sun.net.httpserver.HttpServer
import com.yuhoyuho.staygate.contracts.channel.Channels
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * 채널 수렴 검사 (ADR 0008-10, 구현 명세 7절): Mongo의 가용 재고와 채널 8개의 노출 재고를 직접 비교한다.
 * core 코드도 core의 대사 결과도 쓰지 않는다. 시뮬레이터는 가짜 서버로 대신한다.
 */
@Testcontainers(disabledWithoutDocker = true)
class ChannelConvergenceCheckTest {

    /** 채널 → JSON 배열 본문. 없으면 빈 배열. */
    private val exposed = ConcurrentHashMap<String, String>()
    private lateinit var server: HttpServer
    private lateinit var check: ChannelConvergenceCheck

    @BeforeEach
    fun 초기화() {
        TestMongo.reset()
        server = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
            createContext("/admin/channels/") { exchange ->
                val channel = exchange.requestURI.path.removePrefix("/admin/channels/").substringBefore('/')
                val bytes = (exposed[channel] ?: "[]").toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        check = ChannelConvergenceCheck("http://localhost:${server.address.port}")
    }

    @AfterEach
    fun 정리() = server.stop(0)

    private fun exposeEverywhere(available: Int, except: String? = null) =
        Channels.ALL.filter { it != except }.forEach { exposed[it] = entry(available) }

    private fun entry(available: Int) = """[{"roomTypeId":"deluxe","date":"2026-12-24","available":$available,"appliedVersion":3}]"""

    private fun violations() = SnapshotReader.read(TestMongo.client, TestMongo.DB) { check.run(it) }

    @Test
    fun `모든 채널이 core 가용 재고와 같은 값을 노출하면 위반이 없다`() {
        Seed().day("deluxe", "2026-12-24", total = 5, held = 1, confirmed = 1, version = 3)
        exposeEverywhere(available = 3)

        assertThat(violations()).isEmpty()
    }

    @Test
    fun `채널에 재고가 없으면 그 채널만 위반이다`() {
        Seed().day("deluxe", "2026-12-24", total = 5, held = 1, confirmed = 1, version = 3)
        exposeEverywhere(available = 3, except = "naver")

        assertThat(violations()).singleElement().satisfies({
            assertThat(it.check).isEqualTo("channel-convergence")
            assertThat(it.key).isEqualTo("naver:deluxe:2026-12-24")
            assertThat(it.detail).contains("없음")
        })
    }

    @Test
    fun `노출 값이 다르면 위반이다`() {
        Seed().day("deluxe", "2026-12-24", total = 5, held = 1, confirmed = 1, version = 3)
        exposeEverywhere(available = 3)
        exposed["agoda"] = entry(available = 4)

        assertThat(violations()).singleElement().satisfies({
            assertThat(it.key).isEqualTo("agoda:deluxe:2026-12-24")
            assertThat(it.detail).contains("노출 4").contains("core 3")
        })
    }

    @Test
    fun `초과 판매 상태라도 노출 재고는 0 미만으로 기대하지 않는다`() {
        Seed().day("deluxe", "2026-12-24", total = 1, held = 1, confirmed = 1, version = 2)
        exposeEverywhere(available = 0)

        assertThat(violations()).isEmpty()
    }

    @Test
    fun `시뮬레이터에 연결할 수 없으면 판정 불가로 종료 코드 2다`() {
        Seed().consistent("deluxe", "2026-12-24", total = 2, statuses = listOf("HOLD"))

        val code = runChecker(TestMongo.uri, phase1Checks + ChannelConvergenceCheck("http://localhost:1"))

        assertThat(code).isEqualTo(2)
    }

    @Test
    fun `시뮬레이터 주소가 없으면 채널 수렴 검사를 등록하지 않는다`() {
        assertThat(checksFor(emptyMap()).map { it.name }).doesNotContain("channel-convergence")
        assertThat(checksFor(mapOf("STAYGATE_CHANNEL_SIM_URL" to "http://localhost:8081")).map { it.name }).contains("channel-convergence")
    }

    @Test
    fun `STAYGATE_CHANNELS가 있으면 그 채널만 검사하고 없으면 8개 전부 검사한다`() {
        fun channelsOf(env: Map<String, String>) = checksFor(env).filterIsInstance<ChannelConvergenceCheck>().single().channels
        val url = "STAYGATE_CHANNEL_SIM_URL" to "http://localhost:8081"

        assertThat(channelsOf(mapOf(url, "STAYGATE_CHANNELS" to "naver, yanolja"))).containsExactly("naver", "yanolja")
        assertThat(channelsOf(mapOf(url))).isEqualTo(Channels.ALL)
    }
}
