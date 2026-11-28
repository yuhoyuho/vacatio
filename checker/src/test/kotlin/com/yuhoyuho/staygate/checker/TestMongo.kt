package com.yuhoyuho.staygate.checker

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.client.MongoDatabase
import org.bson.Document
import org.testcontainers.mongodb.MongoDBContainer

/**
 * 검사기 테스트들이 함께 쓰는 Mongo(단일 노드 replica set). 처음 쓸 때 한 번만 띄운다.
 * 테스트 클래스는 `@Testcontainers(disabledWithoutDocker = true)`를 붙여 Docker가 없으면 건너뛴다(CI는 skip 0 강제).
 */
object TestMongo {
    const val DB = "staygate"

    val container: MongoDBContainer by lazy {
        MongoDBContainer(System.getProperty("staygate.mongo.image") ?: error("staygate.mongo.image 시스템 속성이 없습니다 (Gradle로 실행)"))
            .withReplicaSet()
            .apply { start() }
    }

    val uri: String get() = container.getReplicaSetUrl(DB)

    val client: MongoClient by lazy { MongoClients.create(uri) }

    val database: MongoDatabase get() = client.getDatabase(DB)

    fun reset() {
        listOf("inventory_days", "inventory_ledger", "reservations", "external_reservation_states", "rooms", "room_nights", "credentials", "quotes", "rate_versions").forEach { name ->
            database.getCollection(name).drop()
            database.createCollection(name)
        }
    }
}

/**
 * core가 쓰는 문서 모양 그대로 원시 문서를 넣는다 (core 코드를 쓰지 않는다, ADR 0005).
 * 필드명은 구현 명세 3절의 스키마 계약을 따른다.
 */
class Seed(private val db: MongoDatabase = TestMongo.database) {

    fun day(roomTypeId: String, date: String, total: Int, held: Int = 0, confirmed: Int = 0, version: Long = 0) = apply {
        db.getCollection("inventory_days").insertOne(
            Document(mapOf("propertyId" to "p1", "roomTypeId" to roomTypeId, "date" to date, "total" to total, "held" to held, "confirmed" to confirmed, "version" to version)),
        )
    }

    fun ledger(roomTypeId: String, date: String, version: Long, reservationId: String, transition: String, heldDelta: Int, confirmedDelta: Int) = apply {
        db.getCollection("inventory_ledger").insertOne(
            Document(
                mapOf(
                    "roomTypeId" to roomTypeId, "date" to date, "version" to version, "reservationId" to reservationId,
                    "transition" to transition, "heldDelta" to heldDelta, "confirmedDelta" to confirmedDelta,
                ),
            ),
        )
    }

    fun reservation(id: String, roomTypeId: String, nights: List<String>, status: String, quantity: Int = 1) = apply {
        db.getCollection("reservations").insertOne(
            Document(mapOf("_id" to id, "source" to "API", "roomTypeId" to roomTypeId, "nights" to nights, "status" to status, "quantity" to quantity)),
        )
    }

    /** 모델 B 예약 (channelModel=B, source=CHANNEL). */
    fun modelB(id: String, roomTypeId: String, nights: List<String>, status: String, channel: String = "airbnb", ext: String = "$channel-$id") = apply {
        db.getCollection("reservations").insertOne(
            Document(
                mapOf(
                    "_id" to id, "source" to "CHANNEL", "channel" to channel, "externalReservationId" to ext, "channelModel" to "B",
                    "roomTypeId" to roomTypeId, "nights" to nights, "status" to status, "quantity" to 1,
                ),
            ),
        )
    }

    /** 객실 (rooms, Phase 4). */
    fun room(roomId: String, roomTypeId: String) = apply {
        db.getCollection("rooms").insertOne(Document(mapOf("_id" to roomId, "propertyId" to "p1", "roomTypeId" to roomTypeId, "doorlockDeviceId" to "dl-$roomId")))
    }

    /** 객실 × 숙박일 점유 (room_nights). 검사기 테스트 DB에는 unique 인덱스가 없어 중복도 넣을 수 있다. */
    fun roomNight(roomId: String, roomTypeId: String, date: String, reservationId: String, id: String = "$roomId:$date") = apply {
        db.getCollection("room_nights").insertOne(
            Document(mapOf("_id" to id, "roomId" to roomId, "roomTypeId" to roomTypeId, "date" to date, "reservationId" to reservationId)),
        )
    }

    /** 배정 이후 상태의 예약 (roomId·assignedNights·checkIn·checkOut 포함). */
    fun assigned(id: String, roomTypeId: String, nights: List<String>, checkOut: String, status: String, roomId: String?) = apply {
        db.getCollection("reservations").insertOne(
            Document(
                mapOf(
                    "_id" to id, "source" to "API", "roomTypeId" to roomTypeId, "nights" to nights, "checkIn" to nights.first(), "checkOut" to checkOut,
                    "status" to status, "quantity" to 1, "roomId" to roomId, "assignedNights" to roomId?.let { nights },
                ),
            ),
        )
    }

