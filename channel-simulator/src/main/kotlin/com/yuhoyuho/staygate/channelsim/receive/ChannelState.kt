package com.yuhoyuho.staygate.channelsim.receive

import com.yuhoyuho.staygate.contracts.channel.ApplyResponse
import com.yuhoyuho.staygate.contracts.channel.ApplyResult
import com.yuhoyuho.staygate.contracts.channel.Channels
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import com.yuhoyuho.staygate.contracts.channel.InventoryEntry
import com.yuhoyuho.staygate.contracts.channel.ReservationEntry
import com.yuhoyuho.staygate.contracts.channel.ReservationStatusCommand
import org.springframework.stereotype.Component
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class ChannelStats(val applied: Long, val replayed: Long, val stale: Long, val duplicateApplies: Long)

/**
 * 채널 하나의 수신 상태 (구현 명세 5.1). 리소스 키마다 원자적으로 판정한다 (`ConcurrentHashMap.compute`).
 * 1. 같은 commandId가 저장돼 있으면 저장된 응답을 `replayed=true`로 돌려준다 (상태 변화 0)
 * 2. `version <= lastAppliedVersion` → STALE
 * 3. 아니면 적용하고 `lastAppliedVersion = version`
 *
 * commandId는 리소스 키를 포함한 해시라(contracts CommandIds) 같은 commandId는 항상 같은 리소스 키의 compute 안에서 판정된다.
 */
class ChannelState(val name: String, private val commandCapacity: Int = 100_000) {

    private val inventory = ConcurrentHashMap<String, InventoryEntry>()
    private val reservations = ConcurrentHashMap<String, ReservationEntry>()

