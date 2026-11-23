package com.yuhoyuho.staygate.checker

import org.bson.Document
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Date

/** Phase 4 스키마 계약 (구현 명세 3절, ADR 0013). core 스키마를 바꾸면 같은 커밋에서 여기도 고친다. */
internal object DoorlockSchema {
    const val ROOMS = "rooms"
    const val ROOM_NIGHTS = "room_nights"
    const val CREDENTIALS = "credentials"

    /** 객실을 점유하는 상태 (배정 이후). 체크아웃 뒤에도 점유를 남긴다 (ADR 0013-13). */
    val OCCUPYING = setOf("ASSIGNED", "CHECKED_IN", "CHECKED_OUT")

    /** 활성 권한이 있어야 하는 상태. */
    val ADMITTING = setOf("ASSIGNED", "CHECKED_IN")

    private val ZONE: ZoneId = ZoneId.of("Asia/Seoul")

    /** 권한 유효기간 (PLAN 5.5): 체크인일 15:00 ~ 체크아웃일 11:00, 숙소 시간대. */
    fun validFrom(checkIn: String): Instant = LocalDate.parse(checkIn).atTime(LocalTime.of(15, 0)).atZone(ZONE).toInstant()

    fun validUntil(checkOut: String): Instant = LocalDate.parse(checkOut).atTime(LocalTime.of(11, 0)).atZone(ZONE).toInstant()
}

private fun Document.instant(field: String): Instant? = (get(field) as? Date)?.toInstant()

/** 같은 (roomId, date)를 두 문서 이상이 점유하면 배정 충돌이다 (고유 인덱스가 있어도 독립적으로 확인한다). */
internal object RoomNightUniqueCheck : Check {
    override val name = "room-night-unique"

    override fun run(context: SnapshotContext): List<Violation> =
        context.documents(DoorlockSchema.ROOM_NIGHTS).groupBy { "${it.getString("roomId")}:${it.getString("date")}" }
            .filterValues { it.size > 1 }
            .map { (key, docs) -> Violation(name, key, "같은 객실·날짜 점유 ${docs.size}건 예약=${docs.map { it.getString("reservationId") }}") }
}

/**
 * 배정과 점유의 일관성:
 * - 배정 이후 예약(ASSIGNED·CHECKED_IN·CHECKED_OUT)은 assignedNights마다 자기 roomId의 점유가 있고, 그 객실은 예약의 객실 타입이다
 * - 그 밖의 예약(취소 등)에는 점유가 없다
 */
internal object RoomAssignmentCheck : Check {
    override val name = "room-assignment"

    override fun run(context: SnapshotContext): List<Violation> {
        val rooms = context.documents(DoorlockSchema.ROOMS).associate { it.getString("_id") to it.getString("roomTypeId") }
        val nightsByReservation = context.documents(DoorlockSchema.ROOM_NIGHTS).groupBy { it.getString("reservationId") }
        return context.documents(Schema.RESERVATIONS).mapNotNull { r ->
            val id = r.get("_id").toString()
            val status = r.getString("status")
            val occupied = nightsByReservation[id].orEmpty()
            if (status !in DoorlockSchema.OCCUPYING) {
                return@mapNotNull if (occupied.isEmpty()) null else Violation(name, id, "$status 예약인데 객실 점유 ${occupied.size}건이 남아 있습니다")
            }
            val roomId = r.getString("roomId") ?: return@mapNotNull Violation(name, id, "$status 예약인데 roomId가 없습니다")
            val expected = r.getList("assignedNights", String::class.java).orEmpty().toSet()
            val actual = occupied.filter { it.getString("roomId") == roomId }.mapTo(mutableSetOf()) { it.getString("date") }
            when {
                expected.isEmpty() -> Violation(name, id, "$status 예약인데 assignedNights가 없습니다")
                actual != expected || occupied.size != expected.size -> Violation(name, id, "점유 $actual ≠ 배정 숙박일 $expected (객실 $roomId)")
                rooms[roomId] != r.getString("roomTypeId") -> Violation(name, id, "객실 $roomId 타입 ${rooms[roomId]} ≠ 예약 타입 ${r.getString("roomTypeId")}")
                else -> null
            }
        }
    }
}

