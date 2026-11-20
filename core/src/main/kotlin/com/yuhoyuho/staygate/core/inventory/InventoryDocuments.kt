package com.yuhoyuho.staygate.core.inventory

import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.mapping.Document
import java.time.Instant

/**
 * 날짜·객실 타입별 재고 (PLAN 5.1). 필드명은 독립 검사기와의 스키마 계약이다 (구현 명세 3절, ADR 0005).
 * 불변식: `0 <= held`, `0 <= confirmed`, `held + confirmed <= total`.
 * 시드할 때 version = 0, 이후 값이 바뀔 때마다 +1 → 원장 건수 = version.
 */
@Document(InventoryDay.COLLECTION)
data class InventoryDay(
    @Id val id: String? = null,
    val propertyId: String,
    val roomTypeId: String,
    val date: String,
    val total: Int,
    val held: Int,
    val confirmed: Int,
    val version: Long,
) {
    /** 채널에 노출하는 재고. 모델 A에서는 모든 채널이 같은 값이다 (ADR 0008-8). 전달 워커와 대사가 이 정의 하나를 쓴다. */
    fun exposedAvailable(): Int = (total - held - confirmed).coerceAtLeast(0)

    companion object {
        const val COLLECTION = "inventory_days"
    }
}

/**
 * 재고가 바뀌는 전이. 객실 배정·체크인처럼 수량이 바뀌지 않는 전이는 원장을 남기지 않는다 (PLAN 7절).
 * SECURE: 모델 B 외부 확정 예약의 재고 확보 (held 0, confirmed +1, ADR 0012-5).
 */
enum class LedgerTransition { HOLD, CONFIRM, EXPIRE, CANCEL, SECURE }

/** 재고 변경 이력. 재고 변경과 같은 트랜잭션에서 기록한다 (이력 재생 검사용, PLAN 7절). */
@Document(InventoryLedgerEntry.COLLECTION)
data class InventoryLedgerEntry(
    @Id val id: String? = null,
    val roomTypeId: String,
    val date: String,
    val version: Long,
    val reservationId: String,
    val transition: LedgerTransition,
    val heldDelta: Int,
    val confirmedDelta: Int,
    val at: Instant,
) {
    companion object {
        const val COLLECTION = "inventory_ledger"
    }
}

/** 반환·확정 가드에 걸림 = 앱 버그. 트랜잭션을 abort시키고 지표로 남긴다. */
class InventoryInvariantViolation(message: String) : IllegalStateException(message)
