package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.contracts.channel.ChannelModel
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.credential.CredentialService
import com.yuhoyuho.staygate.core.review.ReviewItemStore
import com.yuhoyuho.staygate.core.review.ReviewResolution
import com.yuhoyuho.staygate.core.review.ReviewType
import com.yuhoyuho.staygate.core.room.RoomStore
import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.outbox.OutboxWriter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.FindAndModifyOptions
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** PLAN 5.2 상태 머신 허용표. 서비스의 조건부 갱신이 이 표의 일부를 구현한다. */
object ReservationTransitions {
    private val table: Map<ReservationStatus, Set<ReservationStatus>> = mapOf(
        ReservationStatus.HOLD to setOf(ReservationStatus.CONFIRMED, ReservationStatus.EXPIRED, ReservationStatus.CANCELLED),
        ReservationStatus.CONFIRMED to setOf(ReservationStatus.ASSIGNED, ReservationStatus.CANCELLED),
        ReservationStatus.ASSIGNED to setOf(ReservationStatus.CHECKED_IN, ReservationStatus.CANCELLED),
        ReservationStatus.CHECKED_IN to setOf(ReservationStatus.CHECKED_OUT),
        ReservationStatus.RECEIVED to setOf(ReservationStatus.CONFIRMED, ReservationStatus.PENDING_REVIEW),
        // 확보 실패로 보류 중인 예약을 채널이 취소하면 재고 이동 없이 CANCELLED (구현 명세 4.2)
        ReservationStatus.PENDING_REVIEW to setOf(ReservationStatus.CONFIRMED, ReservationStatus.REJECTING, ReservationStatus.CANCELLED),
        ReservationStatus.REJECTING to setOf(ReservationStatus.REJECTED),
    )

    fun allowed(from: ReservationStatus, to: ReservationStatus): Boolean = to in table[from].orEmpty()
}

/**
 * 확정·취소·만료 (PLAN 5.2, 구현 명세 5.3).
 * 모든 전이 = 한 트랜잭션에서 "현재 상태 조건부 갱신 → 성공했을 때만 숙박일마다 재고 이동·원장·Outbox".
 * 조건이 맞지 않으면(이미 다른 전이가 이김) 아무것도 하지 않는다 → 재고 반환은 정확히 한 번.
 * `now`는 테스트가 경합 조건을 만들 때만 넘긴다. 운영 호출은 Clock 값을 쓴다.
 */
