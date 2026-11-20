package com.yuhoyuho.staygate.core.inventory

import com.mongodb.client.model.IndexModel
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.yuhoyuho.staygate.core.common.mongo.CollectionSpec
import com.yuhoyuho.staygate.core.outbox.OutboxWriter
import io.micrometer.core.instrument.MeterRegistry
import org.bson.Document
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.mongodb.core.FindAndModifyOptions
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.BasicQuery
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.LocalDate

@Configuration(proxyBeanMethods = false)
class InventorySchema {

    @Bean
    fun inventoryDaysSpec() = CollectionSpec(
        InventoryDay.COLLECTION,
        listOf(IndexModel(Indexes.ascending("roomTypeId", "date"), IndexOptions().name("room_type_date").unique(true))),
    )

    /** 같은 (roomTypeId, date)에 같은 버전이 두 번 기록되면 실패한다 → 원장 중복을 DB가 막는다. */
    @Bean
    fun inventoryLedgerSpec() = CollectionSpec(
        InventoryLedgerEntry.COLLECTION,
        listOf(IndexModel(Indexes.ascending("roomTypeId", "date", "version"), IndexOptions().name("room_type_date_version").unique(true))),
    )
}

/**
 * 날짜 하나의 재고 조건부 갱신 + 원장 기록 + INVENTORY Outbox 기록 (PLAN 5.1·5.2, 구현 명세 5.2·5.3).
 * - 모든 갱신은 MongoTemplate으로 한다. `getCollection()`으로 얻은 드라이버 컬렉션은 Spring 트랜잭션 세션에 묶이지 않는다.
 * - 트랜잭션은 호출자(TxRunner)가 연다. 이 클래스는 여러 날짜를 묶지 않는다.
 */
