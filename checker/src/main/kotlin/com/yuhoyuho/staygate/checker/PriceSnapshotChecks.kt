package com.yuhoyuho.staygate.checker

import org.bson.Document

/** Phase 5 스키마 계약 (ADR 0014). core 스키마를 바꾸면 같은 커밋에서 여기도 고친다. */
internal object PriceSchema {
    const val QUOTES = "quotes"
    const val RATE_VERSIONS = "rate_versions"
}

/** 날짜 하나의 가격과 그 가격을 낸 요금 버전 id. */
private data class Night(val date: String, val price: Long, val rateVersionId: String)

private fun Document.nights(field: String): List<Night> =
    (get(field) as? List<*>).orEmpty().map { raw ->
        val n = raw as Document
        Night(n.getString("date"), (n.get("price") as Number).toLong(), n.getString("rateVersionId"))
    }

private fun Document.snapshot(): Document? = get("priceSnapshot") as? Document

/**
 * 견적이 있는 예약의 스냅샷 = 견적 (PLAN 6절 Phase 5). 현재 DB 가격이 아니라 **예약이 사용한 견적**과 비교한다.
 * 날짜별 (날짜, 가격, 요금 버전), 합계, 요금 버전 목록, 객실 타입이 모두 같아야 한다.
 * 스냅샷이 없는 문서(가격 이전 검사기 시드)는 판정하지 않지만, quoteId가 있는데 스냅샷이 없으면 위반이다.
 */
internal object PriceSnapshotCheck : Check {
    override val name = "price-snapshot"

    override fun run(context: SnapshotContext): List<Violation> {
        val quotes = context.documents(PriceSchema.QUOTES).associateBy { it.get("_id").toString() }
        return context.documents(Schema.RESERVATIONS).filter { it.getString("quoteId") != null }.mapNotNull { r ->
            val id = r.get("_id").toString()
            val quoteId = r.getString("quoteId")
            val snapshot = r.snapshot() ?: return@mapNotNull Violation(name, id, "견적 $quoteId 예약인데 가격 스냅샷이 없습니다")
            val quote = quotes[quoteId] ?: return@mapNotNull Violation(name, id, "스냅샷이 가리키는 견적 $quoteId 가 없습니다")
            val nights = snapshot.nights("nightlyPrices")
            val quoted = quote.nights("nightlyPrices")
            val total = (snapshot.get("total") as Number).toLong()
            val quotedTotal = (quote.get("total") as Number).toLong()
            val ids = (snapshot.get("rateVersionIds") as? List<*>).orEmpty().map { it.toString() }
            when {
                r.getString("roomTypeId") != quote.getString("roomTypeId") ->
                    Violation(name, id, "객실 타입 ${r.getString("roomTypeId")} ≠ 견적 ${quote.getString("roomTypeId")}")
                nights != quoted -> Violation(name, id, "날짜별 가격 $nights ≠ 견적 $quoted")
                total != quotedTotal -> Violation(name, id, "합계 $total ≠ 견적 $quotedTotal")
                ids != quoted.map { it.rateVersionId } -> Violation(name, id, "요금 버전 목록 $ids ≠ 견적 ${quoted.map { it.rateVersionId }}")
                else -> null
            }
        }
    }
}

/**
 * 스냅샷이 가리키는 요금 버전이 실제로 있고, 같은 객실 타입·날짜·가격이다 (견적 없는 모델 B 예약 포함).
 * 기존 버전을 고치거나 지우면 여기서 드러난다 (요금 버전은 추가만, PLAN 5.6).
 */
internal object RateVersionRefCheck : Check {
    override val name = "rate-version-ref"

    override fun run(context: SnapshotContext): List<Violation> {
        val rates = context.documents(PriceSchema.RATE_VERSIONS).associateBy { it.get("_id").toString() }
        return context.documents(Schema.RESERVATIONS).flatMap { r ->
            val id = r.get("_id").toString()
            val roomTypeId = r.getString("roomTypeId")
            r.snapshot()?.nights("nightlyPrices").orEmpty().mapNotNull { n ->
                val rate = rates[n.rateVersionId] ?: return@mapNotNull Violation(name, id, "${n.date}: 요금 버전 ${n.rateVersionId} 가 없습니다")
                val actual = Triple(rate.getString("roomTypeId"), rate.getString("date"), (rate.get("price") as Number).toLong())
                if (actual != Triple(roomTypeId, n.date, n.price)) {
                    Violation(name, id, "${n.date}: 스냅샷 ($roomTypeId, ${n.date}, ${n.price}) ≠ 요금 버전 ${n.rateVersionId} $actual")
                } else {
                    null
                }
            }
        }
    }
}

/**
 * 요금 버전 중복 0 (PLAN 6절 Phase 5 "재시작 후 요금 버전 중복 0"). 고유 인덱스와 별개로 문서를 직접 센다 (ADR 0005).
 * - (roomTypeId, date, version): 같은 날짜에 같은 버전 번호가 둘이면 "현재 요금"이 모호하다
 * - (roomTypeId, date, pricingRunKey): 배치 실행 하나가 한 날짜에 버전을 두 번 만들었다
 */
internal object RateVersionUniqueCheck : Check {
    override val name = "rate-version-unique"

    override fun run(context: SnapshotContext): List<Violation> {
        val rates = context.documents(PriceSchema.RATE_VERSIONS)
        fun key(d: Document) = "${d.getString("roomTypeId")}:${d.getString("date")}"
        val byVersion = rates.groupBy { "${key(it)} v${(it.get("version") as Number).toInt()}" }
        val byRunKey = rates.filter { it.getString("pricingRunKey") != null }.groupBy { "${key(it)} ${it.getString("pricingRunKey")}" }
        return (byVersion + byRunKey).filterValues { it.size > 1 }.map { (k, docs) ->
            Violation(name, k, "요금 버전 ${docs.size}개: ${docs.map { it.get("_id") }}")
        }
    }
}

val priceChecks: List<Check> = listOf(PriceSnapshotCheck, RateVersionRefCheck, RateVersionUniqueCheck)