@Service
class TransitionService(
    private val txRunner: TxRunner,
    private val mongoTemplate: MongoTemplate,
    private val inventory: InventoryOperations,
    private val outbox: OutboxWriter,
    private val reservations: ReservationStore,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
    private val rooms: RoomStore,
    private val credentials: CredentialService,
    private val reviews: ReviewItemStore,
) {

    /** `status == HOLD && expiresAt > now`일 때만 CONFIRMED. 이미 CONFIRMED면 현재 상태 그대로(no-op). */
    fun confirm(reservationId: String, now: Instant = clock.nowMillis()): ReservationResponse = txRunner.run("confirm") {
        val before = transition(reservationId, setOf(ReservationStatus.HOLD), ReservationStatus.CONFIRMED, now, Criteria.where("expiresAt").gt(now))
        if (before == null) {
            val current = existing(reservationId)
            return@run when {
                current.status == ReservationStatus.CONFIRMED -> ReservationResponse.of(current)
                current.status == ReservationStatus.HOLD -> throw StayGateException(ErrorCode.HOLD_EXPIRED, "HOLD가 만료되었습니다 reservationId=$reservationId")
                else -> throw invalid(current, ReservationStatus.CONFIRMED)
            }
        }
        before.nightDates().forEach { inventory.confirm(before.roomTypeId, it, reservationId, now) }
        ReservationResponse.of(after(before, ReservationStatus.CONFIRMED, now))
    }

    /** HOLD·CONFIRMED에서 CANCELLED. 이전 상태에 따라 held 또는 confirmed를 반환한다. 이미 CANCELLED면 no-op. */
    fun cancel(reservationId: String, now: Instant = clock.nowMillis()): ReservationResponse = txRunner.run("cancel") {
        // 모델 B 예약은 채널이 외부에서 확정한 것이다. 우리 쪽 취소는 외부 상태와 어긋나고 풀린 재고가 다시 팔린다 →
        // 채널의 취소 웹훅(ModelBService)이나 운영자 거절(REJECTING → 채널 취소)로만 끝낸다 (코드 리뷰)
        if (existing(reservationId).channelModel == ChannelModel.B) {
            throw StayGateException(ErrorCode.CHANNEL_MODEL_MISMATCH, "모델 B 예약은 채널 취소 웹훅이나 리뷰 큐 거절로만 끝낼 수 있습니다 reservationId=$reservationId")
        }
        val cancelled = cancelWithin(reservationId, now)
        if (cancelled == null) {
            val current = existing(reservationId)
            if (current.status == ReservationStatus.CANCELLED) return@run ReservationResponse.of(current)
            throw invalid(current, ReservationStatus.CANCELLED)
        }
        ReservationResponse.of(cancelled)
    }

    /**
     * 호출자의 트랜잭션 안에서 HOLD·CONFIRMED·ASSIGNED → CANCELLED + 재고 반환 (모델 B 외부 취소도 이것을 쓴다).
     * ASSIGNED면 객실 점유(RoomNight)를 지우고 활성 권한을 회수한다 (ADR 0013-6·13). 숙박 중(CHECKED_IN)은 취소할 수 없다.
     * 조건이 맞지 않으면 null이고 아무것도 바꾸지 않는다.
     */
    fun cancelWithin(reservationId: String, now: Instant): Reservation? {
        val before = transition(
            reservationId, setOf(ReservationStatus.HOLD, ReservationStatus.CONFIRMED, ReservationStatus.ASSIGNED), ReservationStatus.CANCELLED, now,
        ) ?: return null
        before.nightDates().forEach { night ->
            when (before.status) {
                ReservationStatus.HOLD -> inventory.releaseHeld(before.roomTypeId, night, reservationId, LedgerTransition.CANCEL, now)
                else -> inventory.releaseConfirmed(before.roomTypeId, night, reservationId, now)
            }
        }
        if (before.status == ReservationStatus.ASSIGNED) {
            rooms.release(reservationId)
            credentials.revokeWithin(reservationId, now)
        }
        // 배정 실패로 열려 있던 운영자 항목은 처리할 것이 없어진다 (코드 리뷰). 모델 B 외부 취소는 ModelBService가 모든 종류를 닫는다
        reviews.resolveOpen(reservationId, ReviewType.ROOM_ASSIGNMENT_FAILED, ReviewResolution.RESERVATION_ENDED, now)
        return after(before, ReservationStatus.CANCELLED, now)
    }

    /** 프런트 체크인: ASSIGNED → CHECKED_IN (ADR 0013-12). 권한은 바꾸지 않는다. 이미 CHECKED_IN이면 그대로. */
    fun checkIn(reservationId: String, now: Instant = clock.nowMillis()): ReservationResponse = txRunner.run("check-in") {
        val before = transition(reservationId, setOf(ReservationStatus.ASSIGNED), ReservationStatus.CHECKED_IN, now, fields = mapOf("checkedInAt" to now))
        if (before == null) {
            val current = existing(reservationId)
            if (current.status == ReservationStatus.CHECKED_IN) return@run ReservationResponse.of(current)
            throw invalid(current, ReservationStatus.CHECKED_IN)
        }
        ReservationResponse.of(after(before.copy(checkedInAt = now), ReservationStatus.CHECKED_IN, now))
    }

    /**
     * 프런트 체크아웃: CHECKED_IN → CHECKED_OUT + 활성 권한 회수 (ADR 0013-6). 재고·RoomNight는 그대로 둔다 (ADR 0007-9, 0013-13).
     * 이미 CHECKED_OUT이면 그대로.
     */
    fun checkOut(reservationId: String, now: Instant = clock.nowMillis()): ReservationResponse = txRunner.run("check-out") {
        val before = transition(reservationId, setOf(ReservationStatus.CHECKED_IN), ReservationStatus.CHECKED_OUT, now, fields = mapOf("checkedOutAt" to now))
        if (before == null) {
            val current = existing(reservationId)
            if (current.status == ReservationStatus.CHECKED_OUT) return@run ReservationResponse.of(current)
            throw invalid(current, ReservationStatus.CHECKED_OUT)
        }
        credentials.revokeWithin(reservationId, now)
        ReservationResponse.of(after(before.copy(checkedOutAt = now), ReservationStatus.CHECKED_OUT, now))
    }

    /**
     * 호출자의 트랜잭션 안에서 재고를 잡지 않은 상태끼리의 전이 (모델 B: PENDING_REVIEW → REJECTING·CANCELLED, REJECTING → REJECTED).
     * 재고·원장은 바뀌지 않고 예약 버전과 Outbox만 남는다. 조건이 맞지 않으면 null.
     */
    fun moveWithin(reservationId: String, from: ReservationStatus, to: ReservationStatus, now: Instant): Reservation? {
        check(!from.holdsInventory && !to.holdsInventory) { "재고를 잡는 상태는 moveWithin으로 바꿀 수 없다 $from → $to" }
        val before = transition(reservationId, setOf(from), to, now) ?: return null
        return after(before, to, now)
    }

    /**
     * 호출자의 트랜잭션 안에서 PENDING_REVIEW → CONFIRMED (운영자 수용). 숙박일 오름차순으로 [secure]를 부르고,
     * 한 날짜라도 실패하면 SOLD_OUT을 던져 호출자의 트랜잭션 전체를 abort한다 → 모든 날짜 변화 0 (ADR 0012, 구현 명세 4.5).
     */
    fun acceptWithin(reservationId: String, now: Instant): Reservation? {
        val before = transition(reservationId, setOf(ReservationStatus.PENDING_REVIEW), ReservationStatus.CONFIRMED, now) ?: return null
        before.nightDates().forEach { night ->
            if (!inventory.secure(before.roomTypeId, night, reservationId, now)) {
                throw StayGateException(ErrorCode.SOLD_OUT, "매진이라 수용할 수 없습니다 roomTypeId=${before.roomTypeId} date=$night")
            }
        }
        return after(before, ReservationStatus.CONFIRMED, now)
    }

    /**
     * 호출자의 트랜잭션 안에서 CONFIRMED → ASSIGNED (객실 배정, ADR 0013-3). 재고·원장은 바뀌지 않는다 (PLAN 7절).
     * [nights]는 RoomNight를 만든 숙박일(배정 시점에 남은 날짜)이다. 조건이 맞지 않으면 null.
     */
    fun assignWithin(reservationId: String, roomId: String, nights: List<String>, now: Instant): Reservation? {
        val before = transition(
            reservationId, setOf(ReservationStatus.CONFIRMED), ReservationStatus.ASSIGNED, now,
            fields = mapOf("roomId" to roomId, "assignedNights" to nights, "assignedAt" to now),
        ) ?: return null
        return after(before.copy(roomId = roomId, assignedNights = nights, assignedAt = now), ReservationStatus.ASSIGNED, now)
    }

    /** `status == HOLD && expiresAt <= now`일 때만 EXPIRED. 만료 워커가 건마다 부른다. 이미 다른 전이가 이겼으면 false. */
    fun expire(reservationId: String, now: Instant = clock.nowMillis()): Boolean = txRunner.run("expire") {
        val before = transition(reservationId, setOf(ReservationStatus.HOLD), ReservationStatus.EXPIRED, now, Criteria.where("expiresAt").lte(now))
            ?: return@run false
        before.nightDates().forEach { inventory.releaseHeld(before.roomTypeId, it, reservationId, LedgerTransition.EXPIRE, now) }
        after(before, ReservationStatus.EXPIRED, now)
        true
    }

    /**
     * 조건부 전이: `status in from` (+ [extra])일 때만 [to]로 바꾼다. 성공하면 **전이 전** 문서를 돌려준다(취소 시 반환 대상을 고르기 위해).
     * 허용표 위반은 DB를 건드리기 전에 막는다 (전이 규칙이 조건과 허용표 두 곳에서 어긋나지 않게).
     */
    private fun transition(
        reservationId: String,
        from: Set<ReservationStatus>,
        to: ReservationStatus,
        now: Instant,
        extra: Criteria? = null,
        fields: Map<String, Any?> = emptyMap(),
    ): Reservation? {
        check(from.all { ReservationTransitions.allowed(it, to) }) { "허용표에 없는 전이 $from → $to" }
        val condition = Criteria.where("_id").`is`(reservationId).and("status").`in`(from)
        val update = Update().set("status", to).set("updatedAt", now).inc("version", 1)
        fields.forEach { (name, value) -> update.set(name, value) }
        return mongoTemplate.findAndModify(
            Query(if (extra == null) condition else condition.andOperator(extra)),
            update,
            FindAndModifyOptions.options().returnNew(false),
            Reservation::class.java,
        )
    }

    private fun after(before: Reservation, to: ReservationStatus, now: Instant): Reservation {
        val after = before.copy(status = to, version = before.version + 1, updatedAt = now)
        outbox.reservation(after.reservationId, after.version, to.name)
        meterRegistry.counter("staygate.reservation.transitions", "from", before.status.name, "to", to.name).increment()
        return after
    }

    private fun existing(reservationId: String): Reservation = reservations.find(reservationId)
        ?: throw StayGateException(ErrorCode.RESERVATION_NOT_FOUND, "예약이 없습니다 reservationId=$reservationId")

    private fun invalid(current: Reservation, to: ReservationStatus) =
        StayGateException(ErrorCode.INVALID_TRANSITION, "${current.status} 예약은 $to(으)로 바꿀 수 없습니다 reservationId=${current.reservationId}")

    private fun Reservation.nightDates() = nights.map(StayDates::parse)
}

