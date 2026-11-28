# Phase 5 테스트 결과

검증 빌드는 `./gradlew cleanTest build --no-build-cache`. Docker가 꺼져 있으면 skip되면서 exit 0 → 매번 skip 수를 집계한다.

| 날짜 | 단위 | 명령 | 결과 |
|---|---|---|---|
| 2026-11-28 | R1 | RateVersionAppendTest·RateAdminTest·QuoteServiceTest | 15 tests, skip 0, fail 0 |
| 2026-11-28 | R1 | 동시 추가 경합 테스트 ×10 (`--rerun`) | 10/10 (첫 반복은 Gradle UP-TO-DATE로 실제 실행 안 됨 → `--rerun`으로 다시) |
| 2026-11-28 | R3 | PricingJobTest 첫 실행 | 7건 중 1건 실패 — `recent()` 쓴 건수 2배 (Batch 6.0.6 Mongo 스텝 실행 중복, 아래 TS) → 수정 후 7/7 |
| 2026-11-28 | R4 | PricingRestartTest | 3/3. 실패 직후 BATCH 버전 정확히 100(청크 2개), 재시작 read 80, 최종 180·중복 0 |
| 2026-11-28 | R2~R4 | 전체 빌드 `cleanTest build --no-build-cache` | 452 tests, skip 0, fail 0 |

## 트러블 슈팅
- **Batch 6.0.6 Mongo `JobRepository.getJobExecutions`가 같은 스텝 실행을 두 번 붙임**
  - 증상: 한 건 쓴 실행이 `recent()`에서 writeCount 2로 나옴
  - 확인: 실행별로 스텝 실행을 출력해 보니 `[1:dailyPricingStep:1, 1:dailyPricingStep:1]` (같은 id 두 개)
  - 해결: `PricingRunView.of`에서 id로 중복을 제거. `jobOperator.start`가 돌려주는 실행은 영향 없음
- **Boot `spring.batch.data.mongodb.schema.initialize=true`는 재기동에 실패** (jar 확인, ADR 0014 맥락)
  - `create` 명령을 존재 여부 확인 없이 실행하고, `MongoSequenceIncrementer`는 시퀀스를 upsert하지 않음
  - 해결: 초기화기를 끄고 `CollectionSpec`과 `$setOnInsert`로 멱등 생성. 시퀀스는 잡 시작 전마다 보장 (테스트 기반 클래스가 문서를 지움)
- **시작 시 recover가 Mongo 없는 배선 테스트(ActuatorEndpointsTest)를 깰 위험** → `staygate.mongo.schema-init` 스위치에 묶음
