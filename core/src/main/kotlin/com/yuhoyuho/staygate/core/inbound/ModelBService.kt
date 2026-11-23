package com.yuhoyuho.staygate.core.inbound

import com.yuhoyuho.staygate.contracts.channel.ChannelModel
import com.yuhoyuho.staygate.contracts.channel.ChannelReservationEvent
import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.contracts.channel.InboundEventResponse
import com.yuhoyuho.staygate.contracts.channel.InboundResult
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.common.tx.Sleeper
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.common.tx.hasMongoLabel
import com.yuhoyuho.staygate.core.idempotency.RequestHasher
import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.outbox.OutboxWriter
import com.yuhoyuho.staygate.core.quote.NightlyPrice
import com.yuhoyuho.staygate.core.quote.RateOperations
import com.yuhoyuho.staygate.core.reservation.PriceSnapshot
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationSource
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.reservation.ReservationStore
import com.yuhoyuho.staygate.core.reservation.TransitionService
import com.yuhoyuho.staygate.core.review.ReviewItemStore
import com.yuhoyuho.staygate.core.review.ReviewResolution
import com.yuhoyuho.staygate.core.review.ReviewType
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** 검증을 마친 모델 B 예약 이벤트. 형식 오류는 여기서 400·422로 끝난다 (저장 전). */
data class ModelBEvent(
    val channel: String,
    val eventId: String,
    val externalReservationId: String,
    val externalVersion: Long,
    val externalStatus: ExternalStatus,
    val roomTypeId: String,
    val checkIn: LocalDate,
    val checkOut: LocalDate,
    val quantity: Int,
    val reportedTotal: Long,
    val occurredAt: Instant,
) {
    val nights: List<LocalDate> get() = StayDates.nights(checkIn, checkOut)

    /** 같은 eventId의 내용 비교용. eventId 자체는 범위라 넣지 않는다. */
    fun requestHash(): String = RequestHasher.hash(
        mapOf(
            "externalReservationId" to externalReservationId, "externalVersion" to externalVersion, "externalStatus" to externalStatus,
            "roomTypeId" to roomTypeId, "checkIn" to checkIn, "checkOut" to checkOut, "quantity" to quantity,
            "reportedTotal" to reportedTotal, "occurredAt" to occurredAt,
        ),
    )

    /** 숙박 내용 해시 (예약의 creationRequestHash). 같은 외부 예약이 다른 숙박으로 다시 확정되면 422다 (숙박 변경은 MVP 범위 밖). */
    fun stayHash(): String = RequestHasher.hash(mapOf("roomTypeId" to roomTypeId, "checkIn" to checkIn, "checkOut" to checkOut, "quantity" to quantity))

    companion object {
        fun from(channel: String, e: ChannelReservationEvent): ModelBEvent {
            fun bad(message: String): Nothing = throw StayGateException(ErrorCode.INVALID_REQUEST, message)
            if (e.eventId.isBlank() || e.externalReservationId.isBlank() || e.roomTypeId.isBlank()) bad("eventId·externalReservationId·roomTypeId가 필요합니다")
            if (e.externalVersion < 1) bad("externalVersion은 1 이상이어야 합니다")
            if (e.reportedTotal < 0) bad("reportedTotal은 0 이상이어야 합니다")
            val checkIn = runCatching { LocalDate.parse(e.checkIn) }.getOrElse { bad("checkIn 형식이 올바르지 않습니다: ${e.checkIn}") }
            val checkOut = runCatching { LocalDate.parse(e.checkOut) }.getOrElse { bad("checkOut 형식이 올바르지 않습니다: ${e.checkOut}") }
            if (!checkOut.isAfter(checkIn)) bad("체크아웃은 체크인보다 늦어야 합니다")
            val occurredAt = runCatching { Instant.parse(e.occurredAt) }.getOrElse { bad("occurredAt 형식이 올바르지 않습니다: ${e.occurredAt}") }
            if (e.quantity != 1) throw StayGateException(ErrorCode.QUANTITY_NOT_SUPPORTED, "예약당 객실은 1실만 지원합니다 (quantity=${e.quantity})")
            return ModelBEvent(
                channel, e.eventId, e.externalReservationId, e.externalVersion, e.externalStatus, e.roomTypeId,
                checkIn, checkOut, e.quantity, e.reportedTotal, occurredAt,
            )
        }
    }
}

