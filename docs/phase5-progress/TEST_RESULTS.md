# Phase 5 테스트 결과

검증 빌드는 `./gradlew cleanTest build --no-build-cache`. Docker가 꺼져 있으면 skip되면서 exit 0 → 매번 skip 수를 집계한다.

| 날짜 | 단위 | 명령 | 결과 |
|---|---|---|---|
| 2026-11-28 | R1 | RateVersionAppendTest·RateAdminTest·QuoteServiceTest | 15 tests, skip 0, fail 0 |
| 2026-11-28 | R1 | 동시 추가 경합 테스트 ×10 (`--rerun`) | 10/10 (첫 반복은 Gradle UP-TO-DATE로 실제 실행 안 됨 → `--rerun`으로 다시) |
| 2026-11-28 | R3 | PricingJobTest 첫 실행 | 7건 중 1건 실패 — `recent()` 쓴 건수 2배 (Batch 6.0.6 Mongo 스텝 실행 중복, 아래 TS) → 수정 후 7/7 |
| 2026-11-28 | R4 | PricingRestartTest | 3/3. 실패 직후 BATCH 버전 정확히 100(청크 2개), 재시작 read 80, 최종 180·중복 0 |
| 2026-11-28 | R2~R4 | 전체 빌드 `cleanTest build --no-build-cache` | 452 tests, skip 0, fail 0 |
| 2026-11-28 | R6 | :checker:test | 58 tests (가격 검사 6 추가), skip 0, fail 0 |
| 2026-11-28 | R5 | PricingDuringBookingTest 1차 (32스레드, 클라이언트 재시도 10) | FAIL — HOLD 503 소진 (날짜 20개에 HOLD 집중. 배치는 inventory_days를 읽기만 하므로 HOLD끼리의 경합으로 판단, 배치를 끈 대조 실험은 하지 않음) → 16스레드·재시도 30 |
| 2026-11-28 | R5 | 2차 | FAIL — 배치 실행 1회 FAILED: 청크 트랜잭션 WriteConflict, Batch 청크 재시도 소진 (아래 TS) |
| 2026-11-28 | R5 | 수정 후 ×5 (`--rerun`) | 5/5. 매회 예약 500/500 스냅샷 = 견적, 예약 뒤 가격이 바뀐 예약 495~497/500, 배치 4~5회, 자동 재시작 1~2회, 검사기 위반 0 |
| 2026-11-28 | R4 | PricingRestartTest (일시적 실패 자동 재시작 추가) | 4/4 |
| 2026-11-28 | R7 | PricingAdminTest·PricingMetricsTest·GrafanaPhase5DashboardTest | 3·2·3 통과 (지표 `_created` 접미사 문제 발견 → `appended`) |
| 2026-11-28 | R7 | experiment-pricing.sh pricing-crash 1차 | FAIL — 스크립트가 복구된 이전 실행(FAILED)을 재시작 결과로 읽음 → 요청 전 최대 실행 id보다 새 실행만 보게 수정 |
| 2026-11-28 | R7 | pricing-crash ×4 | PASS: 커밋 150/360 → 재기동 STARTED 1→0 → 재시작 read 210 → 360·날짜당 1·검사기 위반 0 |
| 2026-11-28 | R7 | pricing 시행착오 | ① `$runs회` bash 변수 이름에 한글 바이트가 붙음 → `${}` ② 이전 실행의 Redis 멱등 캐시 → 실행별 키 + FLUSHALL ③ 결정적 분포로 매진 20 → 재고 120 ④ 자동 재시작 사이 FAILED를 최종으로 읽음 → 2초 뒤 재확인 ⑤ 18080을 다른 로컬 앱(Ock backend)이 사용 → CORE_PORT=18180 ⑥ k6 → 호스트 dial timeout → 연결 실패 재전송 |
| 2026-11-28 | R7 | pricing ×5 (CORE_PORT=18180) | PASS: 500/500, 예약 뒤 가격 변경 457~500, 배치 7~38회, 자동 재시작 0~1, 검사기 위반 0 |
| 2026-11-28 | R7 | PricingJobTest (스케줄 경로 추가) | 8/8 |
| 2026-11-28 | 마감 | 전체 빌드 `cleanTest build --no-build-cache` | 469 tests, skip 0, fail 0 |
| 2026-11-28 | PR #6 CI 1차 | build·infra | FAIL ① PricingDuringBookingTest: 배치 실행 1회가 재시작 3회 모두 WriteConflict로 FAILED ② pricing 실험: k6 요약 파일 permission denied → 확정 0으로 읽음 |
| 2026-11-28 | CI 수정 | 재현 테스트(스냅샷 뒤 커밋 → 청크 안 추가) | 수정 전 WriteConflict로 실패 확인 → 최고 버전을 최신 커밋 값으로 읽게 고친 뒤 통과 |
| 2026-11-28 | CI 수정 | PricingDuringBookingTest ×5 | 5/5, 자동 재시작 매회 0 (수정 전 1~2) |
| 2026-11-28 | CI 수정 | 실험 pricing ×2·pricing-crash ×1·doorlock 축소판(200건) | 모두 PASS. 도어락은 macOS용 date 분기·변수 중괄호 수정 후, 다른 로컬 앱이 8082를 써서 DOORLOCK_PORT=18182 |
| 2026-11-28 | CI 수정 | 전체 빌드 | 470 tests, skip 0, fail 0 |

