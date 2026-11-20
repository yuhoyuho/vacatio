package com.yuhoyuho.staygate.checker

import org.bson.Document

/**
 * core가 남기는 문서의 필드명 (구현 명세 3절 스키마 계약). core 코드를 쓰지 않고 이 이름으로 직접 읽는다 (ADR 0005).
 * core 스키마를 바꾸면 같은 커밋에서 여기도 고친다.
 */
internal object Schema {
    const val INVENTORY_DAYS = "inventory_days"
    const val INVENTORY_LEDGER = "inventory_ledger"
    const val RESERVATIONS = "reservations"
    const val EXTERNAL_STATES = "external_reservation_states"

    /**
     * 재고를 확정 수량으로 잡고 있는 상태 (PLAN 7절 초과 확정 정의 + CHECKED_OUT).
     * 체크아웃은 재고를 돌려주지 않는다 — 지난 숙박일도 판매된 날이다 (ADR 0007-9, 코드 리뷰 #6).
     */
    val CONFIRMED_LIKE = setOf("CONFIRMED", "ASSIGNED", "CHECKED_IN", "CHECKED_OUT")
}

private data class Day(val roomTypeId: String, val date: String, val total: Long, val held: Long, val confirmed: Long, val version: Long) {
    val key get() = "$roomTypeId:$date"
}

private data class Entry(val roomTypeId: String, val date: String, val version: Long, val reservationId: String, val transition: String, val heldDelta: Long, val confirmedDelta: Long) {
    val dayKey get() = "$roomTypeId:$date"
}

/** [channelModel]: 모델 B 예약이면 "B", 그 밖(모델 A 채널·API 예약, Phase 3 이전 문서)은 null. */
private data class Booking(val id: String, val roomTypeId: String, val nights: List<String>, val status: String, val quantity: Long, val channelModel: String?)

private fun Document.long(field: String): Long = (get(field) as? Number)?.toLong() ?: error("$field 필드가 숫자가 아닙니다: ${get(field)}")

private fun SnapshotContext.days() = documents(Schema.INVENTORY_DAYS).map {
    Day(it.getString("roomTypeId"), it.getString("date"), it.long("total"), it.long("held"), it.long("confirmed"), it.long("version"))
}

private fun SnapshotContext.entries() = documents(Schema.INVENTORY_LEDGER).map {
    Entry(it.getString("roomTypeId"), it.getString("date"), it.long("version"), it.getString("reservationId"), it.getString("transition"), it.long("heldDelta"), it.long("confirmedDelta"))
}

private fun SnapshotContext.bookings() = documents(Schema.RESERVATIONS).map {
    Booking(it.get("_id").toString(), it.getString("roomTypeId"), it.getList("nights", String::class.java), it.getString("status"), it.long("quantity"), it.getString("channelModel"))
}

/** 예약을 숙박일별 (roomTypeId:date → 수량) 합계로 편다. */
private fun List<Booking>.sumByNight(statuses: Set<String>): Map<String, Long> =
    filter { it.status in statuses }
        .flatMap { b -> b.nights.map { "${b.roomTypeId}:$it" to b.quantity } }
        .groupingBy { it.first }.fold(0L) { acc, (_, qty) -> acc + qty }

/** PLAN 7절 초과 확정: 날짜·객실 타입별 Σ(CONFIRMED·ASSIGNED·CHECKED_IN 수량) > total. 예약 컬렉션 집계로 판정한다. */
internal object OverConfirmCheck : Check {
    override val name = "over-confirm"

    override fun run(context: SnapshotContext): List<Violation> {
        val totals = context.days().associate { it.key to it.total }
        return context.bookings().sumByNight(Schema.CONFIRMED_LIKE).mapNotNull { (key, sold) ->
            val total = totals[key]
            when {
                total == null -> Violation(name, key, "확정 예약 $sold 건이 있는데 재고 문서가 없습니다")
                sold > total -> Violation(name, key, "확정 수량 $sold > 총재고 $total")
                else -> null
            }
        }
    }
}

/** 재고 카운터 범위: 0 <= held, 0 <= confirmed, held + confirmed <= total. */
internal object CounterRangeCheck : Check {
    override val name = "counter-range"

    override fun run(context: SnapshotContext): List<Violation> = context.days().mapNotNull { d ->
        when {
            d.held < 0 || d.confirmed < 0 -> Violation(name, d.key, "음수 카운터 held=${d.held} confirmed=${d.confirmed}")
            d.held + d.confirmed > d.total -> Violation(name, d.key, "held=${d.held} + confirmed=${d.confirmed} > total=${d.total}")
            else -> null
        }
    }
}

/** PLAN 7절 재고 카운터 일치: InventoryDay.held/confirmed = 예약 컬렉션 집계 (같은 스냅샷). */
internal object CounterMatchCheck : Check {
    override val name = "counter-match"

    override fun run(context: SnapshotContext): List<Violation> {
        val bookings = context.bookings()
        val held = bookings.sumByNight(setOf("HOLD"))
        val confirmed = bookings.sumByNight(Schema.CONFIRMED_LIKE)
        return context.days().mapNotNull { d ->
            val expectedHeld = held[d.key] ?: 0
            val expectedConfirmed = confirmed[d.key] ?: 0
            if (d.held == expectedHeld && d.confirmed == expectedConfirmed) {
                null
            } else {
                Violation(name, d.key, "held=${d.held} (HOLD 예약=$expectedHeld), confirmed=${d.confirmed} (확정 예약=$expectedConfirmed)")
            }
        }
    }
}

