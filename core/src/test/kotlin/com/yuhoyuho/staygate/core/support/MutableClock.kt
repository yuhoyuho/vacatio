package com.yuhoyuho.staygate.core.support

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** 테스트용 시계. 여러 스레드가 동시에 읽으므로 현재 시각은 volatile로 둔다. */
class MutableClock(@Volatile private var now: Instant, private val zone: ZoneId = ZoneOffset.UTC) : Clock() {

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = zone

    override fun withZone(zone: ZoneId): Clock = MutableClock(now, zone)

    fun setTo(instant: Instant) {
        now = instant
    }

    fun advance(duration: Duration) {
        now = now.plus(duration)
    }
}
