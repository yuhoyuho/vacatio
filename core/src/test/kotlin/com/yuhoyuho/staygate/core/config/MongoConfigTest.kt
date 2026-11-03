package com.yuhoyuho.staygate.core.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.mongodb.MongoTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * Docker 없이 확인할 수 있는 배선만 본다. 실제 커밋·롤백은 MongoTransactionTest(Testcontainers)가 맡는다.
 * Mongo 클라이언트는 첫 요청 전까지 접속하지 않으므로 Mongo 없이도 컨텍스트가 뜬다.
 */
@SpringBootTest
class MongoConfigTest(@Autowired private val transactionTemplate: TransactionTemplate) {

    @Test
    fun `트랜잭션 템플릿은 Mongo 트랜잭션 매니저를 사용한다`() {
        assertThat(transactionTemplate.transactionManager).isInstanceOf(MongoTransactionManager::class.java)
    }
}
