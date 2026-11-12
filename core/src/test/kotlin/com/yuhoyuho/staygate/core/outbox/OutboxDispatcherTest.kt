package com.yuhoyuho.staygate.core.outbox

import com.yuhoyuho.staygate.contracts.channel.Channels
import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.reservation.PriceSnapshot
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationSource
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import java.time.Duration
import java.time.LocalDate

/** fan-out 디스패처 (ADR 0008-1·2·3, 구현 명세 4.1). 전송은 하지 않으므로 시뮬레이터가 필요 없다. */
@IntegrationTest
class OutboxDispatcherTest(
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val outbox: OutboxWriter,
    @Autowired private val holds: HoldService,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val checkIn = LocalDate.of(2026, 12, 24)

    private fun deliveries(): List<OutboxDelivery> = mongoTemplate.findAll(OutboxDelivery::class.java)

    private fun delivery(destination: String, key: String) = deliveries().single { it.destination == destination && it.resourceKey == key }

    private fun undispatched() = mongoTemplate.count(Query(Criteria.where("dispatched").`is`(false)), OutboxEvent::class.java)

    private fun channelReservation(id: String, channel: String) = mongoTemplate.insert(
        Reservation(
            reservationId = id, source = ReservationSource.CHANNEL, channel = channel, externalReservationId = "$channel-1",
            roomTypeId = "rt-1", checkIn = "2026-12-24", checkOut = "2026-12-25", nights = listOf("2026-12-24"), quantity = 1,
            priceSnapshot = PriceSnapshot(emptyList(), 0, emptyList()), status = ReservationStatus.HOLD,
            version = 1, createdAt = clock.instant(), updatedAt = clock.instant(),
        ),
    )

    @Test
    fun `API 예약 HOLD의 재고 변경은 채널 8개 전달 작업으로 나뉘고 예약 상태는 보내지 않는다`() {
        fx.room("rt-1", checkIn, days = 2, total = 5)
        val quote = fx.quote("rt-1", checkIn, checkIn.plusDays(2))
        holds.hold(HoldCommand("c1", "k1", quote.quoteId))

        dispatcher.runOnce()

        val all = deliveries()
        assertThat(all).allSatisfy { assertThat(it.resourceType).isEqualTo(ResourceType.INVENTORY) }
        assertThat(all.map { it.destination to it.resourceKey }).containsExactlyInAnyOrderElementsOf(
            Channels.ALL.flatMap { ch -> listOf(ch to "rt-1:2026-12-24", ch to "rt-1:2026-12-25") },
        )
        assertThat(all).allSatisfy {
            assertThat(it.status).isEqualTo(DeliveryStatus.PENDING)
            assertThat(it.targetVersion).isEqualTo(1)
            assertThat(it.sentVersion).isZero()
            assertThat(it.attempts).isZero()
            assertThat(it.pendingSince).isNotNull()
        }
        assertThat(undispatched()).isZero()
    }

    @Test
    fun `같은 리소스 이벤트가 여러 건이면 작업 하나로 합쳐 목표 버전은 최대값이다`() {
        val first = clock.instant()
        listOf(3L, 1L, 10L, 7L).forEachIndexed { i, v ->
            outbox.inventory("rt-1", "2026-12-24", v, first.plus(Duration.ofSeconds(i.toLong())))
        }

        dispatcher.runOnce()

        assertThat(deliveries()).hasSize(Channels.ALL.size).allSatisfy {
            assertThat(it.targetVersion).isEqualTo(10)
            assertThat(it.pendingSince).isEqualTo(first) // 아직 반영 안 된 가장 오래된 변경 (전파 지연의 기준)
        }
    }

    @Test
    fun `같은 이벤트를 다시 처리해도 작업은 늘거나 바뀌지 않는다`() {
        outbox.inventory("rt-1", "2026-12-24", 2, clock.instant())
        dispatcher.runOnce()
        val before = deliveries().sortedBy { it.destination }

        // 처리 완료 표시 전에 죽은 경우를 흉내: 표시를 되돌리고 다시 처리
        mongoTemplate.updateMulti(Query(), Update().set("dispatched", false), OutboxEvent::class.java)
        dispatcher.runOnce()

        assertThat(deliveries().sortedBy { it.destination }).usingRecursiveComparison().ignoringFields("updatedAt").isEqualTo(before)
    }

    @Test
    fun `채널 예약의 상태 변경은 그 예약을 만든 채널에만 보낸다`() {
        channelReservation("r1", "agoda")
        outbox.reservation("r1", 1, "HOLD", clock.instant())

        dispatcher.runOnce()

        assertThat(deliveries()).singleElement().satisfies({
            assertThat(it.destination).isEqualTo("agoda")
            assertThat(it.resourceType).isEqualTo(ResourceType.RESERVATION)
            assertThat(it.resourceKey).isEqualTo("r1")
        })
    }

    @Test
    fun `예약 문서가 없는 예약 이벤트는 대상 없이 처리 완료로 표시한다`() {
        outbox.reservation("missing", 1, "HOLD", clock.instant())

        dispatcher.runOnce()

        assertThat(deliveries()).isEmpty()
        assertThat(undispatched()).isZero()
    }

    @Test
    fun `완료된 작업에 새 버전이 오면 다시 열고 시도 횟수를 초기화한다`() {
        outbox.inventory("rt-1", "2026-12-24", 1, clock.instant())
        dispatcher.runOnce()
        markAll(DeliveryStatus.DONE, sentVersion = 1, attempts = 4)

        clock.advance(Duration.ofSeconds(5))
        outbox.inventory("rt-1", "2026-12-24", 2, clock.instant())
        dispatcher.runOnce()

        assertThat(delivery("naver", "rt-1:2026-12-24")).satisfies({
            assertThat(it.status).isEqualTo(DeliveryStatus.PENDING)
            assertThat(it.targetVersion).isEqualTo(2)
            assertThat(it.attempts).isZero()
            assertThat(it.nextAttemptAt).isEqualTo(clock.instant())
            assertThat(it.pendingSince).isEqualTo(clock.instant())
        })
    }

    @Test
    fun `DLQ 작업도 새 버전이 오면 다시 연다`() {
        outbox.inventory("rt-1", "2026-12-24", 1, clock.instant())
        dispatcher.runOnce()
        markAll(DeliveryStatus.DLQ, sentVersion = 0, attempts = 10)

        outbox.inventory("rt-1", "2026-12-24", 2, clock.instant())
        dispatcher.runOnce()

        assertThat(deliveries()).allSatisfy {
            assertThat(it.status).isEqualTo(DeliveryStatus.PENDING)
            assertThat(it.attempts).isZero()
        }
    }

    @Test
    fun `이미 보낸 버전 이하의 이벤트는 완료된 작업을 다시 열지 않는다`() {
        outbox.inventory("rt-1", "2026-12-24", 3, clock.instant())
        dispatcher.runOnce()
        markAll(DeliveryStatus.DONE, sentVersion = 3, attempts = 1)

        outbox.inventory("rt-1", "2026-12-24", 2, clock.instant()) // 늦게 처리된 오래된 이벤트
        dispatcher.runOnce()

        assertThat(deliveries()).allSatisfy {
            assertThat(it.status).isEqualTo(DeliveryStatus.DONE)
            assertThat(it.targetVersion).isEqualTo(3)
            assertThat(it.pendingSince).isNull()
        }
    }

    @Test
    fun `보내는 중인 작업은 상태를 건드리지 않고 목표 버전만 올린다`() {
        outbox.inventory("rt-1", "2026-12-24", 1, clock.instant())
        dispatcher.runOnce()
        markAll(DeliveryStatus.IN_FLIGHT, sentVersion = 0, attempts = 1)

        outbox.inventory("rt-1", "2026-12-24", 2, clock.instant())
        dispatcher.runOnce()

        assertThat(deliveries()).allSatisfy {
            assertThat(it.status).isEqualTo(DeliveryStatus.IN_FLIGHT)
            assertThat(it.targetVersion).isEqualTo(2)
            assertThat(it.attempts).isEqualTo(1)
        }
    }

    private fun markAll(status: DeliveryStatus, sentVersion: Long, attempts: Int) {
        val update = Update().set("status", status).set("sentVersion", sentVersion).set("attempts", attempts)
        if (status == DeliveryStatus.DONE) update.unset("pendingSince")
        mongoTemplate.updateMulti(Query(), update, OutboxDelivery::class.java)
    }
}
