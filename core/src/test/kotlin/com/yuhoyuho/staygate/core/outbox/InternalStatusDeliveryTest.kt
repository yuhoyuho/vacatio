package com.yuhoyuho.staygate.core.outbox

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.delivery.DeliveryStateReader
import com.yuhoyuho.staygate.core.delivery.LatestState
import com.yuhoyuho.staygate.core.reservation.PriceSnapshot
import com.yuhoyuho.staygate.core.reservation.Reservation
import com.yuhoyuho.staygate.core.reservation.ReservationSource
import com.yuhoyuho.staygate.core.reservation.ReservationStatus
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update

/**
 * 객실 배정·체크인·체크아웃은 채널에 보내지 않는다 (ADR 0013-7). 채널 입장에서 이 예약은 CONFIRMED다.
 * - 디스패처: 이 상태의 이벤트만 있는 그룹은 채널 작업을 만들지 않는다
 * - 보낼 상태 읽기: 다른 변경으로 작업이 열려 있을 때 현재 상태가 ASSIGNED 등이면 CONFIRMED로 보낸다
 */
@IntegrationTest
class InternalStatusDeliveryTest(
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val outbox: OutboxWriter,
    @Autowired private val reader: DeliveryStateReader,
) : IntegrationTestBase() {

    private fun channelReservation(status: ReservationStatus, version: Long) = mongoTemplate.insert(
        Reservation(
            reservationId = "r1", source = ReservationSource.CHANNEL, channel = "agoda", externalReservationId = "agoda-1",
            roomTypeId = "rt-1", checkIn = "2026-12-24", checkOut = "2026-12-25", nights = listOf("2026-12-24"), quantity = 1,
            priceSnapshot = PriceSnapshot(emptyList(), 0, emptyList()), status = status,
            version = version, createdAt = clock.instant(), updatedAt = clock.instant(),
        ),
    )

    private fun agodaJobs() = mongoTemplate.find(Query(Criteria.where("destination").`is`("agoda")), OutboxDelivery::class.java)

    @Test
    fun `배정·체크인·체크아웃 이벤트만 있으면 채널 작업을 만들지 않는다`() {
        channelReservation(ReservationStatus.CHECKED_OUT, version = 5)
        outbox.reservation("r1", 3, "ASSIGNED")
        outbox.reservation("r1", 4, "CHECKED_IN")
        outbox.reservation("r1", 5, "CHECKED_OUT")

        dispatcher.runOnce()

        assertThat(agodaJobs()).isEmpty()
    }

    @Test
    fun `같은 배치에 채널에 보낼 상태가 섞이면 최대 버전으로 작업을 만든다`() {
        channelReservation(ReservationStatus.ASSIGNED, version = 3)
        outbox.reservation("r1", 2, "CONFIRMED")
        outbox.reservation("r1", 3, "ASSIGNED")

        dispatcher.runOnce()

        assertThat(agodaJobs()).singleElement().satisfies({ assertThat(it.targetVersion).isEqualTo(3) })
    }

    @Test
    fun `보낼 상태를 읽을 때 배정·체크인·체크아웃은 CONFIRMED로 바꾸고 취소는 그대로 둔다`() {
        channelReservation(ReservationStatus.CHECKED_IN, version = 4)
        outbox.reservation("r1", 2, "CONFIRMED")
        dispatcher.runOnce()
        val job = agodaJobs().single()

        fun statusNow() = (reader.latestAll(listOf(job))[job.deliveryJobId] as LatestState.Reservation)

        assertThat(statusNow().status).isEqualTo("CONFIRMED")
        assertThat(statusNow().version).isEqualTo(4)

        mongoTemplate.updateFirst(Query(Criteria.where("_id").`is`("r1")), Update().set("status", ReservationStatus.CANCELLED).set("version", 5), Reservation::class.java)
        assertThat(statusNow().status).isEqualTo("CANCELLED")
        assertThat(job.resourceType).isEqualTo(ResourceType.RESERVATION)
    }
}
