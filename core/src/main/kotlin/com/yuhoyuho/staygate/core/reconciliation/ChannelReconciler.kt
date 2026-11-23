package com.yuhoyuho.staygate.core.reconciliation

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.channel.ChannelPort
import com.yuhoyuho.staygate.core.channel.ChannelProperties
import com.yuhoyuho.staygate.core.channel.SnapshotResult
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.doorlock.DoorlockProperties
import com.yuhoyuho.staygate.core.inventory.InventoryDay
import com.yuhoyuho.staygate.core.outbox.DeliveryStore
import com.yuhoyuho.staygate.core.outbox.Reopen
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.annotation.Id
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.core.query.Query
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class ReconciliationTrigger { SCHEDULED, MANUAL }

/**
 * 채널 하나의 대사 결과 (구현 명세 7절 분류).
 * - missing: 채널에 키가 없음 (상태 유실, 또는 한 번도 보내지 않은 시드 재고)
 * - lagging: 채널 반영 버전 < core 버전
 * - corrupt: 버전은 같은데(또는 채널이 더 높은데) 값이 다름 — 자동 보정하지 않는다 (ADR 0008-9)
 */
data class ChannelResult(
    val channel: String,
    val checked: Int,
    val missing: Int,
    val lagging: Int,
    val corrupt: Int,
    val reopened: Int,
    val error: String? = null,
    /** 도어락 대사만: 도어락에만 있는 활성 권한 (core가 모르는 권한, 보고만 한다. ADR 0013) */
    val unknown: Int = 0,
)

@Document(ReconciliationRun.COLLECTION)
data class ReconciliationRun(
    @Id val runId: String,
    val trigger: ReconciliationTrigger,
    val startedAt: Instant,
    val finishedAt: Instant,
    val channels: List<ChannelResult>,
) {
    companion object {
        const val COLLECTION = "reconciliation_runs"
    }
}

@Configuration(proxyBeanMethods = false)
class ReconciliationSchema {
    @Bean
    fun reconciliationRunsSpec() = CollectionSpec(
        ReconciliationRun.COLLECTION,
        listOf(IndexModel(Indexes.descending("startedAt"), IndexOptions().name("ttl_started_at").expireAfter(7L, TimeUnit.DAYS))),
    )
}

/**
 * 채널 재고 대사 (PLAN 4절 `@Scheduled` 30초, 구현 명세 7절). core `inventory_days`와 채널 노출 재고를 비교해
 * 불일치한 리소스의 전달 작업을 다시 연다. **직접 보내지 않는다**: 전송 경로는 워커 하나뿐이다.
 * 채널마다 따로 처리한다 — 한 채널 조회 실패는 그 채널 결과의 error로 남고 다음 채널로 간다.
 */
