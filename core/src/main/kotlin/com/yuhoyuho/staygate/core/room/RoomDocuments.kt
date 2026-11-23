package com.yuhoyuho.staygate.core.room

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.annotation.Id
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * 실제 객실 (PLAN 5.5). 재고는 객실 타입 단위이고, 도어락은 객실 단위다. 같은 타입의 객실은 모두 동등하다 (배정 전제, ADR 0013-3).
 * 필드명은 독립 검사기와의 스키마 계약이다.
 */
@Document(Room.COLLECTION)
data class Room(
    @Id val roomId: String,
    val propertyId: String,
    val roomTypeId: String,
    val doorlockDeviceId: String,
) {
    companion object {
        const val COLLECTION = "rooms"
    }
}

/**
 * 객실 × 숙박일 점유 (ADR 0013-1). `_id = roomId:date` + unique `(roomId, date)`가 같은 객실 같은 날짜의 이중 배정을 막는다.
 * 체크아웃 뒤에도 남기고 취소일 때만 지운다 (ADR 0013-13).
 */
@Document(RoomNight.COLLECTION)
data class RoomNight(
    @Id val id: String,
    val roomId: String,
    val roomTypeId: String,
    val date: String,
    val reservationId: String,
    val createdAt: Instant,
) {
    companion object {
        const val COLLECTION = "room_nights"

        fun idOf(roomId: String, date: String) = "$roomId:$date"
    }
}

@Configuration(proxyBeanMethods = false)
class RoomSchema {
    @Bean
    fun roomsSpec() = CollectionSpec(
        Room.COLLECTION,
        listOf(
            IndexModel(Indexes.ascending("roomTypeId", "_id"), IndexOptions().name("room_type_room")),
            IndexModel(Indexes.ascending("doorlockDeviceId"), IndexOptions().name("doorlock_device").unique(true)),
        ),
    )

    @Bean
    fun roomNightsSpec() = CollectionSpec(
        RoomNight.COLLECTION,
        listOf(
            IndexModel(Indexes.ascending("roomId", "date"), IndexOptions().name("room_date").unique(true)),
            IndexModel(Indexes.ascending("reservationId"), IndexOptions().name("reservation")),
            IndexModel(Indexes.ascending("roomTypeId", "date"), IndexOptions().name("room_type_date")),
        ),
    )
}

/** 트랜잭션은 호출자가 연다. */
@Component
class RoomStore(private val mongoTemplate: MongoTemplate) {

    fun find(roomId: String): Room? = mongoTemplate.findById(roomId, Room::class.java)

    /** 객실 타입의 객실을 roomId 오름차순으로 (D-3: 빈 객실 중 가장 작은 번호). */
    fun ofType(roomTypeId: String): List<Room> =
        mongoTemplate.find(Query(Criteria.where("roomTypeId").`is`(roomTypeId)).with(Sort.by("_id")), Room::class.java)

    /** [dates] 중 하루라도 점유된 객실 id. */
    fun occupied(roomTypeId: String, dates: List<String>): Set<String> = mongoTemplate.find(
        Query(Criteria.where("roomTypeId").`is`(roomTypeId).and("date").`in`(dates)).apply { fields().include("roomId") },
        org.bson.Document::class.java,
        RoomNight.COLLECTION,
    ).mapTo(mutableSetOf()) { it.getString("roomId") }

    /** 숙박일마다 RoomNight를 넣는다. 이미 점유됐으면 DuplicateKeyException (호출자의 트랜잭션 abort). */
    fun occupy(room: Room, dates: List<String>, reservationId: String, now: Instant) {
        dates.forEach { date ->
            mongoTemplate.insert(RoomNight(RoomNight.idOf(room.roomId, date), room.roomId, room.roomTypeId, date, reservationId, now))
        }
    }

    /** 예약의 점유를 모두 지운다 (취소). 지운 건수. */
    fun release(reservationId: String): Long =
        mongoTemplate.remove(Query(Criteria.where("reservationId").`is`(reservationId)), RoomNight::class.java).deletedCount
}
