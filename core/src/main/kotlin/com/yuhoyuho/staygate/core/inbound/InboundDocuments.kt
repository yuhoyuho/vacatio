package com.yuhoyuho.staygate.core.inbound

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.contracts.channel.ExternalStatus
import com.yuhoyuho.staygate.contracts.channel.InboundResult
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.dao.DuplicateKeyException
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * 받은 예약 이벤트 (구현 명세 3절). (channel, eventId)가 같은 재전송을 가린다. 처리 결과와 **같은 트랜잭션**에서 기록하므로
 * 커밋된 기록은 항상 결과를 갖는다 (HOLD 멱등 기록과 같은 방식, ADR 0007-5). 7일 뒤 TTL로 지운다.
 * 그 뒤의 재전송은 [ExternalReservationState]의 버전 비교가 STALE로 막는다.
 */
@Document(InboundEvent.COLLECTION)
data class InboundEvent(
    @Id val id: String? = null,
    val channel: String,
    val eventId: String,
    val requestHash: String,
    val externalReservationId: String,
    val externalVersion: Long,
    val externalStatus: ExternalStatus,
    val result: InboundResult? = null,
    val reservationId: String? = null,
    val status: String? = null,
    val receivedAt: Instant,
) {
    companion object {
        const val COLLECTION = "inbound_events"
    }
}

/**
 * 채널이 알려 준 외부 예약 상태의 최신 버전 (PLAN 5.3 순서 역전). 예약이 없어도 남기고 지우지 않는다:
 * 취소 v2가 생성 v1보다 먼저 와도, 이 문서가 있어 v1이 STALE이 된다.
 */
@Document(ExternalReservationState.COLLECTION)
data class ExternalReservationState(
    @Id val id: String? = null,
    val channel: String,
    val externalReservationId: String,
    val lastExternalVersion: Long,
    val lastExternalStatus: ExternalStatus,
    val reservationId: String? = null,
    val updatedAt: Instant,
) {
    companion object {
        const val COLLECTION = "external_reservation_states"
    }
}

@Configuration(proxyBeanMethods = false)
class InboundSchema {
    @Bean
    fun inboundEventsSpec() = CollectionSpec(
        InboundEvent.COLLECTION,
        listOf(
            IndexModel(Indexes.ascending("channel", "eventId"), IndexOptions().name("channel_event_id").unique(true)),
            IndexModel(Indexes.ascending("receivedAt"), IndexOptions().name("ttl_received_at").expireAfter(7L, TimeUnit.DAYS)),
        ),
    )

    @Bean
    fun externalReservationStatesSpec() = CollectionSpec(
        ExternalReservationState.COLLECTION,
        listOf(
            IndexModel(Indexes.ascending("channel", "externalReservationId"), IndexOptions().name("channel_external_id").unique(true)),
            IndexModel(Indexes.ascending("reservationId"), IndexOptions().name("reservation_id")),
        ),
    )
}

/** 트랜잭션은 호출자가 연다. */
@Component
class InboundEventStore(private val mongoTemplate: MongoTemplate) {

    /** 트랜잭션 안에서 가장 먼저 부른다. 이미 커밋돼 있으면 DuplicateKeyException, 같은 이벤트가 처리 중이면 WriteConflict. */
    fun begin(record: InboundEvent): InboundEvent = mongoTemplate.insert(record)

    fun complete(channel: String, eventId: String, result: InboundResult, reservationId: String?, status: String?) {
        mongoTemplate.updateFirst(
            byKey(channel, eventId),
            Update().set("result", result).set("reservationId", reservationId).set("status", status),
            InboundEvent::class.java,
        )
    }

    fun find(channel: String, eventId: String): InboundEvent? = mongoTemplate.findOne(byKey(channel, eventId), InboundEvent::class.java)

    private fun byKey(channel: String, eventId: String) = Query(Criteria.where("channel").`is`(channel).and("eventId").`is`(eventId))
}

/** 같은 외부 예약의 외부 상태 문서를 두 트랜잭션이 동시에 처음 만들려 했다. 트랜잭션 전체를 다시 실행한다. */
class ExternalStateCreationRace(cause: Throwable) : RuntimeException("외부 상태 최초 생성 경합", cause)

@Component
class ExternalStateStore(private val mongoTemplate: MongoTemplate) {

    fun find(channel: String, externalReservationId: String): ExternalReservationState? =
        mongoTemplate.findOne(byKey(channel, externalReservationId), ExternalReservationState::class.java)

    fun findByReservation(reservationId: String): ExternalReservationState? =
        mongoTemplate.findOne(Query(Criteria.where("reservationId").`is`(reservationId)), ExternalReservationState::class.java)

    fun create(state: ExternalReservationState) {
        try {
            mongoTemplate.insert(state)
        } catch (e: DuplicateKeyException) {
            // 다른 트랜잭션이 먼저 커밋했다. 다시 실행하면 그 문서를 읽고 버전을 비교한다 (구현 명세 10절)
            throw ExternalStateCreationRace(e)
        }
    }

    /** 저장된 버전보다 클 때만 올린다. 바꿨으면 true. 동시에 바꾸려는 트랜잭션끼리는 쓰기 충돌 → 재시도 → 늦은 쪽이 STALE. */
    fun advance(channel: String, externalReservationId: String, version: Long, status: ExternalStatus, at: Instant): Boolean =
        mongoTemplate.updateFirst(
            byKey(channel, externalReservationId).addCriteria(Criteria.where("lastExternalVersion").lt(version)),
            Update().set("lastExternalVersion", version).set("lastExternalStatus", status).set("updatedAt", at),
            ExternalReservationState::class.java,
        ).modifiedCount == 1L

    fun link(channel: String, externalReservationId: String, reservationId: String) {
        mongoTemplate.updateFirst(byKey(channel, externalReservationId), Update().set("reservationId", reservationId), ExternalReservationState::class.java)
    }

    private fun byKey(channel: String, externalReservationId: String) =
        Query(Criteria.where("channel").`is`(channel).and("externalReservationId").`is`(externalReservationId))
}
