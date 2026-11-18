package com.yuhoyuho.staygate.core.outbox

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationSource
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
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
import java.time.Duration
import java.util.concurrent.TimeUnit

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
    private val channels: ChannelProperties,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
    @Value("\${staygate.outbox.dispatch-batch-size:100}") private val batchSize: Int,
) {
    private val dispatchLag = Timer.builder("staygate.outbox.dispatch.lag").publishPercentileHistogram().register(meterRegistry)
    private val round = Timer.builder("staygate.outbox.dispatch.round").publishPercentileHistogram().register(meterRegistry)
    private val roundEvents = DistributionSummary.builder("staygate.outbox.dispatch.events").register(meterRegistry)
    private val steps = listOf("find", "owners", "enqueue", "mark").associateWith {
        Timer.builder("staygate.outbox.dispatch.step").tag("step", it).publishPercentileHistogram().register(meterRegistry)
    }

    /** 디스패처 1회 실행 안의 단계 시간 (Phase 3 U0: 1회 실행이 왜 긴지 나눠 본다). */
    private inline fun <T> step(name: String, block: () -> T): T {
        val started = System.nanoTime()
        try {
            return block()
        } finally {
            steps.getValue(name).record(System.nanoTime() - started, TimeUnit.NANOSECONDS)
        }
    }

    @Scheduled(fixedDelayString = "\${staygate.outbox.dispatch-interval:100ms}")
    fun scheduled() {
        // 배치가 가득 차 있으면 쌓인 이벤트가 더 있다 → 다음 주기를 기다리지 않고 이어서 처리한다 (상한 있음)
        var rounds = 0
        while (runOnce() >= batchSize && ++rounds < MAX_ROUNDS_PER_TICK) Unit
    }

    /**
     * 처리한 이벤트 수. 배치 안에서 같은 리소스의 이벤트를 먼저 합치고(목표 버전 = 최대, 기준 시각 = 가장 이른 발생 시각)
     * 대상별 upsert를 bulk 한 번으로 보낸다. 실험(50 VU)에서 이벤트마다 순차 upsert 8회로는 이벤트 생성 속도를 따라가지 못했다.
     */
    fun runOnce(): Int {
        val started = System.nanoTime()
        val events = step("find") {
            mongoTemplate.find(
                Query(Criteria.where("dispatched").`is`(false)).with(Sort.by("occurredAt")).limit(batchSize),
                OutboxEvent::class.java,
            )
        }
        if (events.isEmpty()) return 0
        try {
            return dispatch(events)
        } finally {
            round.record(System.nanoTime() - started, TimeUnit.NANOSECONDS)
            roundEvents.record(events.size.toDouble())
        }
    }

    private fun dispatch(events: List<OutboxEvent>): Int {
        val now = clock.nowMillis()
        // 단계별 지연 (Phase 3 U0): 이벤트 발생 → 디스패처가 읽음
        events.forEach { dispatchLag.record(Duration.between(it.occurredAt, now).coerceAtLeast(Duration.ZERO)) }
        // 예약 이벤트의 대상(소유 채널)을 정하려면 예약 문서가 필요하다 → 배치마다 $in 한 번으로 읽는다 (건마다 읽으면 디스패치 지연 p50 0.7초)
        val owners = step("owners") { reservationOwners(events.filter { it.aggregateType == AggregateType.RESERVATION }.map { it.aggregateKey }.distinct()) }
        val changes = events.groupBy { it.aggregateType to it.aggregateKey }.flatMap { (resource, group) ->
            val (aggregateType, key) = resource
            val version = group.maxOf { it.aggregateVersion }
            val occurredAt = group.minOf { it.occurredAt }
            destinations(aggregateType, key, group.first().eventId, owners).map { destination ->
                DeliveryChange(destination, aggregateType.toResourceType(), key, version, occurredAt)
            }
        }
        step("enqueue") { deliveries.enqueueAll(changes, now) }
        step("mark") {
            mongoTemplate.updateMulti(
                Query(Criteria.where("_id").`in`(events.map { it.eventId })),
                Update().set("dispatched", true).set("dispatchedAt", now),
                OutboxEvent::class.java,
            )
        }
        meterRegistry.counter("staygate.outbox.dispatched").increment(events.size.toDouble())
        return events.size
    }

    /** 예약 id → 소유 채널 (API 예약이면 null 값). 문서가 없으면 키가 없다. */
    private fun reservationOwners(ids: List<String>): Map<String, String?> {
        if (ids.isEmpty()) return emptyMap()
        return mongoTemplate.find(Query(Criteria.where("_id").`in`(ids)), Reservation::class.java)
            .associate { it.reservationId to it.channel?.takeIf { _ -> it.source == ReservationSource.CHANNEL } }
    }

    private fun destinations(type: AggregateType, key: String, eventId: String, owners: Map<String, String?>): List<String> = when (type) {
        AggregateType.INVENTORY -> channels.names
        AggregateType.RESERVATION -> {
            if (key !in owners) {
                // 예약과 이벤트는 같은 트랜잭션에서 기록되므로 정상이라면 일어나지 않는다. 막지 않고 기록만 남긴다
                log.warn("예약 문서가 없는 outbox 이벤트 eventId={} reservationId={}", eventId, key)
                emptyList()
            } else {
                listOfNotNull(owners[key]?.takeIf { it in channels.names })
            }
        }
    }

    private fun AggregateType.toResourceType() = when (this) {
        AggregateType.INVENTORY -> ResourceType.INVENTORY
        AggregateType.RESERVATION -> ResourceType.RESERVATION
    }

    private companion object {
        val log = LoggerFactory.getLogger(OutboxDispatcher::class.java)
        const val MAX_ROUNDS_PER_TICK = 20
    }
}
