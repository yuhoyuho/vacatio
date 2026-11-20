package com.yuhoyuho.staygate.channelsim.modelb

import com.yuhoyuho.staygate.channelsim.client.CoreClient
import com.yuhoyuho.staygate.channelsim.fault.FaultInjector
import com.yuhoyuho.staygate.channelsim.receive.ChannelStore
import com.yuhoyuho.staygate.contracts.channel.ChannelApiPaths
import com.yuhoyuho.staygate.contracts.channel.ChannelReservationEvent
import com.yuhoyuho.staygate.contracts.channel.Channels
import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.contracts.channel.ReservationStatusCommand
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 모델 B 채널 설정 (`channelsim.*`, ADR 0012-1). core의 `staygate.channels.model-b`와 같은 채널을 적는다.
 * [webhookRetryBackoff]: core가 503·연결 실패로 답하면 이 간격부터 두 배씩 늘려 같은 eventId로 다시 보낸다.
 */
@ConfigurationProperties("channelsim")
data class ModelBProperties(
    val modelB: List<String> = emptyList(),
    val webhookRetryBackoff: Duration = Duration.ofMillis(200),
    val webhookRetryLimit: Int = 8,
)

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ModelBProperties::class)
class ModelBConfig

enum class ModelBAction { CONFIRM, CONFIRM_THEN_CANCEL }

data class ModelBBookingRequest(
    val channel: String,
    val roomTypeId: String,
    val checkIn: String,
    val checkOut: String,
    val action: ModelBAction = ModelBAction.CONFIRM,
)

/** SOLD = 채널이 외부에서 확정했다(core 결과는 웹훅 응답으로 나중에 안다). SOLD_OUT_LOCAL = 채널 노출 재고가 없어 팔지 않았다. */
data class ModelBBookingResult(val outcome: String, val channel: String, val externalReservationId: String? = null)

/** 채널별 통계. 탐지율 분모는 [sold](외부 확정 수)다. core 응답의 예약 상태별 수는 [responses]에 남긴다 (중복·재전송 응답 포함). */
data class ModelBStats(
    val sold: Long,
    val soldOutLocal: Long,
    val webhooksSent: Long,
    val webhookRetries: Long,
    val webhookDuplicates: Long,
    val reordered: Long,
    val rejectCancels: Long,
    val failedWebhooks: Long,
    val outstanding: Long,
    val responses: Map<String, Long>,
)

/**
 * 모델 B(채널 선확정) 채널 (구현 명세 6절). 실제 OTA처럼 **자기가 마지막으로 받은 노출 재고**만 보고 판다.
 * 1. 숙박일마다 로컬 노출값이 1 이상이면 1씩 줄이고 외부 확정 (externalVersion 1)
 * 2. 확정 웹훅을 비동기로 보낸다: 지연(webhookDelayMs), 중복, 순서 역전(취소 v2 먼저), 응답 유실 후 재전송, 503 재시도 (모두 같은 eventId)
 * 3. core가 예약 상태 REJECTING을 보내면 외부에서 취소하고 다음 버전의 CANCELLED 웹훅을 보낸다 (ADR 0012-7)
 * 로컬 노출값은 되돌리지 않는다. 다음 재고 전송이나 대사가 core 값으로 덮는다.
 */
