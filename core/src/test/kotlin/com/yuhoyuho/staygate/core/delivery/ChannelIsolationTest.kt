package com.yuhoyuho.staygate.core.delivery

import com.yuhoyuho.staygate.contracts.channel.Channels
import com.yuhoyuho.staygate.core.outbox.DeliveryStatus
import com.yuhoyuho.staygate.core.outbox.OutboxDispatcher
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.support.DeliveryTest
import com.yuhoyuho.staygate.core.support.DeliveryTestBase
import com.yuhoyuho.staygate.core.support.Fixtures
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration
import java.time.LocalDate

/**
 * 한 채널 100% 장애가 다른 채널 전파를 막지 않는다 (PLAN 6절, 구현 명세 4.2 채널 격리).
 * 수치(p95) 판정은 U9 실험이 하고, 여기서는 "naver가 타임아웃으로 막혀 있는 동안 나머지 7채널이 다 끝난다"만 본다.
 * CI 2코어에서도 흔들리지 않도록 상한은 넉넉히(15초) 둔다 (TS-9 교훈).
 */
@DeliveryTest
class ChannelIsolationTest(
    @Autowired private val worker: DeliveryWorker,
    @Autowired private val dispatcher: OutboxDispatcher,
    @Autowired private val holds: HoldService,
    @Autowired private val fx: Fixtures,
) : DeliveryTestBase() {

    @Test
    fun `한 채널이 전부 타임아웃이어도 나머지 채널 전달은 끝까지 진행된다`() {
        val checkIn = LocalDate.of(2026, 12, 1)
        fx.room("rt-1", checkIn, days = 20, total = 5)
        holds.hold(HoldCommand("c1", "k1", fx.quote("rt-1", checkIn, checkIn.plusDays(20)).quoteId)) // 날짜 20개 × 채널 8개
        dispatcher.runOnce()
        faults("naver", """{"timeoutRate":1.0,"timeoutDelayMs":1000}""") // 작업마다 core 읽기 타임아웃(300ms)까지 묶인다

        val others = Channels.ALL - "naver"
        val deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos()
        while (others.any { ch -> jobs(ch).any { it.status != DeliveryStatus.DONE } }) {
            check(System.nanoTime() < deadline) { "15초 안에 다른 채널 전달이 끝나지 않았습니다: " + others.associateWith { ch -> jobs(ch).count { it.status != DeliveryStatus.DONE } } }
            worker.dispatchAll() // 스케줄러가 하는 일: 채널마다 자기 실행기에 runOnce를 넘긴다 (이미 돌고 있으면 건너뜀)
            Thread.sleep(50)
        }

        others.forEach { assertThat(jobs(it)).`as`(it).hasSize(20).allSatisfy { j -> assertThat(j.status).isEqualTo(DeliveryStatus.DONE) } }
        assertThat(jobs("naver")).noneSatisfy { assertThat(it.status).isEqualTo(DeliveryStatus.DONE) }
        worker.awaitIdle(Duration.ofSeconds(10)) // naver 실행기가 남은 타임아웃을 끝내기를 기다려 다음 테스트에 섞이지 않게 한다
    }
}
