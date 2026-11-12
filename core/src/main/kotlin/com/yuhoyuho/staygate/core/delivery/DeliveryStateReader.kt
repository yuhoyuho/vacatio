package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.reservation.ReservationStore
import org.springframework.stereotype.Component

/** 보내기 직전에 읽은 리소스의 최신 상태 (상태 기반 전송, ADR 0003-4). */
sealed interface LatestState {
    val version: Long

    data class Inventory(val roomTypeId: String, val date: String, val available: Int, override val version: Long) : LatestState

    data class Reservation(
        val reservationId: String,
        val externalReservationId: String?,
        val status: String,
        override val version: Long,
    ) : LatestState
}

/**
 * 커밋된 최신 상태를 읽는다. 트랜잭션은 필요 없다: 읽은 뒤에 바뀌면 그 변경의 outbox 이벤트가 작업을 다시 연다.
 * 노출 재고는 모델 A에서 모든 채널이 같은 `max(0, total − held − confirmed)`다 (ADR 0008-8).
 */
@Component
class DeliveryStateReader(private val inventory: InventoryOperations, private val reservations: ReservationStore) {

    fun latest(type: ResourceType, resourceKey: String): LatestState? = when (type) {
        ResourceType.INVENTORY -> {
            // resourceKey = "{roomTypeId}:{date}". 날짜에는 ':'가 없으므로 마지막 ':'로 나눈다
            val split = resourceKey.lastIndexOf(':')
            val roomTypeId = resourceKey.substring(0, split)
            val date = resourceKey.substring(split + 1)
            inventory.find(roomTypeId, StayDates.parse(date))?.let {
                LatestState.Inventory(roomTypeId, date, (it.total - it.held - it.confirmed).coerceAtLeast(0), it.version)
            }
        }
        ResourceType.RESERVATION -> reservations.find(resourceKey)?.let {
            LatestState.Reservation(it.reservationId, it.externalReservationId, it.status.name, it.version)
        }
    }
}
