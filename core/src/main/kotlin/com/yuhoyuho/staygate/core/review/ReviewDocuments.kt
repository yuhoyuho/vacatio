package com.yuhoyuho.staygate.core.review

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.FindAndModifyOptions
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

/** 운영자 검토 항목 종류 (PLAN 5.2·5.6). */
enum class ReviewType {
    /** 모델 B 외부 확정인데 재고를 확보하지 못했다 → 예약 PENDING_REVIEW */
    MODEL_B_CONFLICT,

    /** 채널이 받은 금액과 중앙 가격이 다르다. 예약 진행은 막지 않는다 */
    PRICE_MISMATCH,

    /** 체크인 당일 빈 객실이 없다 (배정 전제가 깨짐). 예약은 CONFIRMED로 남고 다음 회차에 다시 시도한다 (ADR 0013-11) */
    ROOM_ASSIGNMENT_FAILED,

    /** 회수를 요청한 지 15분이 지나도 도어락이 확인하지 않았다 → 현장 조치 (ADR 0013-10) */
    DOORLOCK_REVOKE_UNCONFIRMED,
}

enum class ReviewStatus { OPEN, RESOLVED }

/**
 * 처리 결과. EXTERNALLY_CANCELLED는 운영자 처리 전에 채널이 예약을 취소해 저절로 끝난 경우다.
 * CONFIRMED_LATE는 운영자 처리 전에 시스템이 늦게나마 해결한 경우다 (늦은 배정, 늦은 회수 확인. ADR 0013-10·11).
 * RESERVATION_ENDED는 운영자 처리 전에 예약이 우리 쪽에서 끝나(취소) 처리할 것이 없어진 경우다 (코드 리뷰).
 */
enum class ReviewResolution { ACCEPTED, REJECTED, ACKNOWLEDGED, EXTERNALLY_CANCELLED, CONFIRMED_LATE, RESERVATION_ENDED }

/**
 * 리뷰 큐 항목 (구현 명세 3절). 예약 상태와 같은 트랜잭션에서 만들고 닫는다.
 * 한 예약에 같은 종류의 OPEN 항목은 하나뿐이다 (partial unique 인덱스).
 */
@Document(ReviewItem.COLLECTION)
data class ReviewItem(
    @Id val id: String,
    val type: ReviewType,
    val reservationId: String,
    val channel: String?,
    val status: ReviewStatus,
    val resolution: ReviewResolution? = null,
    val detail: String,
    val createdAt: Instant,
    val resolvedAt: Instant? = null,
) {
    companion object {
        const val COLLECTION = "review_items"
    }
}

@Configuration(proxyBeanMethods = false)
class ReviewSchema {
    @Bean
    fun reviewItemsSpec() = CollectionSpec(
        ReviewItem.COLLECTION,
        listOf(
            IndexModel(Indexes.ascending("status", "createdAt"), IndexOptions().name("status_created_at")),
            IndexModel(
                Indexes.ascending("reservationId", "type"),
                IndexOptions().name("open_reservation_type").unique(true).partialFilterExpression(org.bson.Document("status", ReviewStatus.OPEN.name)),
            ),
        ),
    )
}

/** 트랜잭션은 호출자가 연다. 모든 닫기는 `status == OPEN` 조건부라 두 번 닫히지 않는다. */
@Component
class ReviewItemStore(private val mongoTemplate: MongoTemplate) {

    fun open(type: ReviewType, reservationId: String, channel: String?, detail: String, at: Instant): ReviewItem =
        mongoTemplate.insert(ReviewItem(UUID.randomUUID().toString(), type, reservationId, channel, ReviewStatus.OPEN, detail = detail, createdAt = at))

    fun find(id: String): ReviewItem? = mongoTemplate.findById(id, ReviewItem::class.java)

    fun findOpen(reservationId: String, type: ReviewType): ReviewItem? = mongoTemplate.findOne(
        Query(Criteria.where("reservationId").`is`(reservationId).and("type").`is`(type).and("status").`is`(ReviewStatus.OPEN)),
        ReviewItem::class.java,
    )

    /** 운영자가 이 예약·종류를 이미 확인 처리했는가. 감시·배정 워커는 확인된 항목을 다시 열지 않는다 (현장 조치 완료, 코드 리뷰). */
    fun wasAcknowledged(reservationId: String, type: ReviewType): Boolean = mongoTemplate.exists(
        Query(Criteria.where("reservationId").`is`(reservationId).and("type").`is`(type).and("resolution").`is`(ReviewResolution.ACKNOWLEDGED)),
        ReviewItem::class.java,
    )

    fun forReservation(reservationId: String): List<ReviewItem> =
        mongoTemplate.find(Query(Criteria.where("reservationId").`is`(reservationId)), ReviewItem::class.java)

    /** OPEN이면 닫고 닫은 뒤 문서를 돌려준다. 이미 닫혔으면 null. */
    fun resolve(id: String, resolution: ReviewResolution, at: Instant): ReviewItem? = mongoTemplate.findAndModify(
        Query(Criteria.where("_id").`is`(id).and("status").`is`(ReviewStatus.OPEN)),
        Update().set("status", ReviewStatus.RESOLVED).set("resolution", resolution).set("resolvedAt", at),
        FindAndModifyOptions.options().returnNew(true),
        ReviewItem::class.java,
    )

    /** 예약의 [type] OPEN 항목을 닫는다 (외부 취소 등). 닫은 건수. */
    fun resolveOpen(reservationId: String, type: ReviewType, resolution: ReviewResolution, at: Instant): Long = mongoTemplate.updateMulti(
        Query(Criteria.where("reservationId").`is`(reservationId).and("type").`is`(type).and("status").`is`(ReviewStatus.OPEN)),
        Update().set("status", ReviewStatus.RESOLVED).set("resolution", resolution).set("resolvedAt", at),
        ReviewItem::class.java,
    ).modifiedCount
}
