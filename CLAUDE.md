# StayGate

멀티채널 재고·출입권한 정합성 엔진. 기획 기준 문서는 `docs/PLAN.md`(v3.1 확정)이다.

## 스택
Kotlin 2.3.21 · JDK 21 · Spring Boot 4.1.2 (MVC, 동기) · MongoDB 7.0(단일 노드 replica set — 8.x는 커널 7.0 비호환, ADR 0006) · Redis · Gradle 9.8.2(Kotlin DSL) · JUnit5/AssertJ/MockK/Testcontainers

## 모듈
| 모듈 | 역할 | 포트 |
|---|---|---|
| `core` | 예약·재고·가격·객실배정·출입권한 도메인, API, outbox 워커, 대사 | 8080 |
| `channel-simulator` | 가짜 OTA 8개 + 장애 주입 | 8081 |
| `doorlock-simulator` | 가짜 도어락 게이트웨이 + 장애 주입 | 8082 |
| `contracts` | core와 시뮬레이터가 공유하는 가상 연동 계약 (Spring 의존성 없음) | - |
| `checker` | 독립 정합성 검사기 (앱 코드와 별개로 Mongo를 직접 판정) | - |

- 버전: `gradle/libs.versions.toml`이 단일 출처. Boot BOM이 관리하는 라이브러리는 버전을 적지 않는다.
- 공통 빌드 설정: `buildSrc/src/main/kotlin/staygate.*-conventions.gradle.kts`

## 명령
**전역 `JAVA_HOME`은 다른 업무용 JDK 8이다. 절대 바꾸지 않는다.** 명령 전에 세션 한정 스크립트를 적용한다.

```powershell
. .\scripts\env.ps1            # PowerShell: 이 세션만 JDK 21
.\gradlew.bat build            # 전체 빌드 + 테스트
.\gradlew.bat :core:test       # 모듈 단위 테스트
.\gradlew.bat :core:bootRun    # 앱 실행
docker compose -f infra/docker-compose.yml up -d   # Mongo(rs0)·Redis·Prometheus(9090)·Grafana(3000)
.\scripts\check.ps1            # 정합성 검사기 (종료 코드 0 위반 없음 / 1 위반 / 2 실행 오류)
```
Git Bash에서는 `. scripts/env.sh` 후 `./gradlew ...`.

## 규칙
- **기획 변경은 ADR로만 기록한다** (`docs/adr/NNNN-이름.md`). PLAN.md를 다시 반복 수정하지 않는다.
- 보장 범위 표현: "초과 확정 0"은 항상 "중앙 승인 모델(A)에서"라는 조건과 함께 쓴다.
- 브랜치: Phase마다 `phase/N-이름`을 따고 main으로 PR. 머지 전에 코드 리뷰.
- 커밋: Conventional Commits(`feat|fix|test|build|ci|docs|chore`) + 한국어 본문. 커밋 하나 = 작업 단위 하나.
- 테스트 이름은 한국어 백틱 함수명으로 동작을 서술한다.
- 정합성 관련 기능은 테스트(동시성·경합 포함)를 먼저 작성한다.

## Windows 환경 주의
- `.ps1`은 **ASCII 전용** (PowerShell 5.1은 BOM 없는 UTF-8을 시스템 코드페이지로 읽어 한글이 깨진다).
- 새 셸 스크립트를 추가하면 `git update-index --chmod=+x <파일>`로 실행 권한을 기록한다.
- 줄바꿈은 `.gitattributes`가 관리한다 (저장소 LF, Windows 스크립트만 CRLF).

## Boot 4에서 바뀐 위치 (추측하지 말고 jar에서 확인)
- `@AutoConfigureMockMvc` → `org.springframework.boot.webmvc.test.autoconfigure`
- `@AutoConfigureMetrics` → `org.springframework.boot.micrometer.metrics.test.autoconfigure` (테스트에서 Prometheus 엔드포인트를 쓰려면 필요)
- Jackson 3: `tools.jackson.*` / Testcontainers 2.x: `org.testcontainers.mongodb.MongoDBContainer`
- Testcontainers 2.x `MongoDBContainer`는 replica set이 **기본값이 아니다** → 트랜잭션 테스트는 `.withReplicaSet()` 필수. Docker 없는 로컬을 위해 `@Testcontainers(disabledWithoutDocker = true)`
- Mongo 접속 속성은 `spring.mongodb.uri` (`spring.data.mongodb.*`는 폐기). Redis는 여전히 `spring.data.redis.*`

## 작업 기록 (Notion)
모든 구현 과정을 Notion `vacatio` 페이지에 남긴다.
- 커밋 단위 작업마다: Phase 기록 DB의 해당 Phase 페이지 "구현 내용"에 무엇을 / 왜 / 확인 / 이슈 / 커밋
- 문제 해결 직후: 트러블 슈팅 DB에 증상(에러 원문) → 재현 → 가설과 확인 → 원인 → 해결 → 교훈
- Phase 종료 시: 검증 수치·회고, 상태·PR·핵심 수치 속성 갱신
- 저장소 문서(ADR·실험 리포트·README)는 공개 결과물이고 Notion은 과정 기록이다. 중복 대신 링크.