/**
 * HOLD 만료 워커 (PLAN 5.2). TTL 인덱스는 문서를 지울 뿐이고 즉시성도 없으므로 쓰지 않는다.
 * `status == HOLD && expiresAt <= now`를 expiresAt 순으로 최대 [batchSize]건 읽어 **건마다 별도 트랜잭션**으로 만료한다.
 * 한 건의 실패가 다른 건을 막지 않는다. 테스트는 스케줄러를 끄고 [runOnce]를 직접 부른다.
 */
@Component
class ExpiryWorker(
    private val mongoTemplate: MongoTemplate,
    private val transitions: TransitionService,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
    @Value("\${staygate.expiry.batch-size:100}") private val batchSize: Int,
    @Value("\${staygate.expiry.failure-backoff:1m}") private val failureBackoff: Duration,
    @Value("\${staygate.expiry.parallelism:4}") private val parallelism: Int = 4,
) : DisposableBean {
    /**
     * 객실 타입별 묶음을 병렬로 만료한다 (Phase 3 U0). 한 건씩 차례로 하면 만료가 몰릴 때 만료 지연 p95가 11~16초였다.
     * 같은 객실 타입은 한 묶음 안에서 차례로 처리한다: 같은 재고 문서를 동시에 바꾸면 쓰기 충돌 재시도가 소진될 수 있다.
     */
    private val pool = Executors.newFixedThreadPool(parallelism.coerceAtLeast(1)) { r -> Thread(r, "hold-expiry").apply { isDaemon = true } }

    override fun destroy() {
        pool.shutdownNow()
    }

    /**
     * 만료에 실패한 예약 → 다시 시도할 시각. 실패한 예약이 expiresAt 순 배치의 앞자리를 계속 차지해
     * 뒤의 HOLD가 영영 만료되지 않는 일을 막는다 (코드 리뷰 #1). 단일 인스턴스 MVP라 메모리에 둔다.
     */
    private val retryAt = ConcurrentHashMap<String, Instant>()

    private val expiryLag = Timer.builder("staygate.hold.expiry.lag").publishPercentileHistogram().register(meterRegistry)

    @Scheduled(fixedDelayString = "\${staygate.expiry.interval:1s}")
    fun scheduled() {
        runOnce()
    }

    fun runOnce(): Int {
        val now = clock.nowMillis()
        retryAt.entries.removeIf { !it.value.isAfter(now) }
        val due = mongoTemplate.find(
            Query(
                Criteria.where("status").`is`(ReservationStatus.HOLD).and("expiresAt").lte(now)
                    .apply { if (retryAt.isNotEmpty()) and("_id").nin(retryAt.keys) },
            ).with(Sort.by("expiresAt")).limit(batchSize),
            Reservation::class.java,
        )
        val expired = AtomicInteger()
        due.groupBy { it.roomTypeId }.values
            .map { group -> pool.submit { group.forEach { if (expireOne(it, now)) expired.incrementAndGet() } } }
            .forEach { it.get() }
        if (expired.get() > 0) meterRegistry.counter("staygate.hold.expired").increment(expired.get().toDouble())
        return expired.get()
    }

    private fun expireOne(reservation: Reservation, now: Instant): Boolean = try {
        transitions.expire(reservation.reservationId, now).also { done ->
            // 만료 예정 시각 → 실제 만료 커밋까지 (ADR 0010-1). 배치를 처리하는 지연이 여기 드러난다
            if (done) reservation.expiresAt?.let { expiryLag.record(Duration.between(it, clock.nowMillis()).coerceAtLeast(Duration.ZERO)) }
        }
    } catch (e: Exception) {
        retryAt[reservation.reservationId] = now.plus(failureBackoff)
        meterRegistry.counter("staygate.hold.expire.failures").increment()
        log.error("HOLD 만료 실패, {} 뒤 다시 시도 reservationId={}", failureBackoff, reservation.reservationId, e)
        false
    }

    private companion object {
        val log = LoggerFactory.getLogger(ExpiryWorker::class.java)
    }
}
