package com.yuhoyuho.staygate.core.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.mongodb.MongoDatabaseFactory
import org.springframework.data.mongodb.MongoTransactionManager

/**
 * Spring Boot는 Mongo 트랜잭션 매니저를 자동 등록하지 않는다.
 * 등록하면 @Transactional과 TransactionTemplate(트랜잭션 자동 구성)이 Mongo 세션 트랜잭션으로 동작한다.
 * 전제: Mongo가 replica set이어야 한다(infra/docker-compose.yml의 rs0).
 */
@Configuration(proxyBeanMethods = false)
class MongoConfig {

    @Bean
    fun transactionManager(databaseFactory: MongoDatabaseFactory): MongoTransactionManager =
        MongoTransactionManager(databaseFactory)
}
