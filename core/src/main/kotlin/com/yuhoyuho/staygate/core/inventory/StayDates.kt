package com.yuhoyuho.staygate.core.inventory

import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * 숙박일 규칙 (PLAN 5.1, ADR 0007-1).
 * - 숙박일은 숙소 현지 날짜(Asia/Seoul)의 반개구간 `[checkIn, checkOut)`.
 * - Mongo에는 `"yyyy-MM-dd"` 문자열로 저장한다. Date 타입은 UTC 변환으로 하루가 밀릴 수 있다.
 */
object StayDates {
    private val FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    fun nights(checkIn: LocalDate, checkOut: LocalDate): List<LocalDate> {
        require(checkOut.isAfter(checkIn)) { "체크아웃($checkOut)은 체크인($checkIn)보다 늦어야 합니다" }
        return generateSequence(checkIn) { it.plusDays(1) }.takeWhile { it.isBefore(checkOut) }.toList()
    }

    fun key(date: LocalDate): String = date.format(FORMAT)

    fun parse(key: String): LocalDate = LocalDate.parse(key, FORMAT)
}
