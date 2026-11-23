package com.yuhoyuho.staygate.checker

/**
 * 불변식 하나. 앱 코드와 독립적으로 Mongo 문서를 직접 읽어 판정한다 (ADR 0005).
 * 모든 읽기는 [SnapshotContext.session]으로 해야 같은 스냅샷을 본다.
 */
interface Check {
    val name: String
    fun run(context: SnapshotContext): List<Violation>

    /**
     * 스냅샷을 열기 **전에** 한 번 불린다. Mongo 밖의 상태(시뮬레이터)를 스냅샷보다 먼저 읽어야 판정이 맞는 검사가 쓴다
     * (도어락 안전성: 도어락에 있는 권한은 그보다 먼저 커밋됐으므로 뒤에 연 스냅샷에 반드시 있다).
     */
    fun prepare() {}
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
