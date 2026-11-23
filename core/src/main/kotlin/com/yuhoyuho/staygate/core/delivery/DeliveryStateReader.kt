package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.contracts.doorlock.CredentialState
import java.time.Instant
import com.yuhoyuho.staygate.core.inventory.InventoryDay
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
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

    /** 출입 권한 (ADR 0013-8). 도어락에 있어야 할 상태와 유효기간. */
    data class Credential(
        val credentialId: String,
        val deviceId: String,
        val state: CredentialState,
        val validFrom: Instant,
        val validUntil: Instant,
        override val version: Long,
    ) : LatestState
}

/**
 * 커밋된 최신 상태를 읽는다. 트랜잭션은 필요 없다: 읽은 뒤에 바뀌면 그 변경의 outbox 이벤트가 작업을 다시 연다.
 * 노출 재고는 [InventoryDay.exposedAvailable] (ADR 0008-8).
 */
@Component
class DeliveryStateReader(private val mongoTemplate: MongoTemplate) {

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
        val credentialJobs = jobs.filter { it.resourceType == ResourceType.CREDENTIAL }
        if (credentialJobs.isNotEmpty()) {
            val found = mongoTemplate.find(
                Query(Criteria.where("_id").`in`(credentialJobs.map { it.resourceKey })),
                com.yuhoyuho.staygate.core.credential.Credential::class.java,
            ).associateBy { it.credentialId }
            credentialJobs.forEach { job ->
                found[job.resourceKey]?.let {
                    result[job.deliveryJobId] = LatestState.Credential(it.credentialId, it.deviceId, it.desiredState, it.validFrom, it.validUntil, it.version)
                }
            }
        }
        return result
    }

    private fun split(resourceKey: String): Pair<String, String> {
        val i = resourceKey.lastIndexOf(':')
        return resourceKey.substring(0, i) to resourceKey.substring(i + 1)
    }

    private fun InventoryDay.toState() = LatestState.Inventory(roomTypeId, date, exposedAvailable(), version)

    /** 채널에는 객실 배정·체크인·체크아웃을 알리지 않는다. 채널 입장에서는 CONFIRMED다 (ADR 0013-7). */
    private fun Reservation.toState() = LatestState.Reservation(reservationId, externalReservationId, channelStatus(status).name, version)

    private fun channelStatus(status: ReservationStatus): ReservationStatus = when (status) {
        ReservationStatus.ASSIGNED, ReservationStatus.CHECKED_IN, ReservationStatus.CHECKED_OUT -> ReservationStatus.CONFIRMED
        else -> status
    }
}
