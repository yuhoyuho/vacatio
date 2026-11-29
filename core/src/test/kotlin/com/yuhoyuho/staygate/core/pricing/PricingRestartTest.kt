package com.yuhoyuho.staygate.core.pricing

import com.mongodb.client.MongoClient
import com.yuhoyuho.staygate.checker.priceChecks
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import com.yuhoyuho.staygate.core.inventory.InventoryDay
import com.yuhoyuho.staygate.core.quote.RateSource
import com.yuhoyuho.staygate.core.quote.RateVersion
import com.yuhoyuho.staygate.core.support.Fixtures
import com.yuhoyuho.staygate.core.support.IndependentChecker
import com.yuhoyuho.staygate.core.support.IntegrationTest
import com.yuhoyuho.staygate.core.support.IntegrationTestBase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.bson.Document
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.batch.core.BatchStatus
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import java.time.LocalDate

/**
 * 가격 배치 재시작 (PLAN 6절 Phase 5, ADR 0014 P-5·P-8): 배치가 중간에 실패한 뒤 재시작해도 요금 버전 중복 0.
 * 객실 타입 3개 × 60일 = 180일, 모두 점유율 80% → 날짜마다 BATCH 버전이 정확히 1개 생겨야 한다. 청크 50.
 */
@IntegrationTest
class PricingRestartTest(
    @Autowired private val runner: PricingRunner,
    @Autowired private val faults: PricingFaults,
    @Autowired private val fx: Fixtures,
    @Autowired private val mongoClient: MongoClient,
) : IntegrationTestBase() {

    private val runDate = LocalDate.of(2026, 12, 1)
    private val roomTypes = listOf("rt-a", "rt-b", "rt-c")
    private val days = 60
    private val expected = roomTypes.size * days

    @BeforeEach
    fun 재고_180일_점유율_80퍼센트() {
        roomTypes.forEach { fx.room(it, runDate, days = days, total = 10, price = 100_000) }
        mongoTemplate.updateMulti(Query(), Update().set("confirmed", 8), InventoryDay::class.java)
    }

    @AfterEach
    fun 장애_주입_해제() = faults.arm(0)

    private fun batchVersions(): List<RateVersion> =
        mongoTemplate.find(Query(Criteria.where("source").`is`(RateSource.BATCH.name)), RateVersion::class.java)

    private fun assertExactlyOneVersionPerDay() {
        val versions = batchVersions()
        assertThat(versions).hasSize(expected)
        assertThat(versions.groupBy { it.roomTypeId to it.date }.values).allSatisfy { assertThat(it).hasSize(1) }
        assertThat(versions).allSatisfy {
            assertThat(it.price).isEqualTo(130_000L)
            assertThat(it.version).isEqualTo(2)
            assertThat(it.pricingRunKey).isEqualTo("2026-12-01#t1")
        }
        // 마지막 판정은 독립 검사기 (재고 카운터는 직접 만든 값이라 가격 검사만 본다)
        val report = IndependentChecker.run(mongoClient, mongoTemplate, priceChecks)
        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        assertThat(report.violations).isEmpty()
    }

    @Test
    fun `청크 실패 뒤 같은 파라미터로 다시 시작하면 커밋된 위치부터 이어 가고 요금 버전 중복이 0이다`() {
        faults.arm(120) // 3번째 청크(101~150번째) 중간에 실패

        val failed = runner.run(runDate, trigger = "t1", horizonDays = days)

        assertThat(failed.status).isEqualTo(BatchStatus.FAILED)
        // 청크 쓰기와 스텝 메타데이터가 같은 트랜잭션: 실패한 청크의 쓰기는 하나도 남지 않는다
        assertThat(batchVersions()).hasSize(100)

        val restarted = runner.run(runDate, trigger = "t1", horizonDays = days)

        assertThat(restarted.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(restarted.readCount).isEqualTo((expected - 100).toLong()) // 커밋된 위치(100건)부터
        assertExactlyOneVersionPerDay()
        assertThat(runner.recent(limit = 10).map { it.status }).containsExactly(BatchStatus.COMPLETED, BatchStatus.FAILED)
    }

    @Test
    fun `프로세스가 죽어 STARTED로 남은 실행은 시작할 때 FAILED로 정리되고 재시작하면 중복이 0이다`() {
        faults.arm(120)
        val crashed = runner.run(runDate, trigger = "t1", horizonDays = days)
        // 강제 종료를 흉내 낸다: 실행·스텝이 STARTED이고 끝난 시각이 없다
        mongoTemplate.getCollection("BATCH_JOB_EXECUTION").updateOne(
            Document("jobExecutionId", crashed.executionId),
            Document("\$set", Document("status", "STARTED").append("endTime", null)),
        )
        mongoTemplate.getCollection("BATCH_STEP_EXECUTION").updateMany(
            Document("jobExecutionId", crashed.executionId),
            Document("\$set", Document("status", "STARTED").append("endTime", null)),
        )
        assertThatThrownBy { runner.run(runDate, trigger = "t1", horizonDays = days) }
            .isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(ErrorCode.PRICING_RUN_IN_PROGRESS) }

        assertThat(runner.recoverStale()).isEqualTo(1)
        val restarted = runner.run(runDate, trigger = "t1", horizonDays = days)

        assertThat(restarted.status).isEqualTo(BatchStatus.COMPLETED)
        assertExactlyOneVersionPerDay()
    }

    @Test
    fun `쓰기 충돌 같은 일시적 실패는 실행기가 같은 파라미터로 스스로 재시작해 끝낸다`() {
        faults.armTransient(120)

        val run = runner.run(runDate, trigger = "t1", horizonDays = days)

        assertThat(run.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(run.readCount).isEqualTo((expected - 100).toLong()) // 재시작 실행은 커밋된 100건 뒤부터
        assertThat(runner.recent(limit = 10).map { it.status }).containsExactly(BatchStatus.COMPLETED, BatchStatus.FAILED)
        assertExactlyOneVersionPerDay()
    }

    @Test
    fun `실패 없이 한 번에 돈 결과와 재시작 결과가 같다`() {
        val clean = runner.run(runDate, trigger = "t1", horizonDays = days)

        assertThat(clean.status).isEqualTo(BatchStatus.COMPLETED)
        assertThat(clean.writeCount).isEqualTo(expected.toLong())
        assertExactlyOneVersionPerDay()
    }
}
