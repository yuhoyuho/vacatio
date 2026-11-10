package com.yuhoyuho.staygate.core.common.tx

import com.mongodb.MongoException
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.data.mongodb.UncategorizedMongoDbException
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import kotlin.random.Random

class TxRunnerTest {

    private val registry = SimpleMeterRegistry()
    private val sleeps = mutableListOf<Duration>()
    private val runner = TxRunner(
        transactions = TransactionOperations.withoutTransaction(),
        policy = RetryPolicy(maxRetries = 3, baseBackoff = Duration.ofMillis(10), maxBackoff = Duration.ofMillis(200)),
        meterRegistry = registry,
        sleeper = { sleeps += it },
        random = Random(0),
    )

    private fun transient() = MongoException(112, "WriteConflict").apply { addLabel(TxRunner.TRANSIENT_TRANSACTION_ERROR) }

    @Test
    fun `TransientTransactionError면 트랜잭션 전체를 다시 실행해 성공한다`() {
        var attempts = 0

        val result = runner.run("hold") {
            attempts++
            if (attempts < 3) throw transient()
            "ok"
        }

        assertThat(result).isEqualTo("ok")
        assertThat(attempts).isEqualTo(3)
        assertThat(sleeps).hasSize(2)
        assertThat(registry.counter("staygate.tx.retries", "operation", "hold").count()).isEqualTo(2.0)
    }

    @Test
    fun `Spring 예외로 감싸져 있어도 cause 체인에서 Transient 라벨을 찾는다`() {
        var attempts = 0

        runner.run("hold") {
            attempts++
            if (attempts == 1) throw UncategorizedMongoDbException("wrapped", transient())
        }

        assertThat(attempts).isEqualTo(2)
    }

    @Test
    fun `재시도 3회를 다 쓰면 RETRY_LATER로 끝나고 소진 지표를 올린다`() {
        var attempts = 0

        assertThatThrownBy { runner.run("hold") { attempts++; throw transient() } }
            .isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(ErrorCode.RETRY_LATER) }
            .hasCauseInstanceOf(MongoException::class.java)

        assertThat(attempts).isEqualTo(1 + 3)
        assertThat(registry.counter("staygate.tx.retry.exhausted", "operation", "hold").count()).isEqualTo(1.0)
    }

    @Test
    fun `업무 예외는 재시도하지 않고 그대로 던진다`() {
        var attempts = 0

        assertThatThrownBy { runner.run("hold") { attempts++; throw StayGateException(ErrorCode.SOLD_OUT) } }
            .isInstanceOfSatisfying(StayGateException::class.java) { assertThat(it.code).isEqualTo(ErrorCode.SOLD_OUT) }

        assertThat(attempts).isEqualTo(1)
        assertThat(sleeps).isEmpty()
    }

    @Test
    fun `라벨이 없는 Mongo 오류도 재시도하지 않는다`() {
        var attempts = 0

        assertThatThrownBy { runner.run("hold") { attempts++; throw MongoException(11000, "E11000 duplicate key") } }
            .isInstanceOf(MongoException::class.java)

        assertThat(attempts).isEqualTo(1)
    }
}
