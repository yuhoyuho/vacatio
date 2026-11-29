package com.yuhoyuho.staygate.core.quote

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.reservation.HoldCommand
import com.yuhoyuho.staygate.core.reservation.HoldService
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.bson.Document
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.Sort
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 요금 버전 추가 (ADR 0014 P-1·P-2): 기존 버전은 고치지 않고 `최고 버전 + 1`을 즉시 적용으로 추가한다.
 * 같은 날짜에 동시에 추가해도 버전 번호가 겹치지 않고, 같은 배치 실행 키는 한 날짜에 버전을 하나만 만든다.
 */
@IntegrationTest
class RateVersionAppendTest(
    @Autowired private val rates: RateOperations,
    @Autowired private val holds: HoldService,
    @Autowired private val fx: Fixtures,
    @Autowired private val transactionManager: org.springframework.transaction.PlatformTransactionManager,
) : IntegrationTestBase() {

    private val roomType = "deluxe"
    private val date = LocalDate.of(2026, 12, 24)

    private fun versions(): List<RateVersion> = mongoTemplate.find(
        Query(Criteria.where("roomTypeId").`is`(roomType).and("date").`is`("2026-12-24")).with(Sort.by("version")),
        RateVersion::class.java,
    )

    @Test
    fun `운영자 변경은 최고 버전 다음 번호로 즉시 적용되고 기존 버전은 그대로 남는다`() {
        val seed = rates.seed(roomType, date, 100_000)

        val manual = rates.append(roomType, date, 120_000, RateSource.MANUAL)

        assertThat(manual.version).isEqualTo(2)
        assertThat(manual.source).isEqualTo(RateSource.MANUAL)
        assertThat(manual.effectiveFrom).isEqualTo(clock.instant())
        assertThat(manual.pricingRunKey).isNull()
        assertThat(versions().map { it.version to it.price }).containsExactly(1 to 100_000L, 2 to 120_000L)
        assertThat(versions().first()).isEqualTo(seed)
        assertThat(rates.current(roomType, listOf(date))[date]!!.price).isEqualTo(120_000L)
    }

    @Test
    fun `source 필드가 없는 Phase 1 시드 문서는 SEED로 읽는다`() {
        mongoTemplate.getCollection(RateVersion.COLLECTION).insertOne(
            Document(mapOf("roomTypeId" to roomType, "date" to "2026-12-24", "price" to 100_000L, "version" to 1, "effectiveFrom" to java.util.Date(0))),
        )

        assertThat(versions().single().source).isEqualTo(RateSource.SEED)
        assertThat(rates.append(roomType, date, 110_000, RateSource.MANUAL).version).isEqualTo(2)
    }

    @Test
    fun `기준가는 SEED와 MANUAL 중 가장 높은 버전이고 BATCH 버전은 기준가가 아니다`() {
        rates.seed(roomType, date, 100_000)
        rates.append(roomType, date, 130_000, RateSource.BATCH, pricingRunKey = "2026-12-01#scheduled")
        assertThat(rates.base(roomType, date)!!.price).isEqualTo(100_000L)

        rates.append(roomType, date, 90_000, RateSource.MANUAL)
        rates.append(roomType, date, 117_000, RateSource.BATCH, pricingRunKey = "2026-12-02#scheduled")

        assertThat(rates.base(roomType, date)!!.price).isEqualTo(90_000L)
        assertThat(rates.current(roomType, listOf(date))[date]!!.price).isEqualTo(117_000L)
    }

    @Test
    fun `같은 배치 실행 키로 다시 추가하면 새 버전 없이 처음 만든 버전을 돌려준다`() {
        rates.seed(roomType, date, 100_000)
        val first = rates.append(roomType, date, 130_000, RateSource.BATCH, pricingRunKey = "2026-12-01#scheduled")

        val again = rates.append(roomType, date, 150_000, RateSource.BATCH, pricingRunKey = "2026-12-01#scheduled")

        assertThat(again).isEqualTo(first)
        assertThat(versions()).hasSize(2)
    }

    @Test
    fun `같은 날짜에 동시에 추가해도 버전 번호가 겹치지 않고 빈 번호도 없다`() {
        rates.seed(roomType, date, 100_000)
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val results = (1..threads).map { n ->
            pool.submit<Result<RateVersion>> {
                start.await()
                runCatching { rates.append(roomType, date, 100_000L + n * 1_000, RateSource.MANUAL) }
            }
        }
        start.countDown()
        val outcomes = results.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        val succeeded = outcomes.mapNotNull { it.getOrNull() }
        val failed = outcomes.mapNotNull { it.exceptionOrNull() }
        // 재시도(5회)를 다 쓴 요청은 RETRY_LATER로 끝난다. 그 밖의 실패는 없어야 한다
        assertThat(failed).allSatisfy { assertThat((it as StayGateException).code).isEqualTo(ErrorCode.RETRY_LATER) }
        assertThat(succeeded).isNotEmpty()
        assertThat(versions().map { it.version }).containsExactlyElementsOf((1..1 + succeeded.size).toList())
        assertThat(succeeded.map { it.version }).doesNotHaveDuplicates()
    }

    @Test
    fun `0원 이하 요금은 INVALID_REQUEST이고 버전을 만들지 않는다`() {
        rates.seed(roomType, date, 100_000)

        assertThatThrownBy { rates.append(roomType, date, 0, RateSource.MANUAL) }
            .isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(ErrorCode.INVALID_REQUEST) }
        assertThat(versions()).hasSize(1)
    }

    @Test
    fun `견적을 받은 뒤 요금이 바뀌어도 HOLD 스냅샷은 견적의 가격과 요금 버전이다`() {
        fx.room(roomType, date, days = 1, total = 3, price = 100_000)
        val quote = fx.quote(roomType, date, date.plusDays(1))
        rates.append(roomType, date, 150_000, RateSource.MANUAL)
        clock.advance(Duration.ofMinutes(1))

        val snapshot = holds.hold(HoldCommand("c1", "k1", quote.quoteId)).body.priceSnapshot

        assertThat(snapshot.total).isEqualTo(100_000L)
        assertThat(snapshot.rateVersionIds).containsExactly(quote.nightlyPrices.single().rateVersionId)
        assertThat(fx.quote(roomType, date, date.plusDays(1)).total).isEqualTo(150_000L)
    }

    @Test
    fun `배치 청크 트랜잭션의 스냅샷 뒤에 다른 쪽이 버전을 커밋해도 청크 안의 추가는 충돌 없이 그다음 번호를 쓴다`() {
        // CI에서 발견 (Phase 5 TS): 청크 시작 스냅샷으로 최고 버전을 읽으면, 그 사이 커밋된 운영자 변경과 같은 번호를 써서 WriteConflict
        rates.seed(roomType, date, 100_000)
        val tx = org.springframework.transaction.support.TransactionTemplate(transactionManager)

        val created = tx.execute {
            rates.base(roomType, date) // 청크의 processor처럼 먼저 읽어 스냅샷을 잡는다
            java.util.concurrent.CompletableFuture.runAsync { rates.append(roomType, date, 120_000, RateSource.MANUAL) }.get()
            rates.appendOnce(roomType, date, 130_000, RateSource.BATCH, pricingRunKey = "2026-12-01#t1")
        }!!

        assertThat(created.version).isEqualTo(3)
        assertThat(versions().map { it.version to it.source }).containsExactly(1 to RateSource.SEED, 2 to RateSource.MANUAL, 3 to RateSource.BATCH)
    }
}