@Service
class ModelBChannel(
    private val core: CoreClient,
    private val store: ChannelStore,
    private val faults: FaultInjector,
    private val properties: ModelBProperties,
    private val json: JsonMapper,
    private val meterRegistry: MeterRegistry,
) : DisposableBean {

    private class Counters {
        val sold = AtomicLong()
        val soldOutLocal = AtomicLong()
        val sent = AtomicLong()
        val retries = AtomicLong()
        val duplicates = AtomicLong()
        val reordered = AtomicLong()
        val rejectCancels = AtomicLong()
        val failed = AtomicLong()
        val outstanding = AtomicInteger()
        val responses = ConcurrentHashMap<String, AtomicLong>()
    }

    private val counters = ConcurrentHashMap<String, Counters>()

    /** (channel:externalReservationId) → 외부 예약 정보. REJECTING을 받으면 다음 버전으로 취소한다. */
    private data class External(val request: ModelBBookingRequest, val total: Long, val version: AtomicLong)

    private val externals = ConcurrentHashMap<String, External>()
    private val pool = Executors.newScheduledThreadPool(8) { r -> Thread(r, "channelsim-webhook").apply { isDaemon = true } }

    fun isModelB(channel: String) = channel in properties.modelB

    fun book(request: ModelBBookingRequest): ModelBBookingResult {
        val ch = request.channel
        val c = counters(ch)
        val nights = nights(request.checkIn, request.checkOut)
        val state = store.channel(ch) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "알 수 없는 채널: $ch")
        if (!state.sellLocally(request.roomTypeId, nights)) {
            c.soldOutLocal.incrementAndGet()
            return ModelBBookingResult("SOLD_OUT_LOCAL", ch)
        }
        c.sold.incrementAndGet()
        meterRegistry.counter("channelsim.modelb.sold", "channel", ch).increment()

        val ext = "$ch-b-${UUID.randomUUID()}"
        // 채널이 받은 금액: 지금 core 견적 금액(채널이 같은 요금표를 쓴다고 가정). 실패하면 0 → core에서 가격 불일치로 잡힌다
        val total = core.quote(request.roomTypeId, request.checkIn, request.checkOut).body?.get("total")?.asLong() ?: 0L
        val external = External(request, total, AtomicLong(1))
        externals[key(ch, ext)] = external
        val confirmed = event(ext, 1, ExternalStatus.CONFIRMED, external)
        val settings = faults.settings(ch)
        if (request.action == ModelBAction.CONFIRM_THEN_CANCEL) {
            external.version.set(2)
            val cancelled = event(ext, 2, ExternalStatus.CANCELLED, external)
            if (faults.roll(ch, settings.webhookReorderRate)) {
                // 순서 역전: 취소 v2를 먼저 보내고, 그 응답이 온 뒤 생성 v1을 보낸다 (PLAN 5.3 "취소 v2 → 생성 v1")
                c.reordered.incrementAndGet()
                schedule(ch, settings.webhookDelayMs) { deliver(ch, cancelled); deliver(ch, confirmed) }
            } else {
                schedule(ch, settings.webhookDelayMs) { deliver(ch, confirmed); deliver(ch, cancelled) }
            }
        } else {
            schedule(ch, settings.webhookDelayMs) { deliver(ch, confirmed) }
        }
        return ModelBBookingResult("SOLD", ch, ext)
    }

    /** core → 채널 예약 상태 명령을 처음 반영했을 때 부른다. REJECTING이면 외부 취소 웹훅을 보낸다. */
    fun onReservationStatus(channel: String, command: ReservationStatusCommand) {
        if (command.status != REJECTING || !isModelB(channel)) return
        val external = externals[key(channel, command.externalReservationId)]
        if (external == null) {
            // 시뮬레이터가 재시작돼 외부 예약을 잊었다 → 취소할 수 없다 (core는 REJECTING에 머문다, 운영자가 본다)
            log.warn("알 수 없는 외부 예약의 거절 요청 channel={} externalReservationId={}", channel, command.externalReservationId)
            return
        }
        counters(channel).rejectCancels.incrementAndGet()
        val next = external.version.incrementAndGet()
        val event = event(command.externalReservationId, next, ExternalStatus.CANCELLED, external)
        schedule(channel, 0) { deliver(channel, event) }
    }

    fun stats(channel: String): ModelBStats {
        val c = counters(channel)
        return ModelBStats(
            c.sold.get(), c.soldOutLocal.get(), c.sent.get(), c.retries.get(), c.duplicates.get(), c.reordered.get(), c.rejectCancels.get(),
            c.failed.get(), c.outstanding.get().toLong(), c.responses.mapValues { it.value.get() },
        )
    }

    fun reset() {
        counters.clear()
        externals.clear()
    }

    override fun destroy() {
        pool.shutdownNow()
    }

    private fun schedule(channel: String, delayMs: Long, task: () -> Unit) {
        val pending = counters(channel).outstanding
        pending.incrementAndGet()
        pool.schedule({
            try {
                task()
            } catch (e: Exception) {
                log.warn("모델 B 웹훅 작업 실패 channel={}", channel, e)
            } finally {
                pending.decrementAndGet()
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    /** 한 이벤트를 받을 때까지 보낸다 (같은 eventId). 중복 장애면 한 번 더, 응답 유실 장애면 첫 응답을 버리고 다시 보낸다. */
    private fun deliver(channel: String, event: ChannelReservationEvent) {
        val c = counters(channel)
        val settings = faults.settings(channel)
        val body = json.writeValueAsString(event)
        val path = ChannelApiPaths.reservationEvents(channel)
        fun post() = core.signed(channel, "POST", path, body).also { c.sent.incrementAndGet() }

        if (faults.roll(channel, settings.webhookDuplicateRate)) {
            c.duplicates.incrementAndGet()
            post()
        }
        var response = post()
        if (faults.roll(channel, settings.webhookLossRate)) {
            // 처리는 됐지만 응답을 받지 못했다 → 채널은 같은 eventId로 다시 보낸다 (core는 DUPLICATE로 같은 결과를 준다)
            c.retries.incrementAndGet()
            response = post()
        }
        var attempt = 0
        var backoff = properties.webhookRetryBackoff.toMillis()
        while ((response.status == 0 || response.status >= 500) && attempt < properties.webhookRetryLimit) {
            Thread.sleep(backoff)
            backoff = (backoff * 2).coerceAtMost(5_000)
            attempt++
            c.retries.incrementAndGet()
            response = post()
        }
        val outcome = if (response.status == 200) response.text("status") ?: response.text("result") ?: "NONE" else "HTTP_${response.status}"
        if (response.status != 200) {
            c.failed.incrementAndGet()
            log.warn("모델 B 웹훅 최종 실패 channel={} eventId={} status={}", channel, event.eventId, response.status)
        }
        c.responses.computeIfAbsent(outcome) { AtomicLong() }.incrementAndGet()
    }

    private fun event(ext: String, version: Long, status: ExternalStatus, external: External) = ChannelReservationEvent(
        "$ext-v$version-$status", ext, version, status, external.request.roomTypeId, external.request.checkIn, external.request.checkOut,
        1, external.total, Instant.now().toString(),
    )

    private fun nights(checkIn: String, checkOut: String): List<String> {
        val start = LocalDate.parse(checkIn)
        val end = LocalDate.parse(checkOut)
        require(end.isAfter(start)) { "checkOut은 checkIn보다 늦어야 합니다" }
        return generateSequence(start) { it.plusDays(1) }.takeWhile { it.isBefore(end) }.map(LocalDate::toString).toList()
    }

    private fun counters(channel: String) = counters.computeIfAbsent(channel) { Counters() }

    private fun key(channel: String, ext: String) = "$channel:$ext"

    private companion object {
        const val REJECTING = "REJECTING"
        val log = LoggerFactory.getLogger(ModelBChannel::class.java)
    }
}

/** k6·실험 스크립트가 부르는 모델 B 판매 엔드포인트와 통계. */
@RestController
class ModelBController(private val modelB: ModelBChannel) {

    @PostMapping("/admin/traffic/book-b")
    fun book(@RequestBody request: ModelBBookingRequest): ModelBBookingResult {
        if (!Channels.isKnown(request.channel)) throw ResponseStatusException(HttpStatus.NOT_FOUND, "알 수 없는 채널: ${request.channel}")
        if (!modelB.isModelB(request.channel)) throw ResponseStatusException(HttpStatus.CONFLICT, "모델 B 채널이 아닙니다: ${request.channel}")
        return modelB.book(request)
    }

    @GetMapping("/admin/model-b/stats")
    fun stats(): Map<String, ModelBStats> = Channels.ALL.associateWith(modelB::stats)
}
