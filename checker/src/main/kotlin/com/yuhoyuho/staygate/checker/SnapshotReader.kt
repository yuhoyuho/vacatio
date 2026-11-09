package com.yuhoyuho.staygate.checker

import com.mongodb.ReadConcern
import com.mongodb.TransactionOptions
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoDatabase
import org.bson.Document

/** 같은 스냅샷 안의 읽기. 여러 검사가 같은 컬렉션을 쓰므로 컬렉션마다 한 번만 읽는다. */
class SnapshotContext(val database: MongoDatabase, val session: ClientSession) {
    private val cache = mutableMapOf<String, List<Document>>()

    fun documents(collection: String): List<Document> =
        cache.getOrPut(collection) { database.getCollection(collection).find(session).into(mutableListOf()) }
}

/**
 * PLAN 7절 "실행 중 검사": readConcern `snapshot` 읽기 전용 트랜잭션.
 * 스냅샷 시점은 트랜잭션의 첫 읽기에서 정해지고, 이후 다른 세션의 쓰기는 보이지 않는다.
 * 읽기만 하므로 커밋하지 않고 항상 abort한다.
 * 주의: Mongo 트랜잭션 수명 제한(기본 60초) 안에 끝나야 한다 → 날짜 범위 단위로 나눠 호출한다.
 */
object SnapshotReader {

    private val options: TransactionOptions = TransactionOptions.builder()
        .readConcern(ReadConcern.SNAPSHOT)
        .build()

    fun <T> read(client: MongoClient, databaseName: String, block: (SnapshotContext) -> T): T =
        client.startSession().use { session ->
            session.startTransaction(options)
            val result = try {
                block(SnapshotContext(client.getDatabase(databaseName), session))
            } catch (e: Throwable) {
                // abort 실패가 원래 원인(검사 실패)을 덮지 않게 suppressed로만 붙인다.
                runCatching { abortIfActive(session) }.exceptionOrNull()?.let(e::addSuppressed)
                throw e
            }
            abortIfActive(session)
            result
        }

    private fun abortIfActive(session: ClientSession) {
        if (session.hasActiveTransaction()) session.abortTransaction()
    }
}
