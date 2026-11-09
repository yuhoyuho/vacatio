package com.yuhoyuho.staygate.core.reservation

import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.idempotency.IdempotencyRecord
import com.yuhoyuho.staygate.core.inventory.InventoryOperations
import com.yuhoyuho.staygate.core.inventory.LedgerTransition
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import java.time.Instant
import java.time.LocalDate

/** PLAN 5.3 멱등성: Redis가 사라져도, 멱등 기록이 만료돼도 중복 생성 0. */
@IntegrationTest
class HoldIdempotencyTest(
    @Autowired private val holds: HoldService,
    @Autowired private val inventory: InventoryOperations,
    @Autowired private val redis: StringRedisTemplate,
    @Autowired private val cache: com.yuhoyuho.staygate.core.idempotency.IdempotencyCache,
    @Autowired private val fx: Fixtures,
) : IntegrationTestBase() {

    private val roomType = "deluxe"
    private val checkIn = LocalDate.of(2026, 12, 24)
    private lateinit var quoteId: String
    private lateinit var otherQuoteId: String

    @BeforeEach
    fun 준비() {
        fx.room(roomType, checkIn, days = 3, total = 5)
        quoteId = fx.quote(roomType, checkIn, checkIn.plusDays(2)).quoteId
        otherQuoteId = fx.quote(roomType, checkIn, checkIn.plusDays(3)).quoteId
    }

    private fun hold(key: String = "k1", quote: String = quoteId, client: String = "c1") = holds.hold(HoldCommand(client, key, quote))

    private fun deleteIdempotencyRecords() = mongoTemplate.remove(Query(), IdempotencyRecord::class.java)

    private fun assertCode(code: ErrorCode, block: () -> Unit) =
        assertThatThrownBy(block).isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(code) }

    @Test
    fun `같은 키로 100회 재전송해도 예약은 1건이고 모두 처음과 같은 응답이다`() {
        val first = hold()

        val replays = (1..100).map { hold() }

        assertThat(first.status).isEqualTo(HttpStatus.CREATED)
        assertThat(replays).allSatisfy { assertThat(it).isEqualTo(first) }
        assertThat(fx.reservations()).hasSize(1)
        assertThat(fx.day(roomType, checkIn).held).isEqualTo(1)
    }

    @Test
    fun `같은 키에 다른 내용이면 422 IDEMPOTENCY_KEY_REUSED이고 예약은 그대로다`() {
        hold()

        assertCode(ErrorCode.IDEMPOTENCY_KEY_REUSED) { hold(quote = otherQuoteId) }

        assertThat(fx.reservations()).hasSize(1)
        assertThat(fx.day(roomType, checkIn.plusDays(2)).held).isZero()
    }

    @Test
    fun `Redis를 비운 뒤 재전송해도 결과가 같다`() {
        val first = hold()
        flushRedis()

        assertThat(hold()).isEqualTo(first)
        assertThat(fx.reservations()).hasSize(1)
    }

    @Test
    fun `성공 응답은 Redis에 짧게 캐시된다`() {
        hold()

        val key = cache.redisKey("hold:c1", "k1")
        assertThat(redis.hasKey(key)).isTrue()
        assertThat(redis.getExpire(key)).isBetween(1L, 300L)
    }

    @Test
    fun `멱등 기록이 지워진 뒤 같은 요청이 오면 생성 키로 기존 예약을 돌려준다`() {
        val first = hold()
        deleteIdempotencyRecords()
        flushRedis()

        val again = hold()

        assertThat(again.status).isEqualTo(HttpStatus.OK)
        assertThat(again.body.reservationId).isEqualTo(first.body.reservationId)
        assertThat(fx.reservations()).hasSize(1)
        assertThat(fx.day(roomType, checkIn).held).isEqualTo(1)
    }

    @Test
    fun `멱등 기록이 지워지고 견적이 만료된 뒤에도 같은 요청은 기존 예약을 돌려준다`() {
        // 코드 리뷰 #3: 생성 키 조회가 견적 검증보다 먼저여야 한다 (7일 뒤 재시도는 견적이 항상 만료돼 있다)
        val first = hold()
        deleteIdempotencyRecords()
        flushRedis()
        clock.advance(java.time.Duration.ofDays(8))

        val again = hold()

        assertThat(again.status).isEqualTo(HttpStatus.OK)
        assertThat(again.body.reservationId).isEqualTo(first.body.reservationId)
        assertThat(fx.reservations()).hasSize(1)
    }

    @Test
    fun `멱등 기록이 지워진 뒤 날짜가 매진이어도 같은 요청은 기존 예약을 돌려준다`() {
        fx.room("single", checkIn, days = 1, total = 1)
        val singleQuote = fx.quote("single", checkIn, checkIn.plusDays(1)).quoteId
        val first = hold(key = "only", quote = singleQuote) // 이 예약으로 매진
        deleteIdempotencyRecords()
        flushRedis()

        val again = hold(key = "only", quote = singleQuote)

        assertThat(again.body.reservationId).isEqualTo(first.body.reservationId)
        assertThat(fx.day("single", checkIn).held).isEqualTo(1)
    }

    @Test
    fun `멱등 기록이 지워진 뒤 같은 키에 다른 내용이면 422다`() {
        hold()
        deleteIdempotencyRecords()
        flushRedis()

        assertCode(ErrorCode.IDEMPOTENCY_KEY_REUSED) { hold(quote = otherQuoteId) }
        assertThat(fx.reservations()).hasSize(1)
    }

    @Test
    fun `매진 응답은 멱등 기록에 남지 않아 재고가 풀리면 같은 키로 다시 시도할 수 있다`() {
        fx.room("single", checkIn, days = 1, total = 1)
        inventory.hold("single", checkIn, "other", clock.instant())
        val singleQuote = fx.quote("single", checkIn, checkIn.plusDays(1)).quoteId

        assertCode(ErrorCode.SOLD_OUT) { hold(key = "k9", quote = singleQuote) }
        inventory.releaseHeld("single", checkIn, "other", LedgerTransition.CANCEL, clock.instant())

        assertThat(hold(key = "k9", quote = singleQuote).status).isEqualTo(HttpStatus.CREATED)
    }

    @Test
    fun `다른 클라이언트는 같은 키를 써도 각자 예약이 생긴다`() {
        val a = hold(client = "c1")
        val b = hold(client = "c2")

        assertThat(a.body.reservationId).isNotEqualTo(b.body.reservationId)
        assertThat(fx.reservations()).hasSize(2)
    }

    @Test
    fun `시계가 밀리초보다 정밀해도 재전송 응답은 처음 응답과 같다`() {
        // Mongo는 시각을 밀리초까지만 저장한다. 처음 응답과 저장 후 다시 읽은 응답이 달라지면 안 된다
        clock.setTo(Instant.parse("2026-12-01T03:00:00.123456789Z"))
        quoteId = fx.quote(roomType, checkIn, checkIn.plusDays(2)).quoteId
        val first = hold(key = "precise")
        flushRedis()

        assertThat(hold(key = "precise")).isEqualTo(first)
    }

    @Test
    fun `생성 예약에 요청 해시를 함께 저장한다`() {
        hold()

        assertThat(fx.reservations().single().creationRequestHash).hasSize(64)
    }
}
