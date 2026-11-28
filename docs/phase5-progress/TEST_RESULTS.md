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

