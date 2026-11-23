package com.yuhoyuho.staygate.core.credential

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.contracts.doorlock.CredentialIds
import com.yuhoyuho.staygate.contracts.doorlock.CredentialState
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import com.yuhoyuho.staygate.core.common.time.PROPERTY_ZONE
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.outbox.OutboxWriter
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.room.Room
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
import java.time.LocalTime

/**
 * 출입 권한 = 예약 × 객실 (PLAN 5.4·5.5, ADR 0013-4). [desiredState]는 도어락에 있어야 할 상태이고 [version]은 바뀔 때마다 1씩 오른다.
 * 회수(REVOKED) 뒤 다시 ACTIVE로 바꾸는 경로는 없다 (D-5). 필드명은 독립 검사기와의 스키마 계약이다.
 * - [issueConfirmedAt]·[revokeConfirmedAt]: 도어락이 그 버전 이상을 반영했다고 처음 확인된 시각 (D-9, 전달 워커가 남긴다)
 */
@Document(Credential.COLLECTION)
data class Credential(
    @Id val credentialId: String,
    val reservationId: String,
    val roomId: String,
    val deviceId: String,
    val desiredState: CredentialState,
    val validFrom: Instant,
    val validUntil: Instant,
    val version: Long,
    val issuedAt: Instant,
    val revokeRequestedAt: Instant? = null,
    val issueConfirmedAt: Instant? = null,
    val revokeConfirmedAt: Instant? = null,
    val updatedAt: Instant,
) {
    companion object {
        const val COLLECTION = "credentials"

        /** 권한 유효기간: 체크인일 15:00 ~ 체크아웃일 11:00 (숙소 시간대, PLAN 5.5). */
        val CHECK_IN_TIME: LocalTime = LocalTime.of(15, 0)
        val CHECK_OUT_TIME: LocalTime = LocalTime.of(11, 0)

        fun validFrom(checkIn: String): Instant = StayDates.parse(checkIn).atTime(CHECK_IN_TIME).atZone(PROPERTY_ZONE).toInstant()

        fun validUntil(checkOut: String): Instant = StayDates.parse(checkOut).atTime(CHECK_OUT_TIME).atZone(PROPERTY_ZONE).toInstant()
    }
}

@Configuration(proxyBeanMethods = false)
class CredentialSchema {
    @Bean
    fun credentialsSpec() = CollectionSpec(
        Credential.COLLECTION,
        listOf(
            IndexModel(Indexes.ascending("reservationId"), IndexOptions().name("reservation")),
            // 회수 미확인 감시 (ADR 0013-10)
            IndexModel(Indexes.ascending("desiredState", "revokeConfirmedAt", "revokeRequestedAt"), IndexOptions().name("revoke_watch")),
            // 도어락 대사 대상 (유효기간이 아직 의미 있는 권한)
            IndexModel(Indexes.ascending("validUntil"), IndexOptions().name("valid_until")),
        ),
    )
}

/**
 * 권한 발급·회수. 예약 전이와 **같은 트랜잭션**에서만 부른다 (호출자가 연다). 바뀔 때마다 Outbox CREDENTIAL 이벤트를 남기고,
 * 전달 워커가 최신 상태를 도어락에 보낸다 (ADR 0013-8).
 */
@Component
class CredentialService(private val mongoTemplate: MongoTemplate, private val outbox: OutboxWriter) {

    fun find(credentialId: String): Credential? = mongoTemplate.findById(credentialId, Credential::class.java)

    fun forReservation(reservationId: String): List<Credential> =
        mongoTemplate.find(Query(Criteria.where("reservationId").`is`(reservationId)), Credential::class.java)

    /** 배정 때 v1 ACTIVE 발급 (D-6). */
    fun issueWithin(reservation: Reservation, room: Room, now: Instant): Credential {
        val credential = mongoTemplate.insert(
            Credential(
                credentialId = CredentialIds.of(reservation.reservationId, room.roomId),
                reservationId = reservation.reservationId,
                roomId = room.roomId,
                deviceId = room.doorlockDeviceId,
                desiredState = CredentialState.ACTIVE,
                validFrom = Credential.validFrom(reservation.checkIn),
                validUntil = Credential.validUntil(reservation.checkOut),
                version = 1,
                issuedAt = now,
                updatedAt = now,
            ),
        )
        outbox.credential(credential.credentialId, credential.version)
        return credential
    }

    /** 예약의 활성 권한을 모두 회수한다 (ASSIGNED 취소, 체크아웃). 이미 회수된 권한은 건드리지 않는다. 회수한 권한. */
    fun revokeWithin(reservationId: String, now: Instant): List<Credential> =
        mongoTemplate.find(
            Query(Criteria.where("reservationId").`is`(reservationId).and("desiredState").`is`(CredentialState.ACTIVE)),
            Credential::class.java,
        ).mapNotNull { active ->
            mongoTemplate.findAndModify(
                Query(Criteria.where("_id").`is`(active.credentialId).and("version").`is`(active.version)),
                Update().set("desiredState", CredentialState.REVOKED).set("revokeRequestedAt", now).set("updatedAt", now).inc("version", 1),
                FindAndModifyOptions.options().returnNew(true),
                Credential::class.java,
            )?.also { outbox.credential(it.credentialId, it.version) }
        }
}