/** 배정 보장 전제 (ADR 0013-3): 날짜별 재고 total ≤ 그 타입 객실 수. 객실이 하나도 없으면(도어락 미사용, Phase 1~3 데이터) 검사하지 않는다. */
internal object RoomsCapacityCheck : Check {
    override val name = "rooms-capacity"

    override fun run(context: SnapshotContext): List<Violation> {
        val rooms = context.documents(DoorlockSchema.ROOMS)
        if (rooms.isEmpty()) return emptyList()
        val counts = rooms.groupingBy { it.getString("roomTypeId") }.eachCount()
        return context.documents(Schema.INVENTORY_DAYS).mapNotNull { d ->
            val type = d.getString("roomTypeId")
            val total = (d.get("total") as Number).toInt()
            val capacity = counts[type] ?: 0
            if (total > capacity) Violation(name, "$type:${d.getString("date")}", "재고 total $total > 객실 $capacity") else null
        }
    }
}

/** 유효기간 밖 권한 0 (PLAN 6절 안전성): core 권한의 유효기간은 정확히 체크인 15:00 ~ 체크아웃 11:00이고, 예약의 객실과 같다. */
internal object CredentialWindowCheck : Check {
    override val name = "credential-window"

    override fun run(context: SnapshotContext): List<Violation> {
        val reservations = context.documents(Schema.RESERVATIONS).associateBy { it.get("_id").toString() }
        return context.documents(DoorlockSchema.CREDENTIALS).mapNotNull { c ->
            val id = c.getString("_id")
            val r = reservations[c.getString("reservationId")] ?: return@mapNotNull Violation(name, id, "예약이 없는 권한입니다")
            val from = DoorlockSchema.validFrom(r.getString("checkIn"))
            val until = DoorlockSchema.validUntil(r.getString("checkOut"))
            when {
                c.instant("validFrom") != from || c.instant("validUntil") != until ->
                    Violation(name, id, "유효기간 ${c.instant("validFrom")}~${c.instant("validUntil")} ≠ 숙박 $from~$until")
                r.getString("roomId") != null && r.getString("roomId") != c.getString("roomId") ->
                    Violation(name, id, "권한 객실 ${c.getString("roomId")} ≠ 예약 객실 ${r.getString("roomId")}")
                else -> null
            }
        }
    }
}

/** 기대 권한: 배정·숙박 중(ASSIGNED·CHECKED_IN)이면 활성 권한이 정확히 하나, 그 밖의 상태면 활성 권한 0. */
internal object CredentialDesiredCheck : Check {
    override val name = "credential-desired"

    override fun run(context: SnapshotContext): List<Violation> {
        val active = context.documents(DoorlockSchema.CREDENTIALS).filter { it.getString("desiredState") == "ACTIVE" }.groupBy { it.getString("reservationId") }
        return context.documents(Schema.RESERVATIONS).mapNotNull { r ->
            val id = r.get("_id").toString()
            val status = r.getString("status")
            val count = active[id].orEmpty().size
            when {
                status in DoorlockSchema.ADMITTING && count != 1 -> Violation(name, id, "$status 예약인데 활성 권한 ${count}건")
                status !in DoorlockSchema.ADMITTING && count > 0 -> Violation(name, id, "$status 예약인데 활성 권한 ${count}건")
                else -> null
            }
        }
    }
}

/** Mongo만 읽는 Phase 4 검사. 같은 트랜잭션에서 바뀌는 문서끼리라 트래픽 중에도 항상 성립해야 한다. */
val doorlockChecks: List<Check> = listOf(RoomNightUniqueCheck, RoomAssignmentCheck, RoomsCapacityCheck, CredentialWindowCheck, CredentialDesiredCheck)

