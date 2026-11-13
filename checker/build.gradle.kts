// 독립 정합성 검사기 (PLAN 7절). 앱 코드와 별개로 Mongo를 직접 읽어 불변식을 판정한다.
plugins {
    id("staygate.kotlin-conventions")
    application
}

// ADR 0005: core에 의존하지 않는다. Mongo 드라이버만 쓴다.
dependencies {
    implementation(libs.mongodb.driver.sync)
    // 채널 목록(Channels)만 쓴다. contracts는 Spring 의존성이 없어 독립성(ADR 0005)과 충돌하지 않는다 (ADR 0008-10)
    implementation(project(":contracts"))

    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.mongodb)
}

application {
    mainClass = "com.yuhoyuho.staygate.checker.CheckerMainKt"
    // 위반 보고에 한글이 들어간다. Windows 기본 코드페이지(CP949)로 내보내면 Git Bash·CI 로그에서 깨지므로 UTF-8로 고정한다.
    // (PowerShell은 scripts/check.ps1이 콘솔 출력 인코딩을 UTF-8로 맞춘다)
    applicationDefaultJvmArgs = listOf("-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
}
