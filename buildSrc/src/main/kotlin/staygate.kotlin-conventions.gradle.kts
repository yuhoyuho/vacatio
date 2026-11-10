// 모든 Kotlin 모듈 공통: JDK 21 toolchain, 컴파일 옵션, Spring Boot BOM 기반 버전 정렬, 테스트 도구.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

val libs = the<VersionCatalogsExtension>().named("libs")
fun lib(alias: String) = libs.findLibrary(alias).get()

group = "com.yuhoyuho.staygate"
version = "0.0.1-SNAPSHOT"

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}

dependencies {
    // Spring 의존성이 없는 모듈(contracts, checker)도 같은 BOM으로 버전을 맞춘다.
    "implementation"(platform(lib("spring-boot-dependencies")))

    "testImplementation"(lib("kotlin-test-junit5"))
    "testImplementation"(lib("assertj-core"))
    "testImplementation"(lib("mockk"))
    "testRuntimeOnly"(lib("junit-platform-launcher"))
}

// 컨테이너 이미지 태그의 유일한 출처는 infra/docker-compose.yml이다 (ADR 0006).
// Testcontainers 테스트가 compose와 다른 버전으로 도는 일을 막기 위해 여기서 읽어 넘긴다.
val composeFile: Provider<String> = providers
    .fileContents(rootProject.layout.projectDirectory.file("infra/docker-compose.yml"))
    .asText

fun composeImage(name: String): Provider<String> = composeFile.map { compose ->
    Regex("""^\s*image:\s*($name:\S+)""", RegexOption.MULTILINE).find(compose)?.groupValues?.get(1)
        ?: error("infra/docker-compose.yml에서 $name 이미지 태그를 찾을 수 없습니다")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("staygate.mongo.image", composeImage("mongo").get())
    systemProperty("staygate.redis.image", composeImage("redis").get())
    // 동시성 테스트 반복 횟수: ./gradlew test -Dstaygate.stress.repeat=20 (기본 1, 구현 명세 7.5)
    systemProperty("staygate.stress.repeat", providers.systemProperty("staygate.stress.repeat").orElse("1").get())
}
