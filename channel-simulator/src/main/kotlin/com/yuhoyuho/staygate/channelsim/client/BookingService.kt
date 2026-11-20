package com.yuhoyuho.staygate.channelsim.client

import com.yuhoyuho.staygate.channelsim.fault.FaultInjector
import com.yuhoyuho.staygate.contracts.channel.ChannelApiPaths
import com.yuhoyuho.staygate.contracts.channel.Channels
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

enum class BookingAction { CONFIRM, HOLD_ONLY, CONFIRM_THEN_CANCEL }

data class BookingRequest(
    val channel: String,
    val roomTypeId: String,
    val checkIn: String,
    val checkOut: String,
    val action: BookingAction = BookingAction.CONFIRM,
)

/**
 * 예약 시도 결과. [anomalies]가 비어 있지 않으면 정합성 위반 신호다
 * (예: 오래된 생성 요청 재전송이 새 예약을 만듦). 실험 스크립트가 모아서 판정한다.
 */
data class BookingResult(
    val outcome: String,
    val channel: String,
    val externalReservationId: String?,
    val reservationId: String?,
    val calls: Int,
    val anomalies: List<String> = emptyList(),
)

/**
 * 채널 역할의 예약 클라이언트 (구현 명세 5.3, ADR 0008-6). 견적 → 채널 HOLD → 확정(→ 취소)을 core 채널 API로 실행한다.
 * 아웃바운드 장애(채널 → core)는 채널별 장애 설정에서 읽는다:
 * - duplicateRate: 같은 요청을 동시에 두 번 보낸다 (중복 웹훅)
 * - confirmResponseLossRate: 확정 응답을 버리고 조회로 결과를 확인, 아직 HOLD면 같은 확정을 다시 보낸다
 * - replayOldRate: 확정(또는 취소) 뒤에 처음 HOLD 요청을 다시 보낸다 → 새 예약이 생기면 이상 신호
 * 503 RETRY_LATER·연결 실패는 같은 요청으로 최대 retryLimit회 재시도한다 (같은 externalReservationId = 같은 멱등키).
 */
@Service
class BookingService(
    private val core: CoreClient,
    private val properties: CoreClientProperties,
    private val faults: FaultInjector,
    private val meterRegistry: MeterRegistry,
) {
    private val duplicates = Executors.newCachedThreadPool { r -> Thread(r, "channelsim-duplicate").apply { isDaemon = true } }

    fun book(request: BookingRequest): BookingResult {
        val ch = request.channel
        val calls = AtomicInteger()
        val anomalies = mutableListOf<String>()
        fun result(outcome: String, ext: String? = null, id: String? = null) =
            BookingResult(outcome, ch, ext, id, calls.get(), anomalies.toList()).also {
                meterRegistry.counter("channelsim.bookings", "channel", ch, "outcome", outcome).increment()
                anomalies.forEach { a -> meterRegistry.counter("channelsim.booking.anomalies", "channel", ch, "kind", a).increment() }
            }

        val quote = retrying(calls) { core.quote(request.roomTypeId, request.checkIn, request.checkOut) }
        val quoteId = quote.text("quoteId")
        if (quote.status != 201 || quoteId == null) return result(if (quote.status == 0) "UNREACHABLE" else "QUOTE_FAILED")

        val ext = "$ch-${UUID.randomUUID()}"
        val holdPath = ChannelApiPaths.holds(ch)
        val holdBody = """{"externalReservationId":"$ext","quoteId":"$quoteId"}"""
        val hold = retrying(calls) { maybeDuplicated(ch, calls) { core.signed(ch, "POST", holdPath, holdBody) } }
        val reservationId = hold.text("reservationId")
        when {
            hold.status == 409 && hold.code == "SOLD_OUT" -> return result("SOLD_OUT", ext)
            hold.status !in setOf(200, 201) || reservationId == null -> return result(failure(hold), ext)
        }
        if (request.action == BookingAction.HOLD_ONLY) return result("HELD", ext, reservationId)

        val confirmPath = "/channel-api/$ch/reservations/$ext/confirm"
        var confirm = retrying(calls) { maybeDuplicated(ch, calls) { core.signed(ch, "POST", confirmPath, "") } }
        if (faults.roll(ch, faults.settings(ch).confirmResponseLossRate)) {
            // 확정 응답이 유실됐다: 조회로 결과를 확인하고, 아직 HOLD면 같은 확정을 다시 보낸다 (PLAN 6절)
            calls.incrementAndGet()
            val current = core.signed(ch, "GET", "/channel-api/$ch/reservations/$ext")
            confirm = if (current.text("status") == "HOLD") retrying(calls) { core.signed(ch, "POST", confirmPath, "") } else current
        }
        when {
            confirm.status == 409 && confirm.code == "HOLD_EXPIRED" -> return result("EXPIRED", ext, reservationId)
            confirm.status != 200 || confirm.text("status") != "CONFIRMED" -> return result(failure(confirm), ext, reservationId)
        }

        var outcome = "CONFIRMED"
        if (request.action == BookingAction.CONFIRM_THEN_CANCEL) {
            val cancel = retrying(calls) { core.signed(ch, "POST", "/channel-api/$ch/reservations/$ext/cancel", "") }
            outcome = if (cancel.status == 200) "CANCELLED" else failure(cancel)
        }

        if (faults.roll(ch, faults.settings(ch).replayOldRate)) {
            // 오래된 생성 요청 재도착: 새 예약이 생기면 안 된다 (PLAN 5.3)
            val replay = retrying(calls) { core.signed(ch, "POST", holdPath, holdBody) }
            if (replay.status !in setOf(200, 201)) anomalies += "replay-rejected-${replay.status}"
            else if (replay.text("reservationId") != reservationId) anomalies += "replay-created-new"
        }
        return result(outcome, ext, reservationId)
    }

    private fun failure(response: CoreClient.Response) = when {
        response.status == 0 -> "UNREACHABLE"
        response.status == 503 -> "RETRY_EXHAUSTED"
        else -> "ERROR_${response.status}${response.code?.let { "_$it" }.orEmpty()}"
    }

    /** 503·연결 실패면 같은 요청을 다시 보낸다. */
    private fun retrying(calls: AtomicInteger, send: () -> CoreClient.Response): CoreClient.Response {
        var response = send().also { calls.incrementAndGet() }
        var attempt = 1
        while ((response.status == 503 || response.status == 0) && attempt < properties.retryLimit) {
            Thread.sleep(Random.nextLong(20, 200))
            response = send().also { calls.incrementAndGet() }
            attempt++
        }
        return response
    }

    /** 중복 웹훅 장애: 같은 요청을 동시에 한 번 더 보낸다. 결과는 먼저 끝난 쪽이 아니라 원래 요청의 응답을 쓴다. */
    private fun maybeDuplicated(channel: String, calls: AtomicInteger, send: () -> CoreClient.Response): CoreClient.Response {
        if (!faults.roll(channel, faults.settings(channel).duplicateRate)) return send()
        calls.incrementAndGet()
        val duplicate = CompletableFuture.supplyAsync({ send() }, duplicates)
        val original = send()
        duplicate.join()
        return original
    }
}

/** k6가 부르는 예약 시도 엔드포인트 (ADR 0008-6). */
@RestController
class BookingController(private val bookings: BookingService) {

    @PostMapping("/admin/traffic/book")
    fun book(@RequestBody request: BookingRequest): BookingResult {
        if (!Channels.isKnown(request.channel)) throw ResponseStatusException(HttpStatus.NOT_FOUND, "알 수 없는 채널: ${request.channel}")
        return bookings.book(request)
    }
}
