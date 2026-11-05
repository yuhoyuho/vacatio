package com.yuhoyuho.staygate.checker

import com.mongodb.MongoException
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** Docker 없이 SnapshotReader의 예외 처리만 본다. */
class SnapshotReaderAbortTest {

    private val session = mockk<ClientSession>(relaxed = true)
    private val client = mockk<MongoClient> {
        every { startSession() } returns session
        every { getDatabase(any()) } returns mockk()
    }

    @Test
    fun `검사 중 예외가 나고 abort까지 실패해도 원래 예외를 던지고 abort 오류는 suppressed로 남긴다`() {
        every { session.hasActiveTransaction() } returns true
        every { session.abortTransaction() } throws MongoException("abort failed")

        assertThatThrownBy { SnapshotReader.read(client, "staygate") { error("검사 실패") } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("검사 실패")
            .satisfies({ e -> assertThat(e.suppressed).singleElement().isInstanceOf(MongoException::class.java) })
    }

    @Test
    fun `검사가 성공하면 abort하고 세션을 닫는다`() {
        every { session.hasActiveTransaction() } returns true
        every { session.abortTransaction() } just runs

        SnapshotReader.read(client, "staygate") { }

        verify { session.abortTransaction() }
        verify { session.close() }
    }
}
