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
            val currentVersion = current?.let(appliedVersionOf) ?: 0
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
                    applied.incrementAndGet()
                    build()
                }
            }
        }
        return response
    }

    private fun inventoryKey(roomTypeId: String, date: String) = "$roomTypeId:$date"
}

/** 채널 8개의 수신 상태. `/admin/reset`은 시뮬레이터 재시작과 같은 효과다 (ADR 0008-4). */
@Component
class ChannelStore {
    private val channels = ConcurrentHashMap<String, ChannelState>()

    /** 알 수 없는 채널이면 null. */
    fun channel(name: String): ChannelState? =
        if (Channels.isKnown(name)) channels.computeIfAbsent(name) { ChannelState(it) } else null

    fun reset() = channels.clear()

    fun stats(): Map<String, ChannelStats> = Channels.ALL.associateWith { channel(it)!!.stats() }
}
