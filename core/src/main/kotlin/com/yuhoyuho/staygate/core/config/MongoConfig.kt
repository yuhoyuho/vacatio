package com.yuhoyuho.staygate.core.config

import com.yuhoyuho.staygate.core.common.tx.RetryPolicy
import com.yuhoyuho.staygate.core.common.tx.RetryingCommitTransactionManager
import com.yuhoyuho.staygate.core.common.tx.Sleeper
import com.yuhoyuho.staygate.core.common.tx.TxRunner
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.mongodb.MongoDatabaseFactory
import org.springframework.data.mongodb.MongoTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * Spring Boot는 Mongo 트랜잭션 매니저를 자동 등록하지 않는다.
 * 등록하면 TransactionTemplate(트랜잭션 자동 구성)이 Mongo 세션 트랜잭션으로 동작한다.
 * 전제: Mongo가 replica set이어야 한다(infra/docker-compose.yml의 rs0).
 *
 * 서비스 코드는 @Transactional 대신 TxRunner를 쓴다. 재시도가 트랜잭션 전체를 감싸야 하기 때문이다 (ADR 0007-8).
 */
@Configuration(proxyBeanMethods = false)
class MongoConfig {

    @Bean
    fun transactionManager(databaseFactory: MongoDatabaseFactory): MongoTransactionManager =
        RetryingCommitTransactionManager(databaseFactory, maxCommitRetries = 3)

    /** 재시도·대기에 쓰는 sleep. 생성자로 주입해 테스트가 실제로 기다리지 않게 바꿀 수 있다. */
    @Bean
    fun sleeper(): Sleeper = Sleeper.THREAD

    @Bean
    fun txRunner(
        transactionTemplate: TransactionTemplate,
        meterRegistry: MeterRegistry,
        sleeper: Sleeper,
        @Value("\${staygate.tx.max-retries:3}") maxRetries: Int,
        @Value("\${staygate.tx.base-backoff:10ms}") baseBackoff: Duration,
        @Value("\${staygate.tx.max-backoff:200ms}") maxBackoff: Duration,
    ): TxRunner = TxRunner(transactionTemplate, RetryPolicy(maxRetries, baseBackoff, maxBackoff), meterRegistry, sleeper)
}
