package com.yuhoyuho.staygate.checker

import com.yuhoyuho.staygate.contracts.channel.Channels
import org.bson.Document
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * 채널 수렴 검사 (ADR 0008-10, 구현 명세 7절). Mongo `inventory_days`의 `max(0, total − held − confirmed)`와
 * 채널 8개가 노출 중인 재고를 키마다 비교한다. 없거나 다르면 위반이다.
 *
 * - core 코드도 core의 대사 결과도 쓰지 않는다. 시뮬레이터의 장애 없는 관리용 조회(`/admin/channels/{ch}/inventory`)로
 *   실제 노출 상태를 읽는다 (대사는 장애를 겪는 공개 조회를 쓴다)
 * - 시뮬레이터에 연결할 수 없으면 예외 → 판정 불가(종료 코드 2). "위반 없음"으로 끝나지 않는다
 * - Mongo는 스냅샷으로, 시뮬레이터는 그 직후에 읽는다. 트래픽 중에는 그 사이 변경만큼 불일치가 보이므로
 *   트래픽 중 표본은 비율 기록용이고, 판정은 트래픽 종료 후에 한다 (PLAN 6절)
 */
class ChannelConvergenceCheck(private val simulatorBaseUrl: String, val channels: List<String> = Channels.ALL) : Check {
    override val name = "channel-convergence"

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

    override fun run(context: SnapshotContext): List<Violation> {
        val expected = context.documents(Schema.INVENTORY_DAYS).associate {
            val key = "${it.getString("roomTypeId")}:${it.getString("date")}"
            key to (it.number("total") - it.number("held") - it.number("confirmed")).coerceAtLeast(0)
        }
        return channels.flatMap { channel ->
            val exposed = exposed(channel)
            expected.mapNotNull { (key, available) ->
                val actual = exposed[key]
                when {
                    actual == null -> Violation(name, "$channel:$key", "채널 노출 재고 없음 (core $available)")
                    actual != available -> Violation(name, "$channel:$key", "노출 $actual ≠ core $available")
                    else -> null
                }
            }
        }
    }

    /** 채널의 키 → 노출 재고. 연결·응답 오류는 예외로 올린다 (판정 불가). */
    private fun exposed(channel: String): Map<String, Long> {
        val request = HttpRequest.newBuilder(URI.create("$simulatorBaseUrl/admin/channels/$channel/inventory"))
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) { "시뮬레이터 조회 실패 channel=$channel HTTP ${response.statusCode()}" }
        // 드라이버의 JSON 파서를 쓴다 (checker는 Jackson 없이 드라이버만 쓴다, ADR 0005)
        val entries = Document.parse("""{"items":${response.body()}}""").getList("items", Document::class.java)
        return entries.associate { "${it.getString("roomTypeId")}:${it.getString("date")}" to it.number("available") }
    }

    private fun Document.number(field: String): Long = (get(field) as? Number)?.toLong() ?: error("$field 필드가 숫자가 아닙니다: ${get(field)}")
}

/**
 * 실행할 검사 목록. `STAYGATE_CHANNEL_SIM_URL`이 있으면 채널 수렴 검사를 더한다 (없으면 Phase 1 동작 그대로).
 * 검사할 채널은 `STAYGATE_CHANNELS`로 줄일 수 있다.
 */
internal fun checksFor(env: Map<String, String>): List<Check> =
    // 기본 목록은 registeredChecks(= consistencyChecks)다. Phase 3까지는 phase1Checks만 넣어 CLI가 external-state를 돌리지 않았다 (Phase 4에서 발견)
    registeredChecks + listOfNotNull(
        env["STAYGATE_CHANNEL_SIM_URL"]?.takeIf { it.isNotBlank() }?.let { ChannelConvergenceCheck(it.trimEnd('/'), channelsFrom(env)) },
    ) + doorlockSimulatorChecks(env)

/** `STAYGATE_DOORLOCK_SIM_URL`이 있으면 도어락 안전성·수렴 검사를 더한다 (ADR 0013). */
private fun doorlockSimulatorChecks(env: Map<String, String>): List<Check> =
    env["STAYGATE_DOORLOCK_SIM_URL"]?.takeIf { it.isNotBlank() }?.trimEnd('/')?.let { listOf(DoorlockSafetyCheck(it), DoorlockConvergenceCheck(it)) }.orEmpty()

/** `STAYGATE_CHANNELS`(쉼표 구분): core의 `staygate.channels.names`를 일부만 쓸 때 같은 목록을 준다. 없으면 8개 전부. */
private fun channelsFrom(env: Map<String, String>): List<String> =
    env["STAYGATE_CHANNELS"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() } ?: Channels.ALL
