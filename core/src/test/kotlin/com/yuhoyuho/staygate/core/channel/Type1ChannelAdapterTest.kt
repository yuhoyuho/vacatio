package com.yuhoyuho.staygate.core.channel

import com.yuhoyuho.staygate.contracts.channel.ApplyResult
import com.yuhoyuho.staygate.contracts.channel.InventoryCommand
import com.yuhoyuho.staygate.contracts.channel.ReservationStatusCommand
import com.yuhoyuho.staygate.core.support.DeliveryTest
import com.yuhoyuho.staygate.core.support.DeliveryTestBase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/** 유형 1 어댑터: HTTP 응답·오류를 SendResult로 바꾸는 규칙 (구현 명세 4.2 결과 분기 표). */
@DeliveryTest
class Type1ChannelAdapterTest(
    @Autowired private val port: ChannelPort,
    @Autowired private val properties: ChannelProperties,
    @Autowired private val jsonMapper: JsonMapper,
) : DeliveryTestBase() {

    private fun send(version: Long = 1, available: Int = 3) =
        port.sendInventory("naver", "rt-1", "2026-12-24", InventoryCommand("c$version", available, version))

    @Test
    fun `200 APPLIED는 반영 확인이다`() {
        assertThat(send()).isInstanceOfSatisfying(SendResult.Acknowledged::class.java) {
            assertThat(it.response.result).isEqualTo(ApplyResult.APPLIED)
            assertThat(it.response.appliedVersion).isEqualTo(1)
        }
    }

    @Test
    fun `409 STALE도 본문의 반영 버전과 함께 반영 확인으로 돌려준다`() {
        send(version = 5)

        assertThat(send(version = 3)).isInstanceOfSatisfying(SendResult.Acknowledged::class.java) {
            assertThat(it.response.result).isEqualTo(ApplyResult.STALE)
            assertThat(it.response.appliedVersion).isEqualTo(5)
        }
    }

    @Test
    fun `예약 상태 명령도 같은 규칙으로 보낸다`() {
        val result = port.sendReservation("naver", "r1", ReservationStatusCommand("a1", "naver-1", "CONFIRMED", 2))

        assertThat(result).isInstanceOf(SendResult.Acknowledged::class.java)
        assertThat(simulator.send("GET", "/channels/naver/reservations/r1").body()).contains("CONFIRMED")
    }

    @Test
    fun `5xx는 서버 오류이고 400은 계약 오류다`() {
        faults("naver", """{"failureRate":1.0}""")
        assertThat((send() as SendResult.Failed).kind).isEqualTo(FailureKind.SERVER_ERROR)

        faults("naver", """{"rejectRate":1.0}""")
        assertThat(send()).isInstanceOfSatisfying(SendResult.Failed::class.java) {
            assertThat(it.kind).isEqualTo(FailureKind.CONTRACT_ERROR)
            assertThat(it.detail).contains("400")
        }
    }

    @Test
    fun `읽기 타임아웃을 넘기면 타임아웃이다 (적용 여부는 모른다)`() {
        assertThat(properties.readTimeout).isEqualTo(Duration.ofSeconds(1))
        faults("naver", """{"timeoutRate":1.0,"timeoutDelayMs":2000}""")

        assertThat((send() as SendResult.Failed).kind).isEqualTo(FailureKind.TIMEOUT)
    }

    @Test
    fun `연결할 수 없으면 연결 실패다`() {
        val unreachable = Type1ChannelAdapter(properties.copy(baseUrl = "http://localhost:1"), jsonMapper)

        val result = unreachable.sendInventory("naver", "rt-1", "2026-12-24", InventoryCommand("c1", 3, 1))

        assertThat((result as SendResult.Failed).kind).isEqualTo(FailureKind.CONNECTION)
    }
}