/** 도어락 시뮬레이터의 장애 없는 관리 조회. 연결·응답 오류는 예외 (판정 불가). JSON은 드라이버 파서로 읽는다 (ADR 0005). */
private class DoorlockSimulatorClient(private val baseUrl: String) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

    fun credentials(): Map<String, Document> =
        Document.parse("""{"items":${get("/admin/credentials")}}""").getList("items", Document::class.java).associateBy { it.getString("credentialId") }

    fun resurrections(): Long = (Document.parse(get("/admin/stats")).get("resurrections") as Number).toLong()

    private fun get(path: String): String {
        val response = http.send(HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) { "도어락 시뮬레이터 조회 실패 $path HTTP ${response.statusCode()}" }
        return response.body()
    }
}

/**
 * 도어락 안전성 (모든 실행·트래픽 중에도 0, PLAN 6절):
 * - doorlock-resurrection: 같은 권한이 REVOKED였다가 ACTIVE로 적용된 적이 있음 (시뮬레이터 이력)
 * - doorlock-window: 도어락 권한의 유효기간이 core 권한과 다름, 또는 core가 모르는 활성 권한 (유효기간 밖 출입의 근원)
 */
class DoorlockSafetyCheck(simulatorBaseUrl: String) : Check {
    override val name = "doorlock-safety"
    private val client = DoorlockSimulatorClient(simulatorBaseUrl)

    // 스냅샷 전에 읽은 도어락 상태 (prepare). 스냅샷 뒤에 읽으면 그 사이 발급·전달된 권한이 "core가 모르는 권한"으로 보인다 (Phase 4 실험에서 발견)
    private var prepared: Pair<Map<String, Document>, Long>? = null

    override fun prepare() {
        prepared = client.credentials() to client.resurrections()
    }

    override fun run(context: SnapshotContext): List<Violation> {
        val (entries, resurrections) = prepared ?: (client.credentials() to client.resurrections())
        prepared = null
        val core = context.documents(DoorlockSchema.CREDENTIALS).associateBy { it.getString("_id") }
        val violations = mutableListOf<Violation>()
        resurrections.takeIf { it > 0 }?.let { violations += Violation("doorlock-resurrection", "doorlock", "되살아난 권한 ${it}건 (REVOKED → ACTIVE 적용)") }
        entries.forEach { (id, entry) ->
            val c = core[id]
            when {
                c == null -> if (entry.getString("state") == "ACTIVE") violations += Violation("doorlock-window", id, "core가 모르는 활성 권한 deviceId=${entry.getString("deviceId")}")
                Instant.parse(entry.getString("validFrom")) != c.instant("validFrom") || Instant.parse(entry.getString("validUntil")) != c.instant("validUntil") ->
                    violations += Violation("doorlock-window", id, "도어락 유효기간 ${entry.getString("validFrom")}~${entry.getString("validUntil")} ≠ core ${c.instant("validFrom")}~${c.instant("validUntil")}")
            }
        }
        return violations
    }
}

/**
 * 도어락 수렴 (PLAN 6절 "장애 해제 후 최종 정합성 100%"): 유효기간이 끝난 지 하루가 안 된 core 권한마다 도어락 상태 = desiredState,
 * 반영 버전 = version. 트래픽·장애 중 표본은 비율 기록용이고 판정은 수렴 후에 한다.
 */
class DoorlockConvergenceCheck(simulatorBaseUrl: String) : Check {
    override val name = "doorlock-convergence"
    private val client = DoorlockSimulatorClient(simulatorBaseUrl)

    override fun run(context: SnapshotContext): List<Violation> {
        val actual = client.credentials()
        val since = Instant.now().minus(Duration.ofDays(1))
        return context.documents(DoorlockSchema.CREDENTIALS).filter { (it.instant("validUntil") ?: Instant.MAX) > since }.mapNotNull { c ->
            val id = c.getString("_id")
            val state = c.getString("desiredState")
            val version = (c.get("version") as Number).toLong()
            val entry = actual[id] ?: return@mapNotNull Violation(name, id, "도어락에 없음 (core $state v$version)")
            val applied = (entry.get("appliedVersion") as Number).toLong()
            if (entry.getString("state") != state || applied != version) Violation(name, id, "도어락 ${entry.getString("state")} v$applied ≠ core $state v$version") else null
        }
    }
}
