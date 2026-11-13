package com.yuhoyuho.staygate.contracts.channel

/*
 * 채널 연동 가상 계약, 유형 1: JSON REST + HMAC 서명 (PLAN 5.7).
 * 실제 업체 API를 재현한 것이 아니다. core와 channel-simulator가 이 DTO를 함께 쓴다.
 * Spring·Jackson 애너테이션 없이 순수 data class만 둔다. 직렬화는 양쪽 앱의 Jackson + Kotlin 모듈이 맡는다.
 */

/** 가짜 OTA 8개. MVP는 모두 유형 1이다. */
object Channels {
    val ALL: List<String> = listOf("naver", "yanolja", "yeogi", "airbnb", "booking", "agoda", "expedia", "trip")

    fun isKnown(channel: String): Boolean = channel in ALL
}

/** 전송 대상 리소스. 버전은 리소스 단위로 비교한다 (PLAN 5.4 표). */
enum class ResourceType { INVENTORY, RESERVATION }

/**
 * core → 채널: 재고 노출값. `PUT /channels/{ch}/inventory/{roomTypeId}/{date}`
 * [version]은 InventoryDay.version이다. 수신 측은 (채널 × roomTypeId × date)마다 lastAppliedVersion을 둔다.
 */
data class InventoryCommand(val commandId: String, val available: Int, val version: Long)

/**
 * core → 채널: 예약 상태. `PUT /channels/{ch}/reservations/{reservationId}`
 * [version]은 Reservation.version이다. 수신 측은 (채널 × reservationId)마다 lastAppliedVersion을 둔다.
 */
data class ReservationStatusCommand(
    val commandId: String,
    val externalReservationId: String,
    val status: String,
    val version: Long,
)

/** 수신 결과. STALE은 409로 나가고, core는 이를 정상 종결로 처리한다. */
enum class ApplyResult { APPLIED, STALE }

/**
 * 수신 응답. [appliedVersion]은 응답 시점에 수신 측이 반영한 그 리소스의 버전이다.
 * [replayed]는 같은 commandId가 다시 와서 저장된 결과를 돌려줬다는 뜻이다 (상태 변화 없음).
 */
data class ApplyResponse(val result: ApplyResult, val appliedVersion: Long, val replayed: Boolean = false)

/** 채널이 노출 중인 재고 한 칸. 대사와 독립 검사기가 `GET /channels/{ch}/inventory`로 읽는다. */
data class InventoryEntry(val roomTypeId: String, val date: String, val available: Int, val appliedVersion: Long)

/** 채널이 알고 있는 예약 상태. */
data class ReservationEntry(
    val reservationId: String,
    val externalReservationId: String,
    val status: String,
    val appliedVersion: Long,
)

/**
 * 채널 → core (모델 A): HOLD 요청. `POST /channel-api/{ch}/holds`
 * 생성 키는 (channel, externalReservationId)이고, 객실 타입·숙박일·수량은 Quote에서만 가져온다 (PLAN 5.6).
 * 선택 필드가 오면 Quote와 같아야 한다.
 */
data class ChannelHoldRequest(
    val externalReservationId: String,
    val quoteId: String,
    val roomTypeId: String? = null,
    val checkIn: String? = null,
    val checkOut: String? = null,
    val quantity: Int? = null,
)
