package com.yuhoyuho.staygate.core.common.tx

import com.mongodb.MongoException
import com.yuhoyuho.staygate.core.common.error.ErrorCode
import com.yuhoyuho.staygate.core.common.error.StayGateException
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import kotlin.random.Random

fun interface Sleeper {
    fun sleep(duration: Duration)

    companion object {
        val THREAD = Sleeper { Thread.sleep(it) }
    }
}

/**
 * Mongo 트랜잭션 실행기. 재시도가 트랜잭션 **전체**를 감싸야 하므로 `@Transactional` 대신 이것만 쓴다 (구현 명세 5.4).
 * - `TransientTransactionError` 라벨(WriteConflict 등)이면 트랜잭션 전체를 다시 실행한다.
 * - 재시도를 다 쓰면 `RETRY_LATER`(503)로 끝낸다. 매진(409)과 구분된다.
 * - 업무 예외와 라벨 없는 오류는 재시도하지 않는다.
 * - 커밋 결과를 모르는 경우(`UnknownTransactionCommitResult`)는 [RetryingCommitTransactionManager]가 커밋만 재시도한다.
 */
class TxRunner(
    private val transactions: TransactionOperations,
    private val policy: RetryPolicy,
    private val meterRegistry: MeterRegistry,
    private val sleeper: Sleeper = Sleeper.THREAD,
    private val random: Random = Random.Default,
) {
    fun <T> run(operation: String, block: () -> T): T {
        var retry = 0
        while (true) {
            try {
                @Suppress("UNCHECKED_CAST")
                return transactions.execute { block() } as T
            } catch (e: Throwable) {
                if (!e.hasMongoLabel(TRANSIENT_TRANSACTION_ERROR)) throw e
                if (retry >= policy.maxRetries) {
                    meterRegistry.counter("staygate.tx.retry.exhausted", "operation", operation).increment()
                    log.warn("트랜잭션 재시도 소진 operation={} retries={}", operation, retry)
                    throw StayGateException(ErrorCode.RETRY_LATER, "쓰기 충돌이 계속되어 처리하지 못했습니다. 잠시 후 다시 시도하세요", e)
                }
                retry++
                meterRegistry.counter("staygate.tx.retries", "operation", operation).increment()
                sleeper.sleep(policy.backoff(retry, random))
            }
        }
    }

    companion object {
        const val TRANSIENT_TRANSACTION_ERROR: String = MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL
        private val log = LoggerFactory.getLogger(TxRunner::class.java)
    }
}

/** Spring이 Mongo 예외를 DataAccessException으로 감싸므로 cause 체인 전체에서 라벨을 찾는다. */
fun Throwable.hasMongoLabel(label: String): Boolean =
    generateSequence(this) { it.cause.takeIf { cause -> cause !== it } }
        .filterIsInstance<MongoException>()
        .any { it.hasErrorLabel(label) }
