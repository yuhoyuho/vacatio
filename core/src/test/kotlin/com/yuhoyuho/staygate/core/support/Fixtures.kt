package com.yuhoyuho.staygate.core.support

import com.yuhoyuho.staygate.core.inventory.InventoryDay
import com.yuhoyuho.staygate.core.inventory.InventoryLedgerEntry
import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.inventory.StayDates
import com.yuhoyuho.staygate.core.outbox.OutboxEvent
import com.yuhoyuho.staygate.core.quote.Quote
import com.yuhoyuho.staygate.core.quote.QuoteRequest
import com.yuhoyuho.staygate.core.quote.QuoteService
import com.yuhoyuho.staygate.core.quote.RateOperations
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.room.Room
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import java.time.LocalDate

/**
 * 테스트 데이터 준비와 DB 직접 조회. 판정은 앱 서비스가 아니라 DB를 직접 읽어서 한다 (구현 명세 7.5).
 * @IntegrationTest가 @Import로 등록한다 (컴포넌트 스캔에 기대지 않음).
 */
class Fixtures(
    private val mongoTemplate: MongoTemplate,
    private val inventory: InventoryOperations,
    private val rates: RateOperations,
    private val quotes: QuoteService,
) {
    /** checkIn부터 days일 동안 재고 total, 1박 요금 price를 만든다. */
    fun room(roomTypeId: String, checkIn: LocalDate, days: Int, total: Int, price: Long = 100_000, propertyId: String = "p1") {
        val dates = (0 until days).map { checkIn.plusDays(it.toLong()) }
        inventory.seed(propertyId, roomTypeId, dates, total)
        dates.forEach { rates.seed(roomTypeId, it, price) }
    }

    /** 객실 [count]개: `{roomTypeId}-{번호 두 자리}`, 도어락 `dl-{roomId}` (번호는 [startAt]부터). */
    fun rooms(roomTypeId: String, count: Int, startAt: Int = 1, propertyId: String = "p1"): List<Room> =
        (startAt until startAt + count).map { n ->
            val roomId = "$roomTypeId-%02d".format(n)
            mongoTemplate.insert(Room(roomId, propertyId, roomTypeId, "dl-$roomId"))
        }

    fun quote(roomTypeId: String, checkIn: LocalDate, checkOut: LocalDate): Quote =
        quotes.issue(QuoteRequest(roomTypeId, checkIn, checkOut, quantity = 1))

    fun day(roomTypeId: String, date: LocalDate): InventoryDay = inventory.find(roomTypeId, date)!!

    fun ledger(roomTypeId: String): List<InventoryLedgerEntry> = mongoTemplate.find(
        Query(Criteria.where("roomTypeId").`is`(roomTypeId)).with(Sort.by("date", "version")),
        InventoryLedgerEntry::class.java,
    )

    fun reservations(): List<Reservation> = mongoTemplate.findAll(Reservation::class.java)

    fun outbox(): List<OutboxEvent> = mongoTemplate.find(Query().with(Sort.by("occurredAt")), OutboxEvent::class.java)

    fun dates(checkIn: LocalDate, checkOut: LocalDate): List<String> = StayDates.nights(checkIn, checkOut).map(StayDates::key)
}
