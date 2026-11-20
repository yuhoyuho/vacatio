package com.yuhoyuho.staygate.core.admin

import com.yuhoyuho.staygate.contracts.channel.ResourceType
import com.yuhoyuho.staygate.core.delivery.DeliveryWorker
import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
import com.yuhoyuho.staygate.core.outbox.DeliveryStore
import com.yuhoyuho.staygate.core.outbox.OutboxDelivery
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.support.AdminApi
import com.yuhoyuho.staygate.core.support.DeliveryTest
import com.yuhoyuho.staygate.core.support.DeliveryTestBase
import com.yuhoyuho.staygate.core.support.Fixtures
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import java.time.Duration
import java.time.LocalDate

/**
 * 실패·DLQ 전달 조회와 수동 재처리 (PLAN 5.8, ADR 0012-11): 재처리는 작업을 다시 열기만 하고 보내는 일은 워커가 최신 상태로 한다.
 */
@DeliveryTest
@AutoConfigureMockMvc
class DeliveryAdminTest(
    @Autowired mockMvc: MockMvc,
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val holds: HoldService,
    @Autowired private val store: DeliveryStore,
    @Autowired private val fx: Fixtures,
) : DeliveryTestBase() {

    private val admin by lazy { AdminApi(mockMvc) }
    private val checkIn = LocalDate.of(2026, 12, 24)
    private val key = "rt-1:2026-12-24"
    private var seq = 0

    @BeforeEach
    fun 재고() = fx.room("rt-1", checkIn, days = 1, total = 5)

    private fun hold() {
        holds.hold(HoldCommand("c1", "k-${seq++}", fx.quote("rt-1", checkIn, checkIn.plusDays(1)).quoteId))
    }

    private fun deliver(channel: String = "naver") {
        dispatcher.runOnce()
        worker.runOnce(channel)
    }

    private fun naverJob(): OutboxDelivery = job("naver", ResourceType.INVENTORY, key)

    @Test
    fun `DLQ 작업을 조회하고 재처리하면 워커가 그사이 바뀐 최신 버전을 보낸다`() {
        hold()
        faults("naver", """{"rejectRate":1.0}""")
        deliver()
        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DLQ)

        admin.get("/admin/deliveries?status=DLQ&destination=naver").andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].deliveryJobId") { value(naverJob().deliveryJobId) }
            jsonPath("$.items[0].resourceKey") { value(key) }
            jsonPath("$.items[0].status") { value("DLQ") }
            jsonPath("$.items[0].lastError") { exists() }
        }

        clearFaults()
        hold() // DLQ 동안 재고 버전 2. 디스패처를 돌리지 않으면 작업은 DLQ 그대로다
        admin.post("/admin/deliveries/${naverJob().deliveryJobId}/retry").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("PENDING") }
            jsonPath("$.attempts") { value(0) }
        }
        assertThat(naverJob().status).isEqualTo(DeliveryStatus.PENDING)

        worker.runOnce("naver")

        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DONE)
        assertThat(exposed("naver", "rt-1", "2026-12-24")!!.get("available").asInt()).isEqualTo(3) // 재고 5 − HOLD 2 = 최신 상태
    }

    @Test
    fun `재시도 대기 중인 작업은 FAILED로 조회하고 재처리하면 기다리지 않고 바로 보낸다`() {
        hold()
        faults("naver", """{"failureRate":1.0}""")
        deliver()
        assertThat(naverJob().status).isEqualTo(DeliveryStatus.PENDING)
        assertThat(naverJob().attempts).isEqualTo(1)

        admin.get("/admin/deliveries?status=FAILED").andExpect {
            jsonPath("$.items[?(@.destination == 'naver')].resourceKey") { value(key) }
        }
        clearFaults()
        admin.post("/admin/deliveries/${naverJob().deliveryJobId}/retry").andExpect { status { isOk() } }
        worker.runOnce("naver") // 시계를 넘기지 않아도 nextAttemptAt이 지금이다

        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DONE)
    }

    @Test
    fun `보내는 중인 작업은 409 DELIVERY_IN_FLIGHT, 끝난 작업은 409 NOTHING_TO_RETRY, 없는 작업은 404다`() {
        hold()
        dispatcher.runOnce()
        store.claim("naver", clock.instant(), Duration.ofSeconds(30), 10)
        assertThat(naverJob().status).isEqualTo(DeliveryStatus.IN_FLIGHT)

        admin.post("/admin/deliveries/${naverJob().deliveryJobId}/retry").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DELIVERY_IN_FLIGHT") }
        }

        clock.advance(Duration.ofSeconds(31)) // lease 만료 → 워커가 다시 가져가 끝낸다
        worker.runOnce("naver")
        assertThat(naverJob().status).isEqualTo(DeliveryStatus.DONE)
        admin.post("/admin/deliveries/${naverJob().deliveryJobId}/retry").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("NOTHING_TO_RETRY") }
        }
        admin.post("/admin/deliveries/0123456789abcdef01234567/retry").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("DELIVERY_NOT_FOUND") }
        }
    }
}
