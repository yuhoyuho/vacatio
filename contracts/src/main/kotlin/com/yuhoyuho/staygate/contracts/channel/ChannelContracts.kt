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

/** 전송 대상 리소스. 버전은 리소스 단위로 비교한다 (PLAN 5.4 표). CREDENTIAL은 도어락 대상이다 (ADR 0013-8). */
enum class ResourceType { INVENTORY, RESERVATION, CREDENTIAL }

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

/** 채널 확정 모델 (ADR 0002). A = 중앙 승인(HOLD → confirm), B = 채널 선확정(예약 이벤트 웹훅). 채널마다 정한다 (ADR 0012-1). */
enum class ChannelModel { A, B }

/** 채널 API 경로. core 컨트롤러와 시뮬레이터 클라이언트가 같은 경로로 서명한다. */
object ChannelApiPaths {
    fun holds(channel: String): String = "/channel-api/$channel/holds"

    fun reservationEvents(channel: String): String = "/channel-api/$channel/reservation-events"
}

/** 채널이 외부에서 정한 예약 상태 (모델 B). StayGate의 수용 상태와 따로 둔다 (ADR 0002). */
enum class ExternalStatus { CONFIRMED, CANCELLED }

/**
 * 채널 → core (모델 B): 예약 이벤트 웹훅. `POST /channel-api/{ch}/reservation-events` (ADR 0012-2)
 * - [eventId]: 같은 이벤트의 재전송을 가린다 (`inbound_events`의 (channel, eventId))
 * - [externalVersion]: 예약마다 단조 증가. 저장된 버전 이하이면 STALE (순서 역전 방지, PLAN 5.3)
 * - [reportedTotal]: 채널이 받은 금액. 중앙 가격과 다르면 가격 불일치로 검토한다 (PLAN 5.6)
 * - 날짜는 ISO-8601 문자열 (checkIn·checkOut은 `yyyy-MM-dd`, [occurredAt]은 UTC Instant)
 */
data class ChannelReservationEvent(
    val eventId: String,
    val externalReservationId: String,
    val externalVersion: Long,
    val externalStatus: ExternalStatus,
    val roomTypeId: String,
    val checkIn: String,
    val checkOut: String,
    val quantity: Int,
    val reportedTotal: Long,
    val occurredAt: String,
)

/** 예약 이벤트 처리 결과. 재고 부족(PENDING_REVIEW)도 APPLIED다 (ADR 0012-8). */
enum class InboundResult { APPLIED, STALE, DUPLICATE }

/** 예약 이벤트 응답 (항상 200). 외부 상태만 기록하고 예약이 없으면 [reservationId]가 없다. */
data class InboundEventResponse(
    val result: InboundResult,
    val reservationId: String? = null,
    val status: String? = null,
)
