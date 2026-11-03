package com.yuhoyuho.staygate.checker

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClients
import org.bson.Document
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** core application.yml의 기본값과 같다. */
internal const val DEFAULT_URI = "mongodb://localhost:27017/staygate?directConnection=true"
private const val DEFAULT_DATABASE = "staygate"

/**
 * 등록된 불변식. Phase 1에서 초과 확정(Σ 확정 수량 ≤ total)·재고 카운터 일치 검사를 추가한다.
 */
internal val registeredChecks: List<Check> = emptyList()

/** 우선순위: `--uri=` 인자 > `STAYGATE_MONGO_URI` > [DEFAULT_URI] */
internal fun resolveUri(args: Array<String>, env: Map<String, String>): String =
    args.firstOrNull { it.startsWith("--uri=") }?.removePrefix("--uri=")
        ?: env["STAYGATE_MONGO_URI"]
        ?: DEFAULT_URI

/**
 * @return 0 위반 없음, 1 위반 있음, 2 실행 오류(접속 실패 등 — 판정 불가)
 */
internal fun runChecker(uri: String, checks: List<Check>): Int = try {
    val connection = ConnectionString(uri)
    val database = connection.database ?: DEFAULT_DATABASE
    val settings = MongoClientSettings.builder()
        .applyConnectionString(connection)
        .applyToClusterSettings { if (connection.serverSelectionTimeout == null) it.serverSelectionTimeout(5, TimeUnit.SECONDS) }
        .build()

    MongoClients.create(settings).use { client ->
        // 검사가 0건이면 스냅샷 트랜잭션은 서버에 아무 요청도 보내지 않는다 → 접속을 먼저 확인한다.
        client.getDatabase(database).runCommand(Document("ping", 1))

        val report = SnapshotReader.read(client, database) { CheckRunner(checks).run(it) }
        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        println("StayGate consistency checker: ${report.summary()}")
        report.exitCode
    }
} catch (e: Exception) {
    // URI는 자격 증명을 담을 수 있으므로 출력하지 않는다.
    System.err.println("StayGate consistency checker: ERROR ${e.javaClass.simpleName}: ${e.message}")
    2
}

fun main(args: Array<String>) {
    exitProcess(runChecker(resolveUri(args, System.getenv()), registeredChecks))
}