/** 같은 eventId의 다른 요청이 커밋 전이라 이벤트 기록 삽입이 쓰기 충돌을 냈다 (TxRunner가 재시도한다). */
class InboundEventInFlight(cause: Throwable) : RuntimeException("같은 eventId가 처리 중입니다", cause)

/** 같은 eventId가 이미 커밋돼 있다. 저장된 결과를 돌려준다. */
class InboundEventCommitted(cause: Throwable) : RuntimeException("같은 eventId가 이미 처리됐습니다", cause)

/** 모델 B 재고 확보 실패. 확보 트랜잭션을 abort시키고 PENDING_REVIEW 트랜잭션으로 넘어간다 (ADR 0012-3). */
class SecureFailed(val night: LocalDate) : RuntimeException("재고 확보 실패 date=$night", null, false, false)

/**
 * 모델 B(채널 선확정) 예약 이벤트 수신 (ADR 0002·0012, 구현 명세 4.2).
 *
 * 한 트랜잭션: 이벤트 기록 삽입 → 외부 상태 버전 비교(이하이면 STALE) → 외부 상태 갱신 → 업무 변경 → 결과 기록.
 * - 외부 CONFIRMED + 예약 없음: 숙박일 오름차순으로 재고 확보(SECURE). 성공하면 CONFIRMED.
 *   한 날짜라도 실패하면 이 트랜잭션을 통째로 버리고 **새 트랜잭션**에서 PENDING_REVIEW를 기록한다 (재고·원장 변화 0, D-3).
 *   새 트랜잭션도 처음부터 같은 단계를 밟으므로, 그 사이 같은 eventId나 더 높은 버전이 처리됐다면 그 결과를 따른다.
 * - 외부 CONFIRMED + 예약 있음: 상태 변화 없음. PENDING_REVIEW도 자동으로 다시 확보하지 않는다 (D-4)
 * - 외부 CANCELLED: CONFIRMED → 취소·재고 반환 / PENDING_REVIEW → CANCELLED(재고 변화 없음) / REJECTING → REJECTED (D-7)
 * 재고가 부족해도 200 APPLIED다 (D-8).
 */
