package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.inventory.InventoryDay
import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationStore
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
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
class DeliveryStateReader(
    private val inventory: InventoryOperations,
    private val reservations: ReservationStore,
    private val mongoTemplate: MongoTemplate,
) {

    /** 잡은 작업들의 최신 상태를 종류마다 쿼리 한 번으로 읽는다. 키: deliveryJobId. 리소스가 없으면 값이 없다. */
    fun latestAll(jobs: List<OutboxDelivery>): Map<String, LatestState> {
        val result = mutableMapOf<String, LatestState>()
        val inventoryJobs = jobs.filter { it.resourceType == ResourceType.INVENTORY }
        if (inventoryJobs.isNotEmpty()) {
            val keys = inventoryJobs.map { split(it.resourceKey) }.distinct()
            val days = mongoTemplate.find(
                Query(Criteria().orOperator(keys.map { (rt, date) -> Criteria.where("roomTypeId").`is`(rt).and("date").`is`(date) })),
                InventoryDay::class.java,
            ).associateBy { "${it.roomTypeId}:${it.date}" }
            inventoryJobs.forEach { job ->
                days[job.resourceKey]?.let { result[job.deliveryJobId] = it.toState() }
            }
        }
        val reservationJobs = jobs.filter { it.resourceType == ResourceType.RESERVATION }
        if (reservationJobs.isNotEmpty()) {
            val found = mongoTemplate.find(
                Query(Criteria.where("_id").`in`(reservationJobs.map { it.resourceKey })),
                Reservation::class.java,
            ).associateBy { it.reservationId }
            reservationJobs.forEach { job -> found[job.resourceKey]?.let { result[job.deliveryJobId] = it.toState() } }
        }
        return result
    }

    private fun split(resourceKey: String): Pair<String, String> {
        val i = resourceKey.lastIndexOf(':')
        return resourceKey.substring(0, i) to resourceKey.substring(i + 1)
    }

    private fun InventoryDay.toState() = LatestState.Inventory(roomTypeId, date, (total - held - confirmed).coerceAtLeast(0), version)

    private fun Reservation.toState() = LatestState.Reservation(reservationId, externalReservationId, status.name, version)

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