/**
 * PLAN 7절 이력 재생: (roomTypeId, date)마다 원장을 version 순으로 재생해 **모든 버전 시점에** 0 <= held, 0 <= confirmed,
 * held + confirmed <= total인지 본다. 최종 상태만 보면 "한때 초과됐다가 취소된" 문제를 놓친다.
 * 원장 자체의 누락·중복도 본다: 버전은 1..InventoryDay.version으로 빈틈·중복 없이 이어져야 하고, 누적값 = 카운터.
 */
internal object LedgerReplayCheck : Check {
    override val name = "ledger-replay"

    override fun run(context: SnapshotContext): List<Violation> {
        val byDay = context.entries().groupBy { it.dayKey }
        val days = context.days().associateBy { it.key }
        val violations = mutableListOf<Violation>()

        (byDay.keys - days.keys).forEach { violations += Violation(name, it, "재고 문서가 없는 날짜의 원장 ${byDay.getValue(it).size}건") }

        days.values.forEach { day ->
            val entries = byDay[day.key].orEmpty().sortedBy { it.version }
            val versions = entries.map { it.version }
            if (versions != (1..day.version).toList()) {
                violations += Violation(name, day.key, "원장 버전이 1..${day.version}과 다릅니다 (빈틈·중복): ${versions.take(20)}")
            }
            var held = 0L
            var confirmed = 0L
            var breachReported = false
            for (e in entries) {
                held += e.heldDelta
                confirmed += e.confirmedDelta
                // 첫 위반 시점만 보고하고 재생은 끝까지 한다 (중간에 멈추면 최종 누적 비교가 거짓으로 어긋난다)
                if (!breachReported && (held < 0 || confirmed < 0 || held + confirmed > day.total)) {
                    violations += Violation(name, day.key, "version=${e.version} 시점 held=$held confirmed=$confirmed total=${day.total} (reservationId=${e.reservationId})")
                    breachReported = true
                }
            }
            if (held != day.held || confirmed != day.confirmed) {
                violations += Violation(name, day.key, "원장 누적 held=$held confirmed=$confirmed ≠ 카운터 held=${day.held} confirmed=${day.confirmed}")
            }
        }
        return violations
    }
}

/**
 * PLAN 7절 원장 대응: 재고가 바뀌는 전이마다 숙박일 수만큼의 원장 항목이 있어야 한다 (3박이면 3건).
 * 예약 상태별 기대 전이 × 숙박일 수와 실제 원장을 맞춰 보고, 예약이 없는 원장 항목도 잡는다.
 */
internal object LedgerReservationCheck : Check {
    override val name = "ledger-reservation"

    override fun run(context: SnapshotContext): List<Violation> {
        val byReservation = context.entries().groupBy { it.reservationId }
        val bookings = context.bookings().associateBy { it.id }
        val violations = mutableListOf<Violation>()

        (byReservation.keys - bookings.keys).forEach {
            violations += Violation(name, it, "예약이 없는 원장 ${byReservation.getValue(it).size}건")
        }

        bookings.values.forEach { b ->
            val entries = byReservation[b.id].orEmpty()
            val n = b.nights.size
            val count = entries.groupingBy { it.transition }.eachCount()
            fun c(t: String) = count[t] ?: 0
            val ok = if (b.channelModel == "B") {
                // 모델 B (ADR 0012-5): 확보는 SECURE로 confirmed를 바로 올린다. HOLD·CONFIRM·EXPIRE는 없다
                val noModelA = c("HOLD") == 0 && c("CONFIRM") == 0 && c("EXPIRE") == 0
                when (b.status) {
                    in Schema.CONFIRMED_LIKE -> noModelA && c("SECURE") == n && c("CANCEL") == 0
                    // 확보 뒤 외부 취소 = SECURE n + CANCEL n, 확보 전(PENDING_REVIEW) 외부 취소 = 원장 없음
                    "CANCELLED" -> noModelA && c("SECURE") == c("CANCEL") && c("SECURE") in setOf(0, n)
                    else -> entries.isEmpty() // PENDING_REVIEW·REJECTING·REJECTED: 재고를 잡은 적이 없다
                }
            } else {
                c("SECURE") == 0 && when (b.status) {
                    "HOLD" -> c("HOLD") == n && c("CONFIRM") == 0 && c("EXPIRE") == 0 && c("CANCEL") == 0
                    in Schema.CONFIRMED_LIKE -> c("HOLD") == n && c("CONFIRM") == n && c("EXPIRE") == 0 && c("CANCEL") == 0
                    "EXPIRED" -> c("HOLD") == n && c("EXPIRE") == n && c("CONFIRM") == 0 && c("CANCEL") == 0
                    "CANCELLED" -> c("HOLD") == n && c("CANCEL") == n && c("EXPIRE") == 0 && c("CONFIRM") in setOf(0, n)
                    else -> entries.isEmpty()
                }
            }
            val outsideNights = entries.filter { it.date !in b.nights || it.roomTypeId != b.roomTypeId }
            if (!ok || outsideNights.isNotEmpty()) {
                violations += Violation(name, b.id, "status=${b.status} 숙박일 ${n}일인데 원장 $count${if (outsideNights.isEmpty()) "" else ", 숙박일 밖 ${outsideNights.size}건"}")
            }
        }
        return violations
    }
}

/** Phase 1 검사 목록 (실행 순서 = 보고 순서). core 동시성 테스트도 마지막 판정에 쓴다 (ADR 0007-6) → public. */
val phase1Checks: List<Check> = listOf(OverConfirmCheck, CounterRangeCheck, CounterMatchCheck, LedgerReplayCheck, LedgerReservationCheck)
