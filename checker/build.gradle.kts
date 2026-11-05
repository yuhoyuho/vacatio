// 독립 정합성 검사기 (PLAN 7절). 앱 코드와 별개로 Mongo를 직접 읽어 불변식을 판정한다.
plugins {
    id("staygate.kotlin-conventions")
    application
}

// ADR 0005: core에 의존하지 않는다. Mongo 드라이버만 쓴다.
dependencies {
    implementation(libs.mongodb.driver.sync)

    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.mongodb)
}

application {
    mainClass = "com.yuhoyuho.staygate.checker.CheckerMainKt"
}
