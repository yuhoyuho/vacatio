package com.yuhoyuho.staygate.core.common.tx

import com.mongodb.MongoException
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.data.mongodb.MongoDatabaseFactory

class RetryingCommitTransactionManagerTest {

    private val sleeps = mutableListOf<java.time.Duration>()
    private val manager = RetryingCommitTransactionManager(
        mockk<MongoDatabaseFactory>(relaxed = true),
        maxCommitRetries = 3,
        backoff = java.time.Duration.ofMillis(50),
        sleeper = { sleeps += it },
    )

    @Test
    fun `커밋 재시도 사이에 점점 길게 기다려 짧은 장애를 넘긴다`() {
        // 코드 리뷰 #7: 백오프 없이 바로 재시도하면 primary 교체 같은 짧은 장애에 3회를 순식간에 다 쓴다
        var commits = 0

        manager.commitWithRetry { if (++commits < 4) throw unknownCommitResult() }

        assertThat(sleeps).containsExactly(java.time.Duration.ofMillis(50), java.time.Duration.ofMillis(100), java.time.Duration.ofMillis(200))
    }

    private fun unknownCommitResult() =
        MongoException(50, "timeout").apply { addLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL) }

    @Test
    fun `커밋 결과를 모르면 트랜잭션 전체가 아니라 커밋만 다시 시도한다`() {
        var commits = 0

        manager.commitWithRetry { if (++commits < 3) throw unknownCommitResult() }

        assertThat(commits).isEqualTo(3)
    }

    @Test
    fun `커밋 재시도 3회를 다 쓰면 원래 오류를 던진다`() {
        var commits = 0

        assertThatThrownBy { manager.commitWithRetry { commits++; throw unknownCommitResult() } }
            .isInstanceOf(MongoException::class.java)

        assertThat(commits).isEqualTo(1 + 3)
    }

    @Test
    fun `다른 커밋 오류는 재시도하지 않는다`() {
        var commits = 0

        assertThatThrownBy { manager.commitWithRetry { commits++; throw MongoException(112, "WriteConflict") } }
            .isInstanceOf(MongoException::class.java)

        assertThat(commits).isEqualTo(1)
    }
}
