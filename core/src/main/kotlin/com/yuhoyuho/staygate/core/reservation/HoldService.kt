package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.common.time.nowMillis
import com.yuhoyuho.staygate.core.common.tx.Sleeper
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import com.yuhoyuho.staygate.core.common.tx.hasMongoLabel
import com.yuhoyuho.staygate.core.idempotency.CachedResponse
import com.yuhoyuho.staygate.core.idempotency.IdempotencyCache
import com.yuhoyuho.staygate.core.idempotency.IdempotencyRecord
import com.yuhoyuho.staygate.core.idempotency.IdempotencyStore
import com.yuhoyuho.staygate.core.idempotency.RequestHasher
import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.outbox.OutboxWriter
import com.yuhoyuho.staygate.core.quote.Quote
import com.yuhoyuho.staygate.core.quote.QuoteService
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * HOLD 요청. 객실 타입·숙박일·수량은 Quote에서 가져오고, 요청에 함께 오면 Quote와 같은지만 본다 (PLAN 5.6).
 * [channel]이 있으면 채널 예약(모델 A, 구현 명세 6절)이다: [idempotencyKey]가 외부 예약 번호이고,
 * 영구 생성 키는 (channel, externalReservationId)다. [clientId]는 표시용(`channel:{ch}`)이다.
 */
data class HoldCommand(
    val clientId: String,
    val idempotencyKey: String,
    val quoteId: String,
    val roomTypeId: String? = null,
    val checkIn: LocalDate? = null,
    val checkOut: LocalDate? = null,
    val quantity: Int? = null,
    val channel: String? = null,
) {
    /** 멱등 범위는 클라이언트별(채널 예약은 채널별)이다. 다른 클라이언트가 같은 키를 써도 서로 다른 요청이다. */
    val scope: String get() = if (channel != null) "channel-hold:$channel" else "hold:$clientId"

    val source: ReservationSource get() = if (channel != null) ReservationSource.CHANNEL else ReservationSource.API

    /** 요청 내용 해시. 클라이언트·키는 범위이므로 넣지 않는다. */
    fun requestHash(): String = RequestHasher.hash(
        mapOf("quoteId" to quoteId, "roomTypeId" to roomTypeId, "checkIn" to checkIn, "checkOut" to checkOut, "quantity" to quantity),
    )
}

data class ReservationResponse(
    val reservationId: String,
    val status: ReservationStatus,
    val roomTypeId: String,
    val checkIn: String,
    val checkOut: String,
    val quantity: Int,
    val quoteId: String?,
    val priceSnapshot: PriceSnapshot,
    val expiresAt: Instant?,
    val version: Long,
    val channel: String? = null,
    val externalReservationId: String? = null,
    val roomId: String? = null,
) {
    companion object {
        fun of(r: Reservation) = ReservationResponse(
            r.reservationId, r.status, r.roomTypeId, r.checkIn, r.checkOut, r.quantity, r.quoteId, r.priceSnapshot, r.expiresAt, r.version,
            r.channel, r.externalReservationId, r.roomId,
        )
    }
}

/** 같은 키의 다른 요청이 커밋 전이라 멱등 기록 삽입이 쓰기 충돌을 냈다. 이때만 재시도 소진 후 대기 조회를 한다. */
class IdempotencyKeyInFlight(cause: Throwable) : RuntimeException("같은 Idempotency-Key 요청이 처리 중입니다", cause)

/** HTTP 상태와 본문. 멱등 재전송이면 처음 응답을 그대로 돌려준다. */
data class HoldResult(val status: HttpStatus, val body: ReservationResponse)

/**
 * 여러 날짜 원자적 HOLD + 영속 멱등성 (PLAN 5.1·5.3, 구현 명세 5.2).
 *
 * 1. 빠른 경로: Redis 캐시 → 커밋된 멱등 기록. 있으면 처음 응답(다른 내용이면 422)
 * 2. 트랜잭션(TxRunner): 멱등 기록 삽입 → Quote 검증 → 숙박일 오름차순 조건부 차감 → 예약 생성 → Outbox → 멱등 기록 완료
 * 3. 중복 키(DuplicateKey): 커밋된 멱등 기록, 없으면 예약 생성 키로 해소 (기록이 TTL로 사라진 경우)
 * 4. 쓰기 충돌 재시도 소진: 같은 키가 먼저 커밋됐는지 짧게 대기 조회한 뒤에만 503 (ADR 0007-4)
 */
