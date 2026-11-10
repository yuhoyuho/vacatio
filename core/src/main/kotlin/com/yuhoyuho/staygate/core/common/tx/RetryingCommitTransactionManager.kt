package com.yuhoyuho.staygate.core.common.tx

import com.mongodb.MongoException
import org.springframework.data.mongodb.MongoDatabaseFactory
import org.springframework.data.mongodb.MongoTransactionManager
import java.time.Duration

/**
 * 커밋 결과를 모르는 경우(`UnknownTransactionCommitResult` 라벨)에는 트랜잭션 전체가 아니라 **커밋만** 다시 시도한다.
 * Mongo 공식 권고이자 Spring Data MongoDB 문서의 `doCommit` 재정의 방식이다 (ADR 0007-8).
 * 커밋은 멱등이므로 같은 트랜잭션 커밋을 다시 보내도 두 번 반영되지 않는다.
 * 재시도 사이에 [backoff]부터 두 배씩 기다린다. primary 교체 같은 짧은 장애를 바로 연달아 두드려 소진하지 않기 위해서다.
 */
class RetryingCommitTransactionManager(
    databaseFactory: MongoDatabaseFactory,
    private val maxCommitRetries: Int = 3,
    private val backoff: Duration = Duration.ofMillis(50),
    private val sleeper: Sleeper = Sleeper.THREAD,
) : MongoTransactionManager(databaseFactory) {

    override fun doCommit(transactionObject: MongoTransactionObject) = commitWithRetry { transactionObject.commitTransaction() }

    /** MongoTransactionObject는 protected 타입이라 커밋 동작만 함수로 받는다 (단위 테스트용 분리). */
    internal fun commitWithRetry(commit: () -> Unit) {
        var retry = 0
        while (true) {
            try {
                commit()
                return
            } catch (e: MongoException) {
                if (!e.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL) || retry >= maxCommitRetries) throw e
                sleeper.sleep(backoff.multipliedBy(1L shl retry))
                retry++
            }
        }
    }
}
