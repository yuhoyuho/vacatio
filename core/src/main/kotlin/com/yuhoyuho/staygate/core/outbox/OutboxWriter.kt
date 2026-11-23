package com.yuhoyuho.staygate.core.outbox

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import com.yuhoyuho.staygate.core.common.time.nowMillis
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.util.UUID

enum class AggregateType { RESERVATION, INVENTORY, CREDENTIAL }

/**
 * Transactional Outbox 기록 (ADR 0003). 리소스 키와 버전만 남긴다.
 * 내용(payload)은 Phase 2 워커가 보내기 직전에 리소스의 최신 상태를 다시 읽어 만든다 (상태 기반 전송).
 * - RESERVATION: aggregateKey = reservationId, aggregateVersion = Reservation.version
 * - INVENTORY: aggregateKey = "roomTypeId:date", aggregateVersion = InventoryDay.version
 *
 * [dispatched]: 디스패처가 대상별 전달 작업(outbox_deliveries)으로 나눈 뒤 true로 바꾼다 (ADR 0008-1).
 */
@Document(OutboxEvent.COLLECTION)
data class OutboxEvent(
    @Id val eventId: String,
    val aggregateType: AggregateType,
    val aggregateKey: String,
    val aggregateVersion: Long,
    val type: String,
    val occurredAt: Instant,
    val dispatched: Boolean = false,
    val dispatchedAt: Instant? = null,
) {
    companion object {
        const val COLLECTION = "outbox_events"
    }
}

@Configuration(proxyBeanMethods = false)
class OutboxSchema {
    @Bean
    fun outboxEventsSpec() = CollectionSpec(
        OutboxEvent.COLLECTION,
        listOf(
            IndexModel(Indexes.ascending("occurredAt"), IndexOptions().name("occurred_at")),
            // 디스패처: dispatched == false를 occurredAt 순으로
            IndexModel(Indexes.ascending("dispatched", "occurredAt"), IndexOptions().name("dispatched_occurred_at")),
        ),
    )
}

/**
 * 도메인 변경과 같은 트랜잭션 안에서만 부른다. 트랜잭션이 롤백되면 이벤트도 사라진다.
 *
 * `occurredAt`은 **기록하는 시점**의 시각이다 (ADR 0010-1). 도메인 작업의 업무 시각(예: 만료 워커의 배치 시작 시각)을 쓰면
 * 앞선 처리 시간이 전파 지연에 섞인다. PLAN 7절의 전파 지연은 "이벤트 생성"부터다. 기록 시점도 커밋보다 조금 이르므로 보수적이다.
 */
@Component
class OutboxWriter(private val mongoTemplate: MongoTemplate, private val clock: Clock) {

    fun reservation(reservationId: String, version: Long, type: String) =
        write(AggregateType.RESERVATION, reservationId, version, type)

    fun inventory(roomTypeId: String, date: String, version: Long) =
        write(AggregateType.INVENTORY, "$roomTypeId:$date", version, INVENTORY_CHANGED)

    /** 출입 권한 변경 (ADR 0013-8). 내용은 전달 워커가 보내기 직전에 권한 문서의 최신 상태로 만든다. */
    fun credential(credentialId: String, version: Long) =
        write(AggregateType.CREDENTIAL, credentialId, version, CREDENTIAL_CHANGED)

    private fun write(type: AggregateType, key: String, version: Long, eventType: String) {
        mongoTemplate.insert(OutboxEvent(UUID.randomUUID().toString(), type, key, version, eventType, clock.nowMillis()))
    }

    companion object {
        const val INVENTORY_CHANGED = "INVENTORY_CHANGED"
        const val CREDENTIAL_CHANGED = "CREDENTIAL_CHANGED"
    }
}
