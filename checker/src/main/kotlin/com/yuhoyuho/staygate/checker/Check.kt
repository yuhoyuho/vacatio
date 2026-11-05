package com.yuhoyuho.staygate.checker

/**
 * 불변식 하나. 앱 코드와 독립적으로 Mongo 문서를 직접 읽어 판정한다 (ADR 0005).
 * 모든 읽기는 [SnapshotContext.session]으로 해야 같은 스냅샷을 본다.
 */
interface Check {
    val name: String
    fun run(context: SnapshotContext): List<Violation>
}

/** @property key 위반 위치 (예: `roomTypeId/date`) */
data class Violation(val check: String, val key: String, val detail: String)

class CheckRunner(private val checks: List<Check>) {

    /** 검사 중 예외는 삼키지 않는다 — 판정 불가는 "위반 없음"이 아니다. */
    fun run(context: SnapshotContext): Report =
        Report(checkCount = checks.size, violations = checks.flatMap { it.run(context) })
}

data class Report(val checkCount: Int, val violations: List<Violation>) {
    /** 0: 위반 없음, 1: 위반 있음. (실행 오류는 main에서 2) */
    val exitCode: Int get() = if (violations.isEmpty()) 0 else 1

    fun summary(): String = "$checkCount checks, ${violations.size} violations"
}