@Service
class ModelBService(
    private val txRunner: TxRunner,
    private val mongoTemplate: MongoTemplate,
    private val inbound: InboundEventStore,
    private val states: ExternalStateStore,
    private val reservations: ReservationStore,
    private val inventory: InventoryOperations,
    private val transitions: TransitionService,
    private val outbox: OutboxWriter,
    private val reviews: ReviewItemStore,
    private val rates: RateOperations,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
    private val sleeper: Sleeper,
    @Value("\${staygate.idempotency.await-committed:2s}") private val awaitCommitted: Duration,
    @Value("\${staygate.idempotency.await-poll:50ms}") private val awaitPoll: Duration,
) {
    /** 처리 결과와 지표용 분류 (applied | stale | duplicate | conflict). conflict = 확보 실패로 PENDING_REVIEW를 새로 만듦. */
    private data class Outcome(val response: InboundEventResponse, val kind: String)

    fun receive(event: ModelBEvent): InboundEventResponse {
        val receivedAt = System.nanoTime()
        val hash = event.requestHash()
        val outcome = inbound.find(event.channel, event.eventId)?.let { duplicate(it, hash) }
            ?: try {
                attempt(event, hash, secure = true)
            } catch (e: SecureFailed) {
                log.info("모델 B 재고 확보 실패 → PENDING_REVIEW channel={} externalReservationId={} date={}", event.channel, event.externalReservationId, e.night)
                attempt(event, hash, secure = false)
            }
        meterRegistry.counter("staygate.inbound.events", "channel", event.channel, "result", outcome.kind).increment()
        if (outcome.kind == CONFLICT) {
            // 외부 확정 시각(웹훅 지연 포함) → PENDING_REVIEW 커밋 = 탐지 지연 (PLAN 6절 측정 항목)
            detection(event.channel).record(Duration.between(event.occurredAt, clock.instant()).coerceAtLeast(Duration.ZERO))
        }
        processing.record(Duration.ofNanos(System.nanoTime() - receivedAt))
        return outcome.response
    }

    private fun attempt(event: ModelBEvent, hash: String, secure: Boolean): Outcome {
        repeat(MAX_CREATION_RACES) {
            try {
                return txRunner.run(OPERATION) { apply(event, hash, secure) }
            } catch (e: ExternalStateCreationRace) {
                // 다른 이벤트가 같은 외부 예약의 상태 문서를 먼저 만들었다 → 처음부터 다시 (이번엔 그 문서와 버전을 비교한다)
            } catch (e: InboundEventCommitted) {
                return inbound.find(event.channel, event.eventId)?.let { duplicate(it, hash) }
                    ?: throw StayGateException(ErrorCode.RETRY_LATER, "중복 이벤트를 확인하지 못했습니다. 잠시 후 다시 보내세요", e)
            } catch (e: StayGateException) {
                if (e.code != ErrorCode.RETRY_LATER || e.cause !is InboundEventInFlight) throw e
                awaitCommittedRecord(event)?.let { return duplicate(it, hash) }
                throw e
            }
        }
        throw StayGateException(ErrorCode.RETRY_LATER, "외부 상태 생성 경합이 계속되었습니다. 잠시 후 다시 보내세요")
    }

    private fun apply(event: ModelBEvent, hash: String, secure: Boolean): Outcome {
        val now = clock.nowMillis()
        try {
            inbound.begin(
                InboundEvent(
                    channel = event.channel, eventId = event.eventId, requestHash = hash, externalReservationId = event.externalReservationId,
                    externalVersion = event.externalVersion, externalStatus = event.externalStatus, receivedAt = now,
                ),
            )
        } catch (e: DuplicateKeyException) {
            throw InboundEventCommitted(e)
        } catch (e: RuntimeException) {
            if (e.hasMongoLabel(TxRunner.TRANSIENT_TRANSACTION_ERROR)) throw InboundEventInFlight(e)
            throw e
        }

        val state = states.find(event.channel, event.externalReservationId)
        if (state != null && event.externalVersion <= state.lastExternalVersion) return finish(event, InboundResult.STALE, current(event), STALE)
        if (state == null) {
            states.create(
                ExternalReservationState(
                    channel = event.channel, externalReservationId = event.externalReservationId, lastExternalVersion = event.externalVersion,
                    lastExternalStatus = event.externalStatus, updatedAt = now,
                ),
            )
        } else if (!states.advance(event.channel, event.externalReservationId, event.externalVersion, event.externalStatus, now)) {
            return finish(event, InboundResult.STALE, current(event), STALE)
        }

        val existing = current(event)
        return when (event.externalStatus) {
            ExternalStatus.CONFIRMED -> if (existing != null) {
                if (existing.status in ENDED) {
                    // 외부 취소로 끝난 예약을 채널이 다시 확정했다. 끝난 예약은 되살리지 않고(상태 표에 전이 없음), 외부 상태도 올리지 않는다
                    // (예외로 트랜잭션 전체 abort) → 채널에 4xx로 알리고 운영자가 새 예약으로 처리한다 (ADR 0012-15, 코드 리뷰)
                    throw StayGateException(
                        ErrorCode.EXTERNAL_REOPEN_NOT_SUPPORTED,
                        "${existing.status} 예약은 다시 확정할 수 없습니다. 새 외부 예약 번호로 보내세요 reservationId=${existing.reservationId}",
                    )
                }
                if (existing.creationRequestHash != event.stayHash()) {
                    throw StayGateException(ErrorCode.STAY_CHANGE_NOT_SUPPORTED, "같은 외부 예약의 숙박 내용이 바뀌었습니다 (숙박 변경은 지원하지 않습니다)")
                }
                finish(event, InboundResult.APPLIED, existing, APPLIED)
            } else {
                val created = create(event, secure, now)
                states.link(event.channel, event.externalReservationId, created.reservationId)
                finish(event, InboundResult.APPLIED, created, if (secure) APPLIED else CONFLICT)
            }
            ExternalStatus.CANCELLED -> finish(event, InboundResult.APPLIED, existing?.let { cancelled(it, now) }, APPLIED)
        }
    }

    private fun current(event: ModelBEvent): Reservation? = reservations.findByExternalId(event.channel, event.externalReservationId)

    private fun create(event: ModelBEvent, secure: Boolean, now: Instant): Reservation {
        val reservationId = UUID.randomUUID().toString()
        if (secure) {
            event.nights.forEach { night -> if (!inventory.secure(event.roomTypeId, night, reservationId, now)) throw SecureFailed(night) }
        }
        val status = if (secure) ReservationStatus.CONFIRMED else ReservationStatus.PENDING_REVIEW
        val price = centralPrice(event)
        val missingRates = price.nightlyPrices.filter { it.rateVersionId.isEmpty() }.map { it.date }
        // 가격 불일치 (PLAN 5.6, 구현 명세 4.6): 자동 보정하지 않고 표시·검토만 한다. 확보 결과와 독립이다
        val priceMismatch = missingRates.isNotEmpty() || price.total != event.reportedTotal
        val reservation = mongoTemplate.insert(
            Reservation(
                reservationId = reservationId,
                source = ReservationSource.CHANNEL,
                channel = event.channel,
                externalReservationId = event.externalReservationId,
                creationRequestHash = event.stayHash(),
                roomTypeId = event.roomTypeId,
                checkIn = StayDates.key(event.checkIn),
                checkOut = StayDates.key(event.checkOut),
                nights = event.nights.map(StayDates::key),
                quantity = event.quantity,
                priceSnapshot = price,
                status = status,
                channelModel = ChannelModel.B,
                reportedTotal = event.reportedTotal,
                priceMismatch = priceMismatch,
                externalConfirmedAt = event.occurredAt,
                version = 1,
                createdAt = now,
                updatedAt = now,
            ),
        )
        // PENDING_REVIEW 이벤트도 기록한다(타임라인·버전 연속성). 채널로 보내지는 않는다 (D-6, OutboxDispatcher)
        outbox.reservation(reservationId, reservation.version, status.name)
        if (!secure) reviews.open(ReviewType.MODEL_B_CONFLICT, reservationId, event.channel, conflictDetail(event), now)
        if (priceMismatch) {
            val detail = "채널 금액 ${event.reportedTotal} ≠ 중앙 가격 ${price.total}" +
                (if (missingRates.isEmpty()) "" else " (요금 없음: $missingRates)") + " ${event.channel}/${event.externalReservationId}"
            reviews.open(ReviewType.PRICE_MISMATCH, reservationId, event.channel, detail, now)
            meterRegistry.counter("staygate.modelb.price.mismatch", "channel", event.channel).increment()
        }
        meterRegistry.counter("staygate.reservation.transitions", "from", "RECEIVED", "to", status.name).increment()
        return reservation
    }

    /** 외부 취소 (구현 명세 4.2 표). 조건부 전이에서 지면(다른 처리가 먼저 바꿈) 현재 상태를 돌려준다. */
    private fun cancelled(reservation: Reservation, now: Instant): Reservation {
        val id = reservation.reservationId
        val changed = when (reservation.status) {
            // ASSIGNED면 객실 점유를 풀고 권한을 회수한다 (cancelWithin, ADR 0013)
            ReservationStatus.CONFIRMED, ReservationStatus.ASSIGNED -> transitions.cancelWithin(id, now)
            ReservationStatus.PENDING_REVIEW -> transitions.moveWithin(id, ReservationStatus.PENDING_REVIEW, ReservationStatus.CANCELLED, now)
            ReservationStatus.REJECTING -> transitions.moveWithin(id, ReservationStatus.REJECTING, ReservationStatus.REJECTED, now)
            // 숙박 중(CHECKED_IN)·끝난 예약(CHECKED_OUT·CANCELLED·REJECTED 등)은 바꾸지 않는다. 숙박이 시작된 뒤의 외부 취소는
            // 외부 상태로만 남는다 (검사기 external-state도 위반으로 보지 않는다. 정산·환불은 범위 밖)
            else -> null
        }
        // 끝난 예약에 남은 검토 항목(확보 실패·가격 불일치)은 운영자가 처리할 것이 없다 → 함께 닫는다 (코드 리뷰)
        if (changed != null) ReviewType.entries.forEach { reviews.resolveOpen(id, it, ReviewResolution.EXTERNALLY_CANCELLED, now) }
        return changed ?: reservations.find(id) ?: reservation
    }

    /** 수신 시점 중앙 가격 (구현 명세 3절). 요금이 없는 날짜는 0원·rateVersionId 빈 값으로 남긴다. */
    private fun centralPrice(event: ModelBEvent): PriceSnapshot {
        val current = rates.current(event.roomTypeId, event.nights)
        val nightly = event.nights.map { night ->
            current[night]?.let { NightlyPrice(it.date, it.price, it.id!!) } ?: NightlyPrice(StayDates.key(night), 0, "")
        }
        return PriceSnapshot(nightly, nightly.sumOf { it.price }, nightly.map { it.rateVersionId })
    }

    /** 리뷰 항목 설명: 확보하지 못한 날짜 목록 (이 트랜잭션의 스냅샷 기준). */
    private fun conflictDetail(event: ModelBEvent): String {
        val soldOut = event.nights.filter { night ->
            val day = inventory.find(event.roomTypeId, night)
            day == null || day.held + day.confirmed + event.quantity > day.total
        }
        return "재고 확보 실패 roomTypeId=${event.roomTypeId} 날짜=${soldOut.map(StayDates::key)} (외부 확정 ${event.channel}/${event.externalReservationId} v${event.externalVersion})"
    }

    private fun finish(event: ModelBEvent, result: InboundResult, reservation: Reservation?, kind: String): Outcome {
        inbound.complete(event.channel, event.eventId, result, reservation?.reservationId, reservation?.status?.name)
        return Outcome(InboundEventResponse(result, reservation?.reservationId, reservation?.status?.name), kind)
    }

    private fun duplicate(record: InboundEvent, hash: String): Outcome {
        if (record.requestHash != hash) throw StayGateException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "같은 eventId로 다른 내용의 이벤트가 왔습니다")
        return Outcome(InboundEventResponse(InboundResult.DUPLICATE, record.reservationId, record.status), DUPLICATE)
    }

    private fun awaitCommittedRecord(event: ModelBEvent): InboundEvent? {
        val deadline = System.nanoTime() + awaitCommitted.toNanos()
        while (System.nanoTime() < deadline) {
            inbound.find(event.channel, event.eventId)?.takeIf { it.result != null }?.let { return it }
            sleeper.sleep(awaitPoll)
        }
        return inbound.find(event.channel, event.eventId)?.takeIf { it.result != null }
    }

    private val processing = Timer.builder("staygate.modelb.processing").publishPercentileHistogram().register(meterRegistry)

    private fun detection(channel: String) =
        Timer.builder("staygate.modelb.detection").tag("channel", channel).publishPercentileHistogram().register(meterRegistry)

    private companion object {
        const val OPERATION = "inbound"
        const val MAX_CREATION_RACES = 4
        const val APPLIED = "applied"
        const val STALE = "stale"
        const val DUPLICATE = "duplicate"
        const val CONFLICT = "conflict"
        val ENDED = setOf(ReservationStatus.CANCELLED, ReservationStatus.REJECTED)
        val log = LoggerFactory.getLogger(ModelBService::class.java)
    }
}
