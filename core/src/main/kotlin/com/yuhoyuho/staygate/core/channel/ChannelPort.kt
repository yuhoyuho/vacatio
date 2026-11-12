package com.yuhoyuho.staygate.core.channel

import com.yuhoyuho.staygate.contracts.channel.ApplyResponse
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import com.yuhoyuho.staygate.contracts.channel.InventoryEntry
import com.yuhoyuho.staygate.contracts.channel.ReservationStatusCommand

/**
 * 채널로 상태를 보내는 포트 (PLAN 5.7). MVP는 유형 1 어댑터 하나이고, 유형 2·3은 같은 포트로 붙인다 (Phase 7).
 * 예외를 던지지 않고 결과로 돌려준다. 재시도·DLQ 판단은 전달 워커가 한다.
 */
interface ChannelPort {
    fun sendInventory(channel: String, roomTypeId: String, date: String, command: InventoryCommand): SendResult

    fun sendReservation(channel: String, reservationId: String, command: ReservationStatusCommand): SendResult

    /** 채널이 노출 중인 재고 전체 (대사용). */
    fun inventorySnapshot(channel: String): SnapshotResult
}

sealed interface SnapshotResult {
    data class Entries(val entries: List<InventoryEntry>) : SnapshotResult

    data class Failed(val kind: FailureKind, val detail: String) : SnapshotResult
}

sealed interface SendResult {
    /** 수신 측이 판정했다 (APPLIED 또는 STALE). 둘 다 `response.appliedVersion`까지 반영됐다는 뜻이다. */
    data class Acknowledged(val response: ApplyResponse) : SendResult

    data class Failed(val kind: FailureKind, val detail: String) : SendResult
}

/**
 * - TIMEOUT: 적용됐는지 모른다 → 같은 commandId 재시도로 해소 (응답 유실 포함)
 * - CONNECTION·SERVER_ERROR: 재시도
 * - CONTRACT_ERROR: 409가 아닌 4xx. 다시 보내도 같다 → 재시도 없이 DLQ (ADR 0008-7)
 */
enum class FailureKind(val retryable: Boolean) {
    TIMEOUT(true),
    CONNECTION(true),
    SERVER_ERROR(true),
    CONTRACT_ERROR(false),
}