    // commandId → 응답. 메모리 상한을 둔 LRU (밀려난 commandId의 재전송은 버전 규칙으로 STALE이 된다)
    private val results: MutableMap<String, ApplyResponse> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ApplyResponse>(1024, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ApplyResponse>) = size > commandCapacity
        },
    )

    // (리소스, 버전)을 두 번 적용하면 버그다. 검증용으로 센다
    private val appliedVersions = ConcurrentHashMap.newKeySet<String>()

    private val applied = AtomicLong()
    private val replayed = AtomicLong()
    private val stale = AtomicLong()
    private val duplicateApplies = AtomicLong()

    // 리소스마다 마지막으로 적용한 commandId (채널 자체 판매가 그 응답을 잊게 하려고 둔다)
    private val lastApplied = ConcurrentHashMap<String, String>()

    /** [sellLocally]와 같은 잠금: "모든 날짜 1 이상" 확인과 감소 사이에 core 명령이 끼어들어 음수 노출값이 생기지 않게 한다. */
    @Synchronized
    fun applyInventory(roomTypeId: String, date: String, command: InventoryCommand): ApplyResponse {
        val key = inventoryKey(roomTypeId, date)
        return apply(inventory, key, "INVENTORY:$key", command.commandId, command.version, { it.appliedVersion }) {
            InventoryEntry(roomTypeId, date, command.available, command.version)
        }
    }

    fun applyReservation(reservationId: String, command: ReservationStatusCommand): ApplyResponse =
        apply(reservations, reservationId, "RESERVATION:$reservationId", command.commandId, command.version, { it.appliedVersion }) {
            ReservationEntry(reservationId, command.externalReservationId, command.status, command.version)
        }

    fun inventory(roomTypeId: String, date: String): InventoryEntry? = inventory[inventoryKey(roomTypeId, date)]

    /**
     * 모델 B 판매 (구현 명세 6절): 모든 숙박일의 노출값이 1 이상이면 한꺼번에 1씩 줄이고 true. 하나라도 없거나 0이면 아무것도 바꾸지 않는다.
     *
     * 채널 자체 판매로 바뀐 값은 어떤 core 버전과도 맞지 않는다 → 반영 버전을 "모름(-1)"으로 둔다 (ADR 0012-14).
     * - 그대로 두면 같은 버전·다른 값이 되어 대사가 corrupt로만 세고 고치지 않는다 (ADR 0008-9). 판매가 core 재고를 바꾸지 않는 경우
     *   (PENDING_REVIEW, 취소가 먼저 도착, 판매 직후 취소)에는 core가 새 버전을 보낼 일도 없어 불일치가 영구히 남는다
     * - -1이면 대사가 뒤처짐으로 보고 다시 열어 워커가 최신 값을 보낸다. 시뮬레이터 재시작으로 상태를 잃은 경우와 같은 복구 경로다
     * - 그 버전의 적용 기록과 저장된 응답도 지운다: core는 같은 버전을 같은 commandId로 다시 보내므로(CommandIds), 응답이 남아 있으면
     *   replayed로 돌려줄 뿐 값을 바꾸지 않는다 (코드 리뷰). 다시 받는 것은 상태를 잃은 뒤의 재수신이지 같은 명령의 중복 적용이 아니다
     */
    @Synchronized
    fun sellLocally(roomTypeId: String, dates: List<String>): Boolean {
        val keys = dates.map { inventoryKey(roomTypeId, it) }
        if (keys.any { (inventory[it]?.available ?: 0) < 1 }) return false
        keys.forEach { key ->
            inventory.computeIfPresent(key) { _, entry ->
                appliedVersions.remove("INVENTORY:$key@${entry.appliedVersion}")
                lastApplied.remove("INVENTORY:$key")?.let(results::remove)
                entry.copy(available = entry.available - 1, appliedVersion = UNKNOWN_VERSION)
            }
        }
        return true
    }

    fun inventory(): List<InventoryEntry> = inventory.values.sortedWith(compareBy({ it.roomTypeId }, { it.date }))

    fun reservation(reservationId: String): ReservationEntry? = reservations[reservationId]

    fun stats() = ChannelStats(applied.get(), replayed.get(), stale.get(), duplicateApplies.get())

    private fun <T : Any> apply(
        map: ConcurrentHashMap<String, T>,
        mapKey: String,
        auditKey: String,
        commandId: String,
        version: Long,
        appliedVersionOf: (T) -> Long,
        build: () -> T,
    ): ApplyResponse {
        lateinit var response: ApplyResponse
        map.compute(mapKey) { _, current ->
            val stored = results[commandId]
            // 반영한 적 없음은 -1: 시드 재고(version 0)도 첫 명령이면 적용한다 (대사가 초기 재고를 노출시킨다)
            val currentVersion = current?.let(appliedVersionOf) ?: -1
            when {
                stored != null -> {
                    response = stored.copy(replayed = true)
                    replayed.incrementAndGet()
                    current
                }
                version <= currentVersion -> {
                    response = ApplyResponse(ApplyResult.STALE, currentVersion)
                    results[commandId] = response
                    stale.incrementAndGet()
                    current
                }
                else -> {
                    if (!appliedVersions.add("$auditKey@$version")) duplicateApplies.incrementAndGet()
                    response = ApplyResponse(ApplyResult.APPLIED, version)
                    results[commandId] = response
                    lastApplied[auditKey] = commandId
                    applied.incrementAndGet()
                    build()
                }
            }
        }
        return response
    }

    private fun inventoryKey(roomTypeId: String, date: String) = "$roomTypeId:$date"

    private companion object {
        const val UNKNOWN_VERSION = -1L
    }
}

/** 채널 8개의 수신 상태. `/admin/reset`은 시뮬레이터 재시작과 같은 효과다 (ADR 0008-4). */
@Component
class ChannelStore {
    private val channels = ConcurrentHashMap<String, ChannelState>()

    /** 알 수 없는 채널이면 null. */
    fun channel(name: String): ChannelState? =
        if (Channels.isKnown(name)) channels.computeIfAbsent(name) { ChannelState(it) } else null

    fun reset() = channels.clear()
}
