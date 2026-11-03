package com.yuhoyuho.staygate.checker

/**
 * 독립 정합성 검사기 진입점. Phase 0에서는 실행 경로만 만든다.
 * Mongo 연결과 검사 항목(스냅샷 검사·이력 재생 검사)은 Phase 0 B4와 Phase 1에서 추가한다.
 */
fun main() {
    println("StayGate consistency checker: 0 checks, 0 violations")
}
