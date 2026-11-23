package com.yuhoyuho.staygate.core.outbox

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.contracts.doorlock.DoorlockApiPaths
import com.yuhoyuho.staygate.core.doorlock.DoorlockProperties
import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationSource
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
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
    private val doorlock: DoorlockProperties,
    @Value("\${staygate.outbox.dispatch-batch-size:300}") private val batchSize: Int,
    @Value("\${staygate.outbox.dispatch-pipeline:4}") private val pipeline: Int = 4,
) : DisposableBean {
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

    /**
     * 파이프라인 (ADR 0010 U0-6 재검토): 1회 처리(enqueue·mark 0.5~0.9초) 동안 새 이벤트가 다음 회차를 기다리지 않게
     * 앞 배치가 끝나기 전에 다음 배치를 읽어 최대 [pipeline]개를 겹쳐 처리한다.
     * - 처리 중인 이벤트 id는 [inFlight]에 두고 조회에서 뺀다 → 한 프로세스 안에서 같은 이벤트를 두 배치가 처리하지 않는다
     * - 겹친 배치가 같은 리소스를 담아 순서가 바뀌어 끝나도 enqueue는 `$max`·`$min`만 쓰므로 결과가 같다 (여러 프로세스가 돌 때와 같은 조건)
     */
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val slots = Semaphore(pipeline.coerceAtLeast(1))
    private val pool = Executors.newFixedThreadPool(pipeline.coerceAtLeast(1)) { r -> Thread(r, "outbox-dispatch").apply { isDaemon = true } }

    @Scheduled(fixedDelayString = "\${staygate.outbox.dispatch-interval:100ms}")
    fun scheduled() {
        pump()
    }

    /**
     * 빈 자리만큼 배치를 읽어 처리를 시작하고 그 작업들을 돌려준다 (기다리지 않는다).
     * 이번 호출에서 넘긴 이벤트는 처리가 실패해 [inFlight]에서 빠져도 이번 호출 안에서는 다시 읽지 않는다.
     */
    fun pump(): List<Future<Int>> {
        val taken = mutableSetOf<String>()
        val started = mutableListOf<Future<Int>>()
        while (slots.tryAcquire()) {
            val events = try {
                find(inFlight + taken)
            } catch (e: RuntimeException) {
                slots.release()
                throw e
            }
            if (events.isEmpty()) {
                slots.release()
                break
            }
            val ids = events.map { it.eventId }
            taken += ids
            inFlight += ids
            // 종료 중(destroy 뒤)에는 풀이 작업을 거절한다 → 잡아 둔 자리와 처리 중 표시를 돌려준다 (코드 리뷰)
            if (pool.isShutdown) {
                inFlight -= ids.toSet()
                slots.release()
                break
            }
            started += pool.submit<Int> {
                try {
                    process(events)
                } catch (e: RuntimeException) {
                    log.warn("디스패치 배치 실패, 다음 조회에서 다시 시도한다 events={}", events.size, e)
                    throw e
                } finally {
                    inFlight -= ids.toSet()
                    slots.release()
                }
            }
        }
        return started
    }

    /**
     * 동기 1회 실행 (테스트·운영 도구용). 처리한 이벤트 수. 파이프라인이 처리 중인 이벤트는 건드리지 않는다.
     * 배치 안에서 같은 리소스의 이벤트를 먼저 합치고(목표 버전 = 최대, 기준 시각 = 가장 이른 발생 시각)
     * 대상별 upsert를 bulk 한 번으로 보낸다. 실험(50 VU)에서 이벤트마다 순차 upsert 8회로는 이벤트 생성 속도를 따라가지 못했다.
     */
    fun runOnce(): Int {
        val events = find(inFlight.toSet())
        if (events.isEmpty()) return 0
        return process(events)
    }

    private fun find(excluded: Set<String>): List<OutboxEvent> = step("find") {
        val criteria = Criteria.where("dispatched").`is`(false)
        if (excluded.isNotEmpty()) criteria.and("_id").nin(excluded)
        mongoTemplate.find(Query(criteria).with(Sort.by("occurredAt")).limit(batchSize), OutboxEvent::class.java)
    }

    private fun process(events: List<OutboxEvent>): Int {
        val started = System.nanoTime()
        try {
            return dispatch(events)
        } finally {
            round.record(System.nanoTime() - started, TimeUnit.NANOSECONDS)
            roundEvents.record(events.size.toDouble())
        }
    }

    override fun destroy() {
        pool.shutdown()
        if (!pool.awaitTermination(5, TimeUnit.SECONDS)) pool.shutdownNow()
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
            // 모델 B 확보 실패 보류(PENDING_REVIEW)는 채널에 보내지 않는다 (ADR 0012-6). 채널 입장에서 이 예약은 이미 확정이다.
            // 뒤이은 수용(CONFIRMED)·거절(REJECTING) 이벤트가 오면 그 버전으로 작업이 생긴다
            // 객실 배정·체크인·체크아웃도 채널에 보내지 않는다 (ADR 0013-7). 객실·출입은 내부 운영 정보다
            if (aggregateType == AggregateType.RESERVATION && group.all { it.type in UNSENT_RESERVATION_STATUSES }) return@flatMap emptyList()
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
        // 출입 권한은 도어락 게이트웨이 하나로 보낸다 (ADR 0013-8). 꺼져 있으면 대상 없음 (처리 완료로만 표시)
        AggregateType.CREDENTIAL -> listOfNotNull(DoorlockApiPaths.DESTINATION.takeIf { doorlock.enabled })
    }

    private fun AggregateType.toResourceType() = when (this) {
        AggregateType.INVENTORY -> ResourceType.INVENTORY
        AggregateType.RESERVATION -> ResourceType.RESERVATION
        AggregateType.CREDENTIAL -> ResourceType.CREDENTIAL
    }

    private companion object {
        val UNSENT_RESERVATION_STATUSES = setOf("PENDING_REVIEW", "ASSIGNED", "CHECKED_IN", "CHECKED_OUT")
        val log = LoggerFactory.getLogger(OutboxDispatcher::class.java)
    }
}
