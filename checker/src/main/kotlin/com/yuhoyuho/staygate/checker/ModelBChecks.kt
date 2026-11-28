package com.yuhoyuho.staygate.checker

/**
 * 모델 B 외부 상태 일관성 (구현 명세 7절, ADR 0012). core 코드를 쓰지 않고 스키마 계약의 필드명으로 직접 읽는다 (ADR 0005).
 *
 * 외부 상태와 예약은 같은 트랜잭션에서 바뀌므로 트래픽 중 스냅샷에서도 항상 성립해야 한다:
 * - 모델 B 예약마다 (channel, externalReservationId)의 외부 상태가 있고, 그 문서가 이 예약을 가리킨다
 * - 외부 CANCELLED ⇔ 내부 CANCELLED·REJECTED (외부 취소를 받으면 내부도 끝나고, 내부는 외부 취소로만 끝난다)
 */
internal object ExternalStateCheck : Check {
    override val name = "external-state"

    private val ENDED = setOf("CANCELLED", "REJECTED")

    // 숙박이 시작된 뒤(체크인·체크아웃)의 외부 취소는 core가 바꾸지 않고 외부 상태로만 남긴다 (ADR 0013, ModelBService) → 위반이 아니다
    private val STAYED = setOf("CHECKED_IN", "CHECKED_OUT")

    override fun run(context: SnapshotContext): List<Violation> {
        val states = context.documents(Schema.EXTERNAL_STATES).associateBy { "${it.getString("channel")}:${it.getString("externalReservationId")}" }
        return context.documents(Schema.RESERVATIONS).filter { it.getString("channelModel") == "B" }.mapNotNull { r ->
            val id = r.get("_id").toString()
            val status = r.getString("status")
            val state = states["${r.getString("channel")}:${r.getString("externalReservationId")}"]
                ?: return@mapNotNull Violation(name, id, "모델 B 예약인데 외부 상태가 없습니다 status=$status")
            val external = state.getString("lastExternalStatus")
            val linked = state.getString("reservationId")
            when {
                linked != id -> Violation(name, id, "외부 상태가 다른 예약을 가리킵니다 reservationId=$linked")
                external == "CANCELLED" && status !in ENDED && status !in STAYED -> Violation(name, id, "외부 CANCELLED v${state.get("lastExternalVersion")}인데 내부 $status")
                external != "CANCELLED" && status in ENDED -> Violation(name, id, "내부 ${status}인데 외부 $external v${state.get("lastExternalVersion")}")
                else -> null
            }
        }
    }
}

/**
 * 정합성 검사 전체 (실행 순서 = 보고 순서). 검사기 CLI와 core 동시성 테스트의 마지막 판정이 같은 목록을 쓴다 (ADR 0007-6).
 * 모델 B 데이터가 없으면 Phase 3 검사는 위반을 내지 않는다 → Phase 1·2 판정과 같다.
 * Phase 5 가격 검사는 가격 스냅샷이 없는 예약 문서를 판정하지 않는다.
 */
val consistencyChecks: List<Check> = phase1Checks + ExternalStateCheck + doorlockChecks + priceChecks
