// 가짜 OTA 8개. 채널별 지연·실패·중복·순서 역전·응답 유실을 런타임에 주입한다.
plugins {
    id("staygate.spring-app-conventions")
}

dependencies {
    implementation(project(":contracts"))
}
