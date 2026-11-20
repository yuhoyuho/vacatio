package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.inbound.ExternalReservationState
import com.yuhoyuho.staygate.core.inbound.InboundEvent
import com.yuhoyuho.staygate.core.inventory.InventoryLedgerEntry
import com.yuhoyuho.staygate.core.outbox.AggregateType
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.outbox.OutboxEvent
import com.yuhoyuho.staygate.core.reservation.ReservationStore
import com.yuhoyuho.staygate.core.review.ReservationSummary
import com.yuhoyuho.staygate.core.review.ReviewItem
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/** 같은 시각이면 이 순서로 놓는다 (원인 → 결과: 받은 이벤트 → 상태 전이 → 재고 → 검토 → 외부 상태 → 전달). */
enum class TimelineKind { INBOUND, STATUS, INVENTORY, REVIEW_OPENED, REVIEW_RESOLVED, EXTERNAL_STATE, DELIVERY }

data class TimelineEntry(val at: Instant, val kind: TimelineKind, val detail: String)

data class Timeline(val reservation: ReservationSummary, val entries: List<TimelineEntry>)

/**
 * 예약 타임라인 (PLAN 5.8, ADR 0012-9). 새 이력 컬렉션 없이 이미 있는 기록을 모은다:
 * 상태 전이 = Outbox 예약 이벤트, 재고 = 원장, 전달 = 채널별 전달 작업(현재 상태), 모델 B = 받은 이벤트·외부 상태, 검토 = 리뷰 항목.
 * 한계: Outbox·받은 이벤트의 보존 기간(TTL)이 지나면 그 항목은 빠진다 (README).
 */
@Service
class TimelineService(private val mongoTemplate: MongoTemplate, private val reservations: ReservationStore) {

    fun timeline(reservationId: String): Timeline {
        val r = reservations.find(reservationId) ?: throw StayGateException(ErrorCode.RESERVATION_NOT_FOUND, "예약이 없습니다 reservationId=$reservationId")
        val entries = mutableListOf<TimelineEntry>()

        if (r.channel != null && r.externalReservationId != null) {
            val byExternal = Criteria.where("channel").`is`(r.channel).and("externalReservationId").`is`(r.externalReservationId)
            mongoTemplate.find(Query(byExternal), InboundEvent::class.java).forEach {
                entries += TimelineEntry(it.receivedAt, TimelineKind.INBOUND, "${it.externalStatus} v${it.externalVersion} → ${it.result} (eventId=${it.eventId})")
            }
            mongoTemplate.find(Query(byExternal), ExternalReservationState::class.java).forEach {
                entries += TimelineEntry(it.updatedAt, TimelineKind.EXTERNAL_STATE, "${it.channel}/${it.externalReservationId} 마지막 외부 상태 ${it.lastExternalStatus} v${it.lastExternalVersion}")
            }
        }
        mongoTemplate.find(
            Query(Criteria.where("aggregateType").`is`(AggregateType.RESERVATION).and("aggregateKey").`is`(reservationId)),
            OutboxEvent::class.java,
        ).forEach { entries += TimelineEntry(it.occurredAt, TimelineKind.STATUS, "${it.type} v${it.aggregateVersion}") }
        mongoTemplate.find(Query(Criteria.where("reservationId").`is`(reservationId)), InventoryLedgerEntry::class.java).forEach {
            entries += TimelineEntry(
                it.at, TimelineKind.INVENTORY,
                "${it.transition} ${it.roomTypeId}:${it.date} held${signed(it.heldDelta)} confirmed${signed(it.confirmedDelta)} (재고 v${it.version})",
            )
        }
        mongoTemplate.find(Query(Criteria.where("reservationId").`is`(reservationId)), ReviewItem::class.java).forEach {
            entries += TimelineEntry(it.createdAt, TimelineKind.REVIEW_OPENED, "${it.type} ${it.detail}")
            it.resolvedAt?.let { at -> entries += TimelineEntry(at, TimelineKind.REVIEW_RESOLVED, "${it.type} ${it.resolution}") }
        }
        mongoTemplate.find(
            Query(Criteria.where("resourceType").`is`(ResourceType.RESERVATION).and("resourceKey").`is`(reservationId)),
            OutboxDelivery::class.java,
        ).forEach {
            entries += TimelineEntry(
                it.updatedAt, TimelineKind.DELIVERY,
                "${it.destination} ${it.status} 반영 v${it.sentVersion} / 목표 v${it.targetVersion} 시도 ${it.attempts}${it.lastError?.let { e -> " 오류: $e" } ?: ""}",
            )
        }
        return Timeline(ReservationSummary.of(r), entries.sortedWith(compareBy({ it.at }, { it.kind.ordinal })))
    }

    private fun signed(delta: Int) = if (delta >= 0) "+$delta" else "$delta"
}

@RestController
class TimelineController(private val service: TimelineService) {

    @GetMapping("/admin/reservations/{reservationId}/timeline")
    fun timeline(@PathVariable reservationId: String): Timeline = service.timeline(reservationId)
}
