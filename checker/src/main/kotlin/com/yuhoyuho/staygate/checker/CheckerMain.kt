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

/** 기본 불변식 (PLAN 7절, 구현 명세 6절). 실행 시에는 checksFor(env)가 채널 수렴 검사를 더할 수 있다. */
internal val registeredChecks: List<Check> = consistencyChecks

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

        // 검사 대상이 없으면 "위반 없음"이 아니라 판정 불가다. 엉뚱한 DB(주소 불일치)를 보고 0으로 끝나는 일을 막는다.
        if (client.getDatabase(database).getCollection(Schema.INVENTORY_DAYS).countDocuments() == 0L) {
            System.err.println("StayGate consistency checker: ERROR 검사 대상 없음 — ${Schema.INVENTORY_DAYS}가 비어 있습니다 (DB 이름·주소를 확인하세요)")
            return@use 2
        }

        checks.forEach { it.prepare() }
        val report = SnapshotReader.read(client, database) { CheckRunner(checks).run(it) }
        report.violations.forEach { println("VIOLATION [${it.check}] ${it.key}: ${it.detail}") }
        println("StayGate consistency checker: ${report.summary()}")
        report.exitCode
    }
} catch (e: Throwable) {
    // Error(메모리 부족 등)도 판정 불가다. 잡지 않으면 JVM 기본 종료 코드 1이 되어 "위반 있음"과 구분되지 않는다 (EC2 재측정에서 발견)
    // URI는 자격 증명을 담을 수 있으므로 출력하지 않는다.
    System.err.println("StayGate consistency checker: ERROR ${e.javaClass.simpleName}: ${e.message}")
    2
}

fun main(args: Array<String>) {
    exitProcess(runChecker(resolveUri(args, System.getenv()), checksFor(System.getenv())))
}
