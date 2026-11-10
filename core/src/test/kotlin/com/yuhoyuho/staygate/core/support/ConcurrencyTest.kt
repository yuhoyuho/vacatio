package com.yuhoyuho.staygate.core.support

import org.junit.jupiter.api.DynamicTest
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 동시성 테스트: 실제 HTTP 포트로 앱 전체(Tomcat → 컨트롤러 → 트랜잭션 → Mongo)를 띄운다 (구현 명세 7.2·7.5).
 * 판정은 응답이 아니라 DB 직접 집계와 독립 검사기로 한다.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["staygate.scheduling.enabled=false", "server.tomcat.threads.max=200"],
)
@Testcontainers(disabledWithoutDocker = true)
@Import(TestContainersConfig::class, Fixtures::class)
annotation class ConcurrencyTest

object Concurrency {

    /**
     * [tasks]개 작업을 [threads]개 스레드로 실행한다. 모든 작업은 시작 게이트(CountDownLatch) 뒤에서 기다렸다가 함께 출발한다.
     * 결과는 작업 순서대로 돌려준다. 하나라도 [timeout] 안에 끝나지 않으면 실패한다.
     */
    fun <T> run(tasks: Int, threads: Int = 64, timeout: Duration = Duration.ofMinutes(2), task: (Int) -> T): List<T> {
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until tasks).map { i -> pool.submit(Callable { start.await(); task(i) }) }
            start.countDown()
            val deadline = System.nanoTime() + timeout.toNanos()
            return futures.map { it.get((deadline - System.nanoTime()).coerceAtLeast(1), TimeUnit.NANOSECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}

/**
 * 동시성 테스트 반복 실행 (구현 명세 7.5). `-Dstaygate.stress.repeat=20`으로 로컬에서 반복해 간헐 실패를 찾는다.
 * 각 반복 전에 [reset]으로 데이터를 비운다 (@BeforeEach는 @TestFactory 하나에 한 번만 돈다).
 */
object Stress {
    val repeat: Int = System.getProperty("staygate.stress.repeat")?.toIntOrNull() ?: 1

    fun repeated(name: String, reset: () -> Unit, body: (round: Int) -> Unit): List<DynamicTest> =
        (1..repeat).map { round -> DynamicTest.dynamicTest("$name [$round/$repeat]") { reset(); body(round) } }
}