@Component
class ChannelReconciler(
    private val mongoTemplate: MongoTemplate,
    private val channels: ChannelProperties,
    private val port: ChannelPort,
    private val deliveries: DeliveryStore,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
) {
    private val gauges = ConcurrentHashMap<String, AtomicLong>()

    @Scheduled(
        fixedDelayString = "\${staygate.reconciliation.channel-interval:30s}",
        initialDelayString = "\${staygate.reconciliation.initial-delay:5s}",
    )
    fun scheduled() {
        runOnce(ReconciliationTrigger.SCHEDULED)
    }

    @Synchronized
    fun runOnce(trigger: ReconciliationTrigger): ReconciliationRun {
        val startedAt = clock.nowMillis()
        // MVP 데이터량이라 전체를 읽는다. 날짜 범위 분할은 다음 단계 (구현 명세 12절 위험)
        val days = mongoTemplate.findAll(InventoryDay::class.java)
        val results = channels.names.map { reconcile(it, days) }
        val run = ReconciliationRun(UUID.randomUUID().toString(), trigger, startedAt, clock.nowMillis(), results)
        mongoTemplate.insert(run)
        return run
    }

    fun recent(limit: Int): List<ReconciliationRun> =
        mongoTemplate.find(Query().with(Sort.by(Sort.Direction.DESC, "startedAt")).limit(limit), ReconciliationRun::class.java)

    private fun reconcile(channel: String, days: List<InventoryDay>): ChannelResult {
        // 이 시각 뒤에 갱신된 전달 작업은 다시 열지 않는다 (스냅샷 뒤에 워커가 이미 반영했을 수 있다)
        val snapshotAt = clock.nowMillis()
        val snapshot = when (val result = port.inventorySnapshot(channel)) {
            is SnapshotResult.Entries -> result.entries.associateBy { "${it.roomTypeId}:${it.date}" }
            is SnapshotResult.Failed -> {
                log.warn("대사 조회 실패 channel={} {}: {}", channel, result.kind, result.detail)
                meterRegistry.counter("staygate.reconciliation.errors", "channel", channel).increment()
                return ChannelResult(channel, 0, 0, 0, 0, 0, "${result.kind}: ${result.detail}")
            }
        }
        var missing = 0
        var lagging = 0
        var corrupt = 0
        val toReopen = mutableListOf<Reopen>()
        days.forEach { day ->
            val key = "${day.roomTypeId}:${day.date}"
            val available = day.exposedAvailable()
            val exposed = snapshot[key]
            // 다시 열 때 기록할 "대상이 실제로 반영한 버전". null이면 다시 열지 않는다
            val sentVersion: Long? = when {
                exposed == null -> {
                    missing++
                    -1L
                }
                exposed.appliedVersion < day.version -> {
                    lagging++
                    exposed.appliedVersion
                }
                // 채널이 앞서 있다: days를 읽은 뒤의 변경이 이미 반영됐다 (트래픽 중 경합). 값 비교는 같은 버전끼리만 의미가 있다
                exposed.appliedVersion > day.version -> null
                exposed.available != available -> {
                    corrupt++
                    log.error(
                        "채널 노출 재고 불일치(같은 버전 다른 값, 자동 보정 안 함) channel={} key={} core={}@v{} channel={}@v{}",
                        channel, key, available, day.version, exposed.available, exposed.appliedVersion,
                    )
                    null
                }
                else -> null
            }
            if (sentVersion != null) toReopen += Reopen(key, day.version, sentVersion)
        }
        // 채널마다 bulk 한 번 (ADR 0010-4). 키마다 보내면 시드가 많은 실험(1,200일 × 8채널)에서 대사 한 번이 수 분 걸렸다
        val reopened = deliveries.reopenAll(channel, ResourceType.INVENTORY, toReopen, clock.nowMillis(), snapshotAt)
        gauge(channel, "missing").set(missing.toLong())
        gauge(channel, "lagging").set(lagging.toLong())
        gauge(channel, "corrupt").set(corrupt.toLong())
        if (reopened > 0) meterRegistry.counter("staygate.reconciliation.reopened", "channel", channel).increment(reopened.toDouble())
        return ChannelResult(channel, days.size, missing, lagging, corrupt, reopened)
    }

    private fun gauge(channel: String, kind: String): AtomicLong = gauges.computeIfAbsent("$channel:$kind") {
        val value = AtomicLong()
        meterRegistry.gauge("staygate.reconciliation.mismatches", listOf(Tag.of("channel", channel), Tag.of("kind", kind)), value) { it.get().toDouble() }
        value
    }

    private companion object {
        val log = LoggerFactory.getLogger(ChannelReconciler::class.java)
    }
}

/** 실험·테스트용 최소 운영 API (전체 운영자 API는 Phase 3, PLAN 5.8). */
@RestController
@RequestMapping("/admin/reconciliation-runs")
class ReconciliationController(
    private val reconciler: ChannelReconciler,
    private val doorlock: DoorlockReconciler,
    private val doorlockProperties: DoorlockProperties,
) {

    /** [target]: channels(기본) 또는 doorlock (ADR 0013). */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun run(@RequestParam(defaultValue = "channels") target: String): ReconciliationRun = when (target) {
        "channels" -> reconciler.runOnce(ReconciliationTrigger.MANUAL)
        "doorlock" -> {
            if (!doorlockProperties.enabled) throw StayGateException(ErrorCode.INVALID_REQUEST, "도어락 연동이 꺼져 있습니다 (staygate.doorlock.enabled=false)")
            doorlock.runOnce(ReconciliationTrigger.MANUAL)
        }
        // 오타가 조용히 채널 대사로 바뀌지 않게 거절한다 (코드 리뷰)
        else -> throw StayGateException(ErrorCode.INVALID_REQUEST, "알 수 없는 대사 대상: $target (channels 또는 doorlock)")
    }

    @GetMapping
    fun recent(@RequestParam(defaultValue = "20") limit: Int): List<ReconciliationRun> = reconciler.recent(limit.coerceIn(1, 200))
}
