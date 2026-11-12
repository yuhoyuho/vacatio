package com.yuhoyuho.staygate.core.outbox

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.reservation.ReservationSource
import com.yuhoyuho.staygate.core.reservation.ReservationStore
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock

/**
 * fan-out 디스패처 (ADR 0008-1, 구현 명세 4.1). 도메인 트랜잭션 밖에서 outbox 이벤트를 대상별 전달 작업으로 나눈다.
 * - INVENTORY → 설정된 채널 전부 / RESERVATION → 채널 예약이면 그 채널 하나, API 예약이면 대상 없음 (ADR 0008-3)
 * - 모든 대상에 합친 뒤 이벤트를 처리 완료로 표시한다. 그 사이 죽어도 다시 처리하면 결과가 같다 (DeliveryStore.enqueue)
 * 테스트는 스케줄러를 끄고 [runOnce]를 직접 부른다.
 */
@Component
class OutboxDispatcher(
    private val mongoTemplate: MongoTemplate,
    private val deliveries: DeliveryStore,
    private val reservations: ReservationStore,
    private val channels: ChannelProperties,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
    @Value("\${staygate.outbox.dispatch-batch-size:500}") private val batchSize: Int,
) {
    @Scheduled(fixedDelayString = "\${staygate.outbox.dispatch-interval:200ms}")
    fun scheduled() {
        runOnce()
    }

    /** 처리한 이벤트 수. */
    fun runOnce(): Int {
        val events = mongoTemplate.find(
            Query(Criteria.where("dispatched").`is`(false)).with(Sort.by("occurredAt")).limit(batchSize),
            OutboxEvent::class.java,
        )
        events.forEach { event ->
            val now = clock.nowMillis()
            val type = event.aggregateType.toResourceType()
            destinations(event).forEach { destination ->
                deliveries.enqueue(destination, type, event.aggregateKey, event.aggregateVersion, event.occurredAt, now)
            }
            mongoTemplate.updateFirst(
                Query(Criteria.where("_id").`is`(event.eventId)),
                Update().set("dispatched", true).set("dispatchedAt", now),
                OutboxEvent::class.java,
            )
        }
        if (events.isNotEmpty()) meterRegistry.counter("staygate.outbox.dispatched").increment(events.size.toDouble())
        return events.size
    }

    private fun destinations(event: OutboxEvent): List<String> = when (event.aggregateType) {
        AggregateType.INVENTORY -> channels.names
        AggregateType.RESERVATION -> {
            val reservation = reservations.find(event.aggregateKey)
            if (reservation == null) {
                // 예약과 이벤트는 같은 트랜잭션에서 기록되므로 정상이라면 일어나지 않는다. 막지 않고 기록만 남긴다
                log.warn("예약 문서가 없는 outbox 이벤트 eventId={} reservationId={}", event.eventId, event.aggregateKey)
                emptyList()
            } else if (reservation.source == ReservationSource.CHANNEL && reservation.channel in channels.names) {
                listOf(reservation.channel!!)
            } else {
                emptyList()
            }
        }
    }

    private fun AggregateType.toResourceType() = when (this) {
        AggregateType.INVENTORY -> ResourceType.INVENTORY
        AggregateType.RESERVATION -> ResourceType.RESERVATION
    }

    private companion object {
        val log = LoggerFactory.getLogger(OutboxDispatcher::class.java)
    }
}
