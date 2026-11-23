package com.yuhoyuho.staygate.core.reservation

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.contracts.channel.ChannelModel
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import com.yuhoyuho.staygate.core.quote.NightlyPrice
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * 예약 상태 (PLAN 5.2). Phase 1은 HOLD·CONFIRMED·EXPIRED·CANCELLED, Phase 3 모델 B는 PENDING_REVIEW·REJECTING·REJECTED를 만든다.
 * RECEIVED는 트랜잭션 안의 중간 단계라 저장하지 않는다 (ADR 0012-4).
 * 불변식: [holdsInventory]인 상태만 재고(held·confirmed)에 반영된다.
 * CHECKED_OUT도 재고에 남는다 — 체크아웃은 재고를 돌려주지 않는다(지난 숙박일도 판매된 날, ADR 0007-9).
 */
enum class ReservationStatus(val holdsInventory: Boolean) {
    HOLD(true),
    CONFIRMED(true),
    ASSIGNED(true),
    CHECKED_IN(true),
    CHECKED_OUT(true),
    EXPIRED(false),
    CANCELLED(false),

    // 모델 B (Phase 3)
    RECEIVED(false),
    PENDING_REVIEW(false),
    REJECTING(false),
    REJECTED(false),
}

/** 생성 출처. 출처별 partial unique 인덱스가 중복 생성을 영구히 막는다 (PLAN 5.3). */
enum class ReservationSource { API, CHANNEL }

data class PriceSnapshot(val nightlyPrices: List<NightlyPrice>, val total: Long, val rateVersionIds: List<String>)

/**
 * 예약. 필드명은 독립 검사기와의 스키마 계약이다 (구현 명세 3절).
 * - API 예약: clientId + creationKey(= Idempotency-Key)가 영구 생성 키, creationRequestHash로 내용 비교
 * - 채널 예약(Phase 2~): channel + externalReservationId가 영구 생성 키
 * - 모델 B 예약(Phase 3): quoteId 없음, priceSnapshot은 수신 시점 중앙 가격, reportedTotal은 채널이 받은 금액
 * - 모든 상태 전이는 현재 상태를 조건으로 한 조건부 갱신이고 성공할 때마다 version += 1
 */
@Document(Reservation.COLLECTION)
data class Reservation(
    @Id val reservationId: String,
    val source: ReservationSource,
    val clientId: String? = null,
    val creationKey: String? = null,
    val creationRequestHash: String? = null,
    val channel: String? = null,
    val externalReservationId: String? = null,
    val roomTypeId: String,
    val checkIn: String,
    val checkOut: String,
    val nights: List<String>,
    val quantity: Int,
    val quoteId: String? = null,
    val priceSnapshot: PriceSnapshot,
    val status: ReservationStatus,
    val expiresAt: Instant? = null,
    // 모델 B (ADR 0012): 채널 선확정 예약에만 채운다. 모델 A·API 예약은 null/false
    val channelModel: ChannelModel? = null,
    val reportedTotal: Long? = null,
    val priceMismatch: Boolean = false,
    val externalConfirmedAt: Instant? = null,
    // 객실 배정 (Phase 4, ADR 0013): 배정 때 채운다. assignedNights는 배정 시점에 남아 있던 숙박일(= RoomNight를 만든 날짜)
    val roomId: String? = null,
    val assignedNights: List<String>? = null,
    val assignedAt: Instant? = null,
    val checkedInAt: Instant? = null,
    val checkedOutAt: Instant? = null,
    val version: Long,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    companion object {
        const val COLLECTION = "reservations"
    }
}

@Configuration(proxyBeanMethods = false)
class ReservationSchema {

    @Bean
    fun reservationsSpec() = CollectionSpec(
        Reservation.COLLECTION,
        listOf(
            // 일반 unique 복합 인덱스는 필드가 없는 문서를 null로 보고 충돌시킨다 → 출처별 partial (PLAN 5.3)
            IndexModel(
                Indexes.ascending("clientId", "creationKey"),
                IndexOptions().name("api_creation_key").unique(true).partialFilterExpression(org.bson.Document("source", "API")),
            ),
            IndexModel(
                Indexes.ascending("channel", "externalReservationId"),
                IndexOptions().name("channel_external_id").unique(true).partialFilterExpression(org.bson.Document("source", "CHANNEL")),
            ),
            // 만료 워커: status == HOLD && expiresAt <= now (TTL 인덱스는 쓰지 않는다, PLAN 5.2)
            IndexModel(Indexes.ascending("status", "expiresAt"), IndexOptions().name("status_expires_at")),
            // 배정 워커: status == CONFIRMED && checkIn <= 오늘, 체크인 순 (ADR 0013-2)
            IndexModel(Indexes.ascending("status", "checkIn", "createdAt"), IndexOptions().name("status_check_in")),
        ),
    )
}

@Component
class ReservationStore(private val mongoTemplate: MongoTemplate) {
    fun find(reservationId: String): Reservation? = mongoTemplate.findById(reservationId, Reservation::class.java)

    /** API 예약의 영구 생성 키 조회. 멱등 기록이 TTL로 사라진 뒤의 중복 요청을 이걸로 해소한다 (PLAN 5.3). */
    fun findByCreationKey(clientId: String, creationKey: String): Reservation? = mongoTemplate.findOne(
        org.springframework.data.mongodb.core.query.Query(
            org.springframework.data.mongodb.core.query.Criteria.where("source").`is`(ReservationSource.API)
                .and("clientId").`is`(clientId)
                .and("creationKey").`is`(creationKey),
        ),
        Reservation::class.java,
    )

    /** 채널 예약의 영구 생성 키 조회 (channel_external_id partial unique 인덱스). 오래된 생성 요청 재도착도 이걸로 막는다. */
    fun findByExternalId(channel: String, externalReservationId: String): Reservation? = mongoTemplate.findOne(
        org.springframework.data.mongodb.core.query.Query(
            org.springframework.data.mongodb.core.query.Criteria.where("source").`is`(ReservationSource.CHANNEL)
                .and("channel").`is`(channel)
                .and("externalReservationId").`is`(externalReservationId),
        ),
        Reservation::class.java,
    )
}
