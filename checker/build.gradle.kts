// 독립 정합성 검사기 (PLAN 7절). 앱 코드와 별개로 Mongo를 직접 읽어 불변식을 판정한다.
plugins {
    id("staygate.kotlin-conventions")
    application
}

application {
    mainClass = "com.yuhoyuho.staygate.checker.CheckerMainKt"
}