    /** 출입 권한 (credentials). 시각은 Date로 저장한다 (core의 Instant 매핑과 같다). */
    fun credential(reservationId: String, roomId: String, state: String, version: Long, validFrom: String, validUntil: String) = apply {
        db.getCollection("credentials").insertOne(
            Document(
                mapOf(
                    "_id" to "$reservationId:$roomId", "reservationId" to reservationId, "roomId" to roomId, "deviceId" to "dl-$roomId",
                    "desiredState" to state, "version" to version,
                    "validFrom" to java.util.Date.from(java.time.Instant.parse(validFrom)),
                    "validUntil" to java.util.Date.from(java.time.Instant.parse(validUntil)),
                ),
            ),
        )
    }

    /** 모델 B 외부 상태 (external_reservation_states). */
    fun externalState(channel: String, ext: String, version: Long, status: String, reservationId: String?) = apply {
        db.getCollection("external_reservation_states").insertOne(
            Document(
                mapOf(
                    "channel" to channel, "externalReservationId" to ext, "lastExternalVersion" to version,
                    "lastExternalStatus" to status, "reservationId" to reservationId,
                ),
            ),
        )
    }

    /** 요금 버전 (rate_versions, ADR 0014 P-1). [_id]는 core처럼 ObjectId다. */
    fun rate(id: org.bson.types.ObjectId, roomTypeId: String, date: String, price: Long, version: Int, runKey: String? = null) = apply {
        val doc = Document(mapOf("_id" to id, "roomTypeId" to roomTypeId, "date" to date, "price" to price, "version" to version, "source" to if (runKey == null) "SEED" else "BATCH"))
        runKey?.let { doc["pricingRunKey"] = it }
        db.getCollection("rate_versions").insertOne(doc)
    }

    /** 견적 (quotes). [nightly]: (date, price, rateVersionId). */
    fun quote(id: String, roomTypeId: String, nightly: List<Triple<String, Long, String>>, total: Long = nightly.sumOf { it.second }) = apply {
        db.getCollection("quotes").insertOne(
            Document(mapOf("_id" to id, "roomTypeId" to roomTypeId, "quantity" to 1, "nightlyPrices" to nightly.map(::nightlyDoc), "total" to total)),
        )
    }

    /** 가격 스냅샷이 있는 API 예약. [quoteId]가 null이면 견적 없는 예약(모델 B 모양). */
    fun priced(
        id: String,
        roomTypeId: String,
        quoteId: String?,
        nightly: List<Triple<String, Long, String>>,
        total: Long = nightly.sumOf { it.second },
        rateVersionIds: List<String> = nightly.map { it.third },
        status: String = "REJECTED", // 원장이 필요 없는 상태 → 가격 검사만 따로 본다
    ) = apply {
        val doc = Document(
            mapOf(
                "_id" to id, "source" to "API", "roomTypeId" to roomTypeId, "nights" to nightly.map { it.first }, "status" to status, "quantity" to 1,
                "priceSnapshot" to Document(mapOf("nightlyPrices" to nightly.map(::nightlyDoc), "total" to total, "rateVersionIds" to rateVersionIds)),
            ),
        )
        quoteId?.let { doc["quoteId"] = it }
        db.getCollection("reservations").insertOne(doc)
    }

    private fun nightlyDoc(n: Triple<String, Long, String>) = Document(mapOf("date" to n.first, "price" to n.second, "rateVersionId" to n.third))

    /**
     * 한 날짜(total)에 대해 예약 상태 목록을 받아, 앱이 실제로 남겼을 재고 카운터·원장·예약을 일관되게 만든다.
     * 상태별 전이: HOLD=[HOLD], CONFIRMED=[HOLD,CONFIRM], EXPIRED=[HOLD,EXPIRE], CANCELLED=[HOLD,CANCEL]
     */
    fun consistent(roomTypeId: String, date: String, total: Int, statuses: List<String>) = apply {
        var version = 0L
        var held = 0
        var confirmed = 0
        statuses.forEachIndexed { i, status ->
            val id = "$roomTypeId-$date-r$i"
            reservation(id, roomTypeId, listOf(date), status)
            ledger(roomTypeId, date, ++version, id, "HOLD", 1, 0); held++
            when (status) {
                "CONFIRMED" -> { ledger(roomTypeId, date, ++version, id, "CONFIRM", -1, 1); held--; confirmed++ }
                "EXPIRED" -> { ledger(roomTypeId, date, ++version, id, "EXPIRE", -1, 0); held-- }
                "CANCELLED" -> { ledger(roomTypeId, date, ++version, id, "CANCEL", -1, 0); held-- }
            }
        }
        day(roomTypeId, date, total, held, confirmed, version)
    }
}