@Service
class HoldService(
    private val txRunner: TxRunner,
    private val mongoTemplate: MongoTemplate,
    private val quotes: QuoteService,
    private val inventory: InventoryOperations,
    private val outbox: OutboxWriter,
    private val idempotency: IdempotencyStore,
    private val cache: IdempotencyCache,
    private val reservations: ReservationStore,
    private val json: JsonMapper,
    private val meterRegistry: MeterRegistry,
    private val clock: Clock,
    private val sleeper: Sleeper,
    @Value("\${staygate.reservation.hold-ttl:10m}") private val holdTtl: Duration,
    @Value("\${staygate.idempotency.await-committed:2s}") private val awaitCommitted: Duration,
    @Value("\${staygate.idempotency.await-poll:50ms}") private val awaitPoll: Duration,
) {

    /** 결과마다 `staygate.hold.requests{outcome}`를 하나 올린다. 매진(sold_out)과 재시도 소진(retry_later)을 나눠 센다 (PLAN 5.1). */
    fun hold(command: HoldCommand): HoldResult = try {
        val (result, outcome) = holdOnce(command)
        count(outcome)
        result
    } catch (e: StayGateException) {
        count(OUTCOMES[e.code] ?: "error")
        throw e
    } catch (e: Exception) {
        count("error")
        throw e
    }

    private fun holdOnce(command: HoldCommand): Pair<HoldResult, String> {
        val requestHash = command.requestHash()

        cache.get(command.scope, command.idempotencyKey)?.let { return replay(it, requestHash) to REPLAYED }
        idempotency.find(command.scope, command.idempotencyKey)?.let { return replayRecord(it, requestHash, cacheIt = true) to REPLAYED }
        // 멱등 기록이 TTL(7일)로 사라진 재시도: 견적은 이미 만료됐고 날짜는 매진일 수 있으므로 검증보다 먼저 생성 키로 찾는다
        // 채널 예약도 같다: 이미 있는 externalReservationId면 상태와 관계없이(CANCELLED 포함) 새 예약을 만들지 않는다 (PLAN 5.3)
        findByCreationKey(command)?.let { found ->
            // 예약과 멱등 기록은 함께 커밋된다. 위의 기록 조회 직후 다른 요청이 커밋했다면 기록이 이제 보인다 → 처음 응답(201)을 돌려준다
            idempotency.find(command.scope, command.idempotencyKey)?.let { return replayRecord(it, requestHash, cacheIt = true) to REPLAYED }
            return existing(found, requestHash) to REPLAYED
        }

        val (result, cached) = try {
            txRunner.run(OPERATION) { holdInTransaction(command, requestHash) }
        } catch (e: DuplicateKeyException) {
            return resolveDuplicate(command, requestHash) to REPLAYED
        } catch (e: StayGateException) {
            // 대기 조회는 같은 키 요청끼리 부딪혔을 때만 의미가 있다. 재고 충돌로 소진된 503까지 2초씩 늦추지 않는다
            if (e.code != ErrorCode.RETRY_LATER || e.cause !is IdempotencyKeyInFlight) throw e
            awaitCommittedRecord(command)?.let { return replayRecord(it, requestHash, cacheIt = true) to REPLAYED }
            throw e
        }
        cache.put(command.scope, command.idempotencyKey, cached)
        return result to "created"
    }

    private fun count(outcome: String) = meterRegistry.counter("staygate.hold.requests", "outcome", outcome).increment()

    private fun holdInTransaction(command: HoldCommand, requestHash: String): Pair<HoldResult, CachedResponse> {
        val now = clock.nowMillis()
        try {
            idempotency.begin(command.scope, command.idempotencyKey, requestHash, now)
        } catch (e: RuntimeException) {
            // 같은 키의 다른 요청이 아직 커밋 전이다 (WriteConflict). 라벨은 cause로 남아 TxRunner가 그대로 재시도한다
            if (e.hasMongoLabel(TxRunner.TRANSIENT_TRANSACTION_ERROR)) throw IdempotencyKeyInFlight(e)
            throw e
        }

        val quote = quotes.find(command.quoteId)
            ?: throw StayGateException(ErrorCode.QUOTE_NOT_FOUND, "견적이 없습니다 quoteId=${command.quoteId}")
        if (quote.isExpired(now)) throw StayGateException(ErrorCode.QUOTE_EXPIRED, "견적이 만료되었습니다. 다시 견적을 받으세요")
        requireMatches(command, quote)

        val reservationId = UUID.randomUUID().toString()
        // 오름차순: 여러 요청이 같은 날짜들을 같은 순서로 잡게 해 충돌 범위를 줄인다
        val nights = StayDates.nights(quote.checkInDate(), quote.checkOutDate())
        nights.forEach { night ->
            if (!inventory.hold(quote.roomTypeId, night, reservationId, now)) {
                throw StayGateException(ErrorCode.SOLD_OUT, "매진입니다 roomTypeId=${quote.roomTypeId} date=$night")
            }
        }

        val reservation = mongoTemplate.insert(
            Reservation(
                reservationId = reservationId,
                source = command.source,
                // 출처별 partial unique 인덱스: API는 (clientId, creationKey), 채널은 (channel, externalReservationId)만 채운다
                clientId = command.clientId.takeIf { command.channel == null },
                creationKey = command.idempotencyKey.takeIf { command.channel == null },
                channel = command.channel,
                externalReservationId = command.idempotencyKey.takeIf { command.channel != null },
                creationRequestHash = requestHash,
                roomTypeId = quote.roomTypeId,
                checkIn = quote.checkIn,
                checkOut = quote.checkOut,
                nights = nights.map(StayDates::key),
                quantity = quote.quantity,
                quoteId = quote.quoteId,
                priceSnapshot = PriceSnapshot(quote.nightlyPrices, quote.total, quote.nightlyPrices.map { it.rateVersionId }),
                status = ReservationStatus.HOLD,
                expiresAt = now.plus(holdTtl),
                version = 1,
                createdAt = now,
                updatedAt = now,
            ),
        )
        outbox.reservation(reservation.reservationId, reservation.version, reservation.status.name)

        val body = ReservationResponse.of(reservation)
        val bodyJson = json.writeValueAsString(body)
        idempotency.complete(command.scope, command.idempotencyKey, HttpStatus.CREATED.value(), bodyJson, reservationId)
        return HoldResult(HttpStatus.CREATED, body) to CachedResponse(requestHash, HttpStatus.CREATED.value(), bodyJson)
    }

    /** 같은 키가 이미 커밋돼 있다. 멱등 기록이 있으면 그 응답, 없으면(TTL 만료) 생성 키로 기존 예약을 찾는다. */
    private fun resolveDuplicate(command: HoldCommand, requestHash: String): HoldResult {
        idempotency.find(command.scope, command.idempotencyKey)?.let { return replayRecord(it, requestHash, cacheIt = true) }
        val existing = findByCreationKey(command)
            ?: throw StayGateException(ErrorCode.RETRY_LATER, "중복 요청을 확인하지 못했습니다. 잠시 후 다시 시도하세요")
        return existing(existing, requestHash)
    }

    /** 출처별 영구 생성 키: API는 (clientId, creationKey), 채널은 (channel, externalReservationId). */
    private fun findByCreationKey(command: HoldCommand): Reservation? =
        if (command.channel != null) {
            reservations.findByExternalId(command.channel, command.idempotencyKey)
        } else {
            reservations.findByCreationKey(command.clientId, command.idempotencyKey)
        }

    /** 생성 키로 찾은 기존 예약. 처음 응답은 남아 있지 않으므로 200 + 현재 상태를 돌려준다 (API 문서에 7일 보장으로 명시). */
    private fun existing(reservation: Reservation, requestHash: String): HoldResult {
        if (reservation.creationRequestHash != requestHash) throw keyReused()
        return HoldResult(HttpStatus.OK, ReservationResponse.of(reservation))
    }

    /** 같은 키의 다른 요청이 커밋되기를 잠깐 기다린다. IN_PROGRESS 기록 없이 "나머지는 같은 결과"를 지키기 위해서다. */
    private fun awaitCommittedRecord(command: HoldCommand): IdempotencyRecord? {
        val deadline = System.nanoTime() + awaitCommitted.toNanos()
        while (System.nanoTime() < deadline) {
            idempotency.find(command.scope, command.idempotencyKey)?.let { return it }
            sleeper.sleep(awaitPoll)
        }
        return idempotency.find(command.scope, command.idempotencyKey)
    }

    private fun replayRecord(record: IdempotencyRecord, requestHash: String, cacheIt: Boolean): HoldResult {
        val cached = CachedResponse(record.requestHash, record.responseStatus!!, record.responseBody!!)
        if (cacheIt && record.requestHash == requestHash) cache.put(record.scope, record.key, cached)
        return replay(cached, requestHash)
    }

    private fun replay(cached: CachedResponse, requestHash: String): HoldResult {
        if (cached.requestHash != requestHash) throw keyReused()
        return HoldResult(HttpStatus.valueOf(cached.status), json.readValue(cached.body, ReservationResponse::class.java))
    }

    private fun keyReused() =
        StayGateException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "같은 Idempotency-Key로 다른 내용의 요청이 왔습니다")

    private fun requireMatches(command: HoldCommand, quote: Quote) {
        val mismatches = listOfNotNull(
            "roomTypeId".takeIf { command.roomTypeId != null && command.roomTypeId != quote.roomTypeId },
            "checkIn".takeIf { command.checkIn != null && command.checkIn != quote.checkInDate() },
            "checkOut".takeIf { command.checkOut != null && command.checkOut != quote.checkOutDate() },
            "quantity".takeIf { command.quantity != null && command.quantity != quote.quantity },
        )
        if (mismatches.isNotEmpty()) {
            throw StayGateException(ErrorCode.QUOTE_MISMATCH, "요청이 견적과 다릅니다: ${mismatches.joinToString()}")
        }
    }

    companion object {
        const val OPERATION = "hold"
        private const val REPLAYED = "replayed"
        private val OUTCOMES = mapOf(
            ErrorCode.SOLD_OUT to "sold_out",
            ErrorCode.RETRY_LATER to "retry_later",
            ErrorCode.QUOTE_EXPIRED to "quote_expired",
            ErrorCode.QUOTE_MISMATCH to "quote_mismatch",
            ErrorCode.QUOTE_NOT_FOUND to "quote_not_found",
            ErrorCode.IDEMPOTENCY_KEY_REUSED to "key_reused",
        )
    }
}