@Component
class InventoryOperations(
    private val mongoTemplate: MongoTemplate,
    private val meterRegistry: MeterRegistry,
    private val outbox: OutboxWriter,
) {

    /** 재고 시드(테스트·실험 준비용). 이미 있으면 바꾸지 않는다. version 0, 원장 없음. */
    fun seed(propertyId: String, roomTypeId: String, dates: List<LocalDate>, total: Int) {
        require(total >= 0) { "total은 0 이상이어야 합니다" }
        dates.forEach { date ->
            mongoTemplate.upsert(
                key(roomTypeId, date),
                Update()
                    .setOnInsert("propertyId", propertyId)
                    .setOnInsert("total", total)
                    .setOnInsert("held", 0)
                    .setOnInsert("confirmed", 0)
                    .setOnInsert("version", 0L),
                InventoryDay::class.java,
            )
        }
    }

    fun find(roomTypeId: String, date: LocalDate): InventoryDay? =
        mongoTemplate.findOne(key(roomTypeId, date), InventoryDay::class.java)

    /**
     * `held + confirmed + 1 <= total`일 때만 `held += 1`. 조건이 맞지 않거나 재고 문서가 없으면 false (= 매진).
     * 다른 트랜잭션이 같은 문서를 먼저 바꾸면 WriteConflict가 나서 TxRunner가 다시 시도한다.
     */
    fun hold(roomTypeId: String, date: LocalDate, reservationId: String, at: Instant): Boolean =
        takeIfAvailable(roomTypeId, date, reservationId, LedgerTransition.HOLD, heldDelta = 1, confirmedDelta = 0, at)

    /**
     * 모델 B 재고 확보 (ADR 0012-5): HOLD와 같은 조건(`held + confirmed + 1 <= total`)으로 `confirmed += 1`.
     * HOLD 중인 재고도 남은 재고에서 뺀다. 조건이 맞지 않거나 재고 문서가 없으면 false (= 확보 실패).
     */
    fun secure(roomTypeId: String, date: LocalDate, reservationId: String, at: Instant): Boolean =
        takeIfAvailable(roomTypeId, date, reservationId, LedgerTransition.SECURE, heldDelta = 0, confirmedDelta = 1, at)

    private fun takeIfAvailable(
        roomTypeId: String,
        date: LocalDate,
        reservationId: String,
        transition: LedgerTransition,
        heldDelta: Int,
        confirmedDelta: Int,
        at: Instant,
    ): Boolean {
        val query = BasicQuery(
            Document(
                mapOf(
                    "roomTypeId" to roomTypeId,
                    "date" to StayDates.key(date),
                    "\$expr" to Document("\$lte", listOf(Document("\$add", listOf("\$held", "\$confirmed", 1)), "\$total")),
                ),
            ),
        )
        val updated = modify(query, heldDelta, confirmedDelta) ?: return false
        record(updated, reservationId, transition, heldDelta, confirmedDelta, at)
        return true
    }

    /** held → confirmed. 예약이 HOLD → CONFIRMED로 전이된 뒤에만 부른다. held가 없으면 불변식 위반. */
    fun confirm(roomTypeId: String, date: LocalDate, reservationId: String, at: Instant) =
        guarded(roomTypeId, date, reservationId, LedgerTransition.CONFIRM, guardField = "held", heldDelta = -1, confirmedDelta = 1, at)

    /** HOLD 예약의 만료·취소. */
    fun releaseHeld(roomTypeId: String, date: LocalDate, reservationId: String, transition: LedgerTransition, at: Instant) {
        require(transition == LedgerTransition.EXPIRE || transition == LedgerTransition.CANCEL) { "held 반환은 EXPIRE·CANCEL만" }
        guarded(roomTypeId, date, reservationId, transition, guardField = "held", heldDelta = -1, confirmedDelta = 0, at)
    }

    /** CONFIRMED 예약의 취소. */
    fun releaseConfirmed(roomTypeId: String, date: LocalDate, reservationId: String, at: Instant) =
        guarded(roomTypeId, date, reservationId, LedgerTransition.CANCEL, guardField = "confirmed", heldDelta = 0, confirmedDelta = -1, at)

    private fun guarded(
        roomTypeId: String,
        date: LocalDate,
        reservationId: String,
        transition: LedgerTransition,
        guardField: String,
        heldDelta: Int,
        confirmedDelta: Int,
        at: Instant,
    ) {
        val query = key(roomTypeId, date).addCriteria(Criteria.where(guardField).gte(1))
        val updated = modify(query, heldDelta, confirmedDelta)
        if (updated == null) {
            meterRegistry.counter("staygate.invariant.violations", "check", "inventory_guard").increment()
            val message = "재고 가드 위반: $transition roomTypeId=$roomTypeId date=$date reservationId=$reservationId ($guardField < 1)"
            log.error(message)
            throw InventoryInvariantViolation(message)
        }
        record(updated, reservationId, transition, heldDelta, confirmedDelta, at)
    }

    private fun modify(query: Query, heldDelta: Int, confirmedDelta: Int): InventoryDay? =
        mongoTemplate.findAndModify(
            query,
            Update().inc("held", heldDelta).inc("confirmed", confirmedDelta).inc("version", 1),
            FindAndModifyOptions.options().returnNew(true),
            InventoryDay::class.java,
        )

    private fun record(day: InventoryDay, reservationId: String, transition: LedgerTransition, heldDelta: Int, confirmedDelta: Int, at: Instant) {
        mongoTemplate.insert(
            InventoryLedgerEntry(
                roomTypeId = day.roomTypeId,
                date = day.date,
                version = day.version,
                reservationId = reservationId,
                transition = transition,
                heldDelta = heldDelta,
                confirmedDelta = confirmedDelta,
                at = at,
            ),
        )
        // 재고 값이 바뀌면 채널 재고 전송 대상이 된다 (Phase 2 워커가 (roomTypeId, date)의 최신 version으로 보낸다)
        outbox.inventory(day.roomTypeId, day.date, day.version)
    }

    private fun key(roomTypeId: String, date: LocalDate) =
        Query(Criteria.where("roomTypeId").`is`(roomTypeId).and("date").`is`(StayDates.key(date)))

    private companion object {
        val log = LoggerFactory.getLogger(InventoryOperations::class.java)
    }
}