## 트러블 슈팅
- **Batch 6.0.6 Mongo `JobRepository.getJobExecutions`가 같은 스텝 실행을 두 번 붙임**
  - 증상: 한 건 쓴 실행이 `recent()`에서 writeCount 2로 나옴
  - 확인: 실행별로 스텝 실행을 출력해 보니 `[1:dailyPricingStep:1, 1:dailyPricingStep:1]` (같은 id 두 개)
  - 해결: `PricingRunView.of`에서 id로 중복을 제거. `jobOperator.start`가 돌려주는 실행은 영향 없음
- **Boot `spring.batch.data.mongodb.schema.initialize=true`는 재기동에 실패** (jar 확인, ADR 0014 맥락)
  - `create` 명령을 존재 여부 확인 없이 실행하고, `MongoSequenceIncrementer`는 시퀀스를 upsert하지 않음
  - 해결: 초기화기를 끄고 `CollectionSpec`과 `$setOnInsert`로 멱등 생성. 시퀀스는 잡 시작 전마다 보장 (테스트 기반 클래스가 문서를 지움)
- **시작 시 recover가 Mongo 없는 배선 테스트(ActuatorEndpointsTest)를 깰 위험** → `staygate.mongo.schema-init` 스위치에 묶음
- **Batch 6 청크 재시도가 Mongo 쓰기 충돌에서 항상 소진됨** (R5)
  - 증상: 배치 중 운영자 요금 변경을 섞으면 실행이 FAILED. `FatalStepExecutionException: Unable to process chunk` ← `RetryException: Retry policy for operation 'Retryable write operation' exhausted` ← `WriteConflict (112), TransientTransactionError`
  - 재현: PricingDuringBookingTest (배치 루프 + 50ms마다 MANUAL 추가 + 예약 500건)
  - 가설과 확인: 재시도가 청크를 새 트랜잭션으로 다시 돌린다면 3회 연속 충돌은 드물다. 그런데 매번 소진됐다 → 재시도가 abort된 같은 트랜잭션 안에서 쓰기만 다시 함
  - 해결: 청크 재시도를 제거하고, 일시적 실패로 FAILED면 실행기가 같은 파라미터로 재시작 (ADR 0014 P-5 개정). 결정적 재현 테스트 추가 (armTransient)
  - 교훈: 프레임워크 재시도가 "어느 경계에서" 다시 하는지 확인해야 한다. Mongo 트랜잭션은 오류 하나로 전체가 abort된다
- **청크 트랜잭션 스냅샷으로 최고 버전을 읽어 운영자 변경에 계속 밀림 (CI)**
  - 증상: `가격 배치 일시적 실패 → 재시작 3/3` 뒤 FAILED, `FatalStepExecutionException: Unable to process chunk` ← WriteConflict
  - 원인: 청크 트랜잭션의 스냅샷은 시작 시점이다. 느린 러너에서 청크가 1.5초 걸리는 동안 커밋된 운영자 버전과 같은 번호를 쓴다
  - 확인: 트랜잭션 안에서 먼저 읽고 → 다른 스레드가 커밋 → 트랜잭션 안에서 추가하는 결정적 테스트가 WriteConflict로 실패
  - 해결: 최고 버전은 세션에 묶이지 않는 MongoTemplate으로 읽는다 (ADR 0014 P-2 개정)
  - 교훈: 스냅샷 격리에서 "읽고 +1 해서 쓰기"는 트랜잭션이 길수록 충돌 창이 넓어진다. 번호는 최신 커밋 값으로 정하고, 중복은 인덱스에 맡긴다
- **CI k6 컨테이너가 /out에 못 씀** → 요약은 표준 출력 줄에서 읽음. Phase 4 도어락 CI 결과의 생명주기 수치가 0이던 원인도 같다
- **macOS 로컬에서 기존 실험 스크립트가 바로 끝남**: GNU `date -d` 전용, bash 3.2에서 `$var한글`이 변수 이름으로 읽힘 → BSD 분기·`${}`

