# 0014. Phase 5 구현 세부: 요금은 추가만 하는 버전으로 바꾸고, 점유율 가격 배치는 실행 키 고유 인덱스로 재실행해도 버전을 한 번만 만든다

- 상태: 채택
- 날짜: 2026-11-28
- 관련: PLAN.md 5.6, 6절(Phase 5), 7절, 9절(Spring Batch Mongo JobRepository 리스크) / ADR 0005, 0007

## 맥락
PLAN 5.6은 가격 원칙을 정했다.
- `RateVersion`은 배치가 새 버전을 추가하고, 기존 버전은 고치지 않는다.
- HOLD는 유효한 Quote로만 하고, 예약 `priceSnapshot`은 Quote의 가격으로 고정한다. HOLD 이후의 가격 변경은 기존 예약 금액에 영향을 주지 않는다.

Phase 1은 날짜마다 고정 요금 버전 1개만 만들었다. 이미 있는 것은 다음과 같다.
- 고유 인덱스 `(roomTypeId, date, version)`
- `effectiveFrom <= now`인 버전 중 가장 높은 버전을 고르는 `RateOperations.current()`
- Quote가 날짜별 `rateVersionId`를 기록하는 구조

PLAN 6절의 Phase 5 검증 항목은 두 가지다.
- 가격 배치가 도는 동안 예약 500건을 넣어도, 스냅샷이 사용한 견적의 가격·요금 버전과 100% 같아야 한다.
- 배치가 중간에 실패한 뒤 재시작해도 요금 버전이 중복 생성되면 안 된다(0건).

구현 전에 Boot 4.1.2 / Spring Batch 6.0.6 jar에서 다음을 확인했다.
- `spring-boot-starter-batch-data-mongodb`가 Mongo JobRepository를 자동 설정한다 (`BatchDataMongoAutoConfiguration`).
  - 트랜잭션 관리자는 앱의 `MongoTransactionManager` 빈을 쓴다.
- `spring.batch.data.mongodb.schema.initialize=true`는 `schema-mongodb.jsonl`의 `create`·`insert` 명령을 **존재 여부를 보지 않고** 실행한다.
  - 메타데이터 컬렉션이 이미 있는 DB로 재기동하면 실패한다.
- `MongoSequenceIncrementer`는 `BATCH_SEQUENCES` 문서를 upsert 없이 `$inc`만 한다. 시퀀스 문서가 없으면 잡을 시작할 수 없다.

## 결정
1. **(P-1) `RateVersion`에 `source`(SEED / MANUAL / BATCH), `pricingRunKey`(배치만), `createdAt`을 더한다.**
   - 기존 문서는 `source`가 없으면 SEED로 읽는다.
   - 고유 인덱스 `(roomTypeId, date, version)`은 그대로 둔다.
   - partial 고유 인덱스 `(roomTypeId, date, pricingRunKey)`를 `pricingRunKey`가 있는 문서에만 건다.
     - 한 번의 배치 실행이 한 날짜에 만드는 버전은 최대 1개다. 이것이 재시작 중복 0의 1차 보장이다.
2. **(P-2) 새 버전은 `현재 최고 버전 + 1`, `effectiveFrom = now`로 추가한다.**
   - 같은 날짜에 동시에 추가해서 버전 번호 충돌(DuplicateKey)이 나면, 트랜잭션 밖 추가(운영자 변경)는 최대 5회 다시 계산한다.
   - 배치 청크 안의 추가는 재시도하지 않는다. 트랜잭션 안의 쓰기 오류는 트랜잭션 전체를 abort하므로, 청크 단위 재시도(P-5)에 맡긴다.
   - 미래 `effectiveFrom`은 시드만 쓸 수 있다. 운영자·배치 버전은 즉시 적용이다.
   - **개정(2026-11-28, CI에서 발견):** 최고 버전은 트랜잭션 스냅샷이 아니라 **최신 커밋 값**(세션에 묶이지 않는 읽기)에서 읽는다.
     - 청크 트랜잭션은 시작 시점 스냅샷을 본다. 그 안에서 최고 버전을 읽으면, 청크가 도는 동안 커밋된 운영자 변경과 같은 번호를 써서 WriteConflict가 난다.
     - CI처럼 느린 환경에서는 재시작 3회가 모두 같은 이유로 졌다 (긴 트랜잭션이 잦은 짧은 쓰기에 밀리는 기아 상태).
     - 최신 커밋 값으로 번호를 정하면 충돌 창이 청크 전체에서 삽입 순간으로 줄어든다. 배치 중 예약 통합 테스트의 자동 재시작은 매회 1~2회에서 0회가 됐다.
     - 중복은 여전히 `(roomTypeId, date, version)` 고유 인덱스가 막는다.
3. **(P-3) 가격 공식: 목표 가격 = 기준가 × 점유율 구간 배수. 100원 단위로 반올림(HALF_UP)한다.**
   - 기준가: SEED·MANUAL 버전 중 가장 높은 버전의 가격. 운영자가 정한 값이 기준이고, 배치 버전은 거기서 파생된다.
   - 점유율: `(held + confirmed) / total`. 같은 `InventoryDay`를 읽는다.
   - 구간 배수(설정값): 0% 이상 ×1.00, 50% 이상 ×1.15, 80% 이상 ×1.30
   - 목표 가격이 현재 적용 가격과 같으면 버전을 만들지 않는다. `total = 0`인 날짜는 건너뛴다.
4. **(P-4) 잡 `dailyPricingJob`, 스텝 하나(청크 50)로 만든다.**
   - reader: `inventory_days`를 `date ∈ [runDate, runDate + horizonDays)`로 걸러 `(roomTypeId, date)` 순으로 읽는 커서 reader. 읽은 건수를 실행 컨텍스트에 저장한다.
   - processor: 기준가·현재가를 읽어 결정을 만든다. 바꿀 필요가 없으면 null(필터)이다.
   - writer: 같은 실행 키의 버전이 이미 있으면 건너뛰고, 없으면 P-2로 추가한다.
   - 식별 파라미터는 `runDate`와 `trigger`(기본 `scheduled`)이고, `horizonDays`(기본 30)는 비식별이다. `pricingRunKey = "{runDate}#{trigger}"`다.
     - 매일 스케줄은 `trigger=scheduled` 하나뿐이라 하루 한 번이다.
     - 실험은 trigger를 바꿔 같은 날 여러 번 돌린다.
5. **(P-5) 청크 쓰기와 스텝 메타데이터를 같은 Mongo 트랜잭션으로 묶는다.**
   - 앱의 트랜잭션 관리자를 쓰고, MongoTemplate 쓰기가 청크 트랜잭션에 참여한다.
   - 청크가 커밋되면 그 버전과 읽은 위치가 함께 남는다. 실패한 청크는 둘 다 남지 않는다. 재시작은 커밋된 위치부터 이어 간다.
   - ~~쓰기 충돌·버전 충돌은 청크를 최대 3회 다시 실행한다.~~ → **개정(2026-11-28, R5 실험에서 발견):** Batch 6의 청크 재시도(`faultTolerant().retry`)는 청크를 새 트랜잭션으로 다시 돌리지 않는다. abort된 같은 트랜잭션 안에서 쓰기만 다시 시도해서, Mongo WriteConflict에서는 항상 소진된다 (`Retry policy for operation 'Retryable write operation' exhausted`).
     - 그래서 청크 재시도를 쓰지 않는다.
     - 일시적 실패(TransientTransactionError 라벨, 버전 번호 DuplicateKey)로 실행이 FAILED가 되면 `PricingRunner`가 같은 파라미터로 최대 3회 재시작한다 (50ms × 회차 대기).
     - 재시작은 커밋된 위치부터 새 트랜잭션으로 이어 가는, R4에서 검증한 경로다. 재시작마다 실행 이력이 남는다 (FAILED → COMPLETED).
   - P-1 인덱스는 이 원자성이 깨지는 경우(재시작 위치 오판, 다른 실행의 같은 키)를 막는 마지막 장치다.
6. **(P-6) 메타데이터 스키마는 Boot 초기화기를 끄고(`schema.initialize=false`) 앱이 멱등으로 만든다.**
   - `BATCH_JOB_INSTANCE`, `BATCH_JOB_EXECUTION`, `BATCH_STEP_EXECUTION`, `BATCH_SEQUENCES`는 `CollectionSpec`으로 만든다.
   - 시퀀스 3개는 `$setOnInsert`로 넣는다. 테스트 기반 클래스가 문서를 지워도 다음 실행 전에 다시 보장한다.
   - 앱 시작 시 잡 실행(`spring.batch.job.enabled`)은 끈다.
7. **(P-7) 실행 경로는 세 가지다.**
   - 스케줄: 매일 00:10 숙소 시간대 기준, `runDate = 오늘`
   - 운영자 API: `POST /admin/pricing-runs` (비동기, 202 + executionId), `GET /admin/pricing-runs`
   - 운영자 요금 변경: `POST /admin/rate-versions` (MANUAL 버전 추가)
   - 같은 파라미터가 COMPLETED면 409 `PRICING_RUN_ALREADY_COMPLETED`, 실행 중이면 409 `PRICING_RUN_IN_PROGRESS`다.
   - FAILED면 같은 파라미터로 시작할 때 재시작된다.
8. **(P-8) 앱 시작 시 STARTED로 남은 가격 실행을 `recover`(FAILED 처리)한다.**
   - 프로세스가 강제 종료되면 실행이 STARTED로 남아 재시작을 막는다.
   - 단일 인스턴스 전제(PLAN Phase 0 범위)에서 시작 직후에 STARTED인 실행은 돌고 있을 수 없다.
   - 다중 인스턴스로 가면 이 결정을 다시 본다.
9. **(P-9) 장애 주입은 설정값이다.**
   - `staygate.pricing.fault.fail-after-items`: N건을 쓴 뒤 한 번 실패한다. 기본 0이면 끈다.
   - `staygate.pricing.item-delay`: 실험에서 배치를 길게 만들어 예약 부하와 겹치게 한다. 기본 0이다.
10. **(P-10) 검사기 `PriceSnapshotChecks`를 더한다.**
    - `price-snapshot`: Quote가 있는 예약은 스냅샷의 날짜별 가격·rateVersionId·합계가 Quote와 같아야 한다.
    - `rate-version-ref`: 스냅샷이 가리키는 요금 버전이 존재하고 같은 객실 타입·날짜·가격이어야 한다. 모델 B 예약을 포함한다.
    - `rate-version-unique`: `(roomTypeId, date, version)`과 `(roomTypeId, date, pricingRunKey)` 중복이 0이어야 한다. 인덱스와 별개로 문서를 직접 센다.
    - 판정 기준은 "현재 DB 가격"이 아니라 견적이다 (PLAN 6절).

## 대안과 기각 이유
| 대안 | 기각 이유 |
|---|---|
| 버전 번호를 결정적으로 정함 (예: 실행 키 → 버전) | 운영자 변경과 배치가 같은 날짜에 섞이면 번호 체계가 둘로 갈린다. "가장 높은 버전 = 현재"라는 Phase 1 규칙을 유지할 수 없다. |
| 기존 버전의 가격을 갱신 | PLAN 5.6(추가만)을 어긴다. 견적이 가리키는 버전의 가격이 바뀌어 스냅샷 대조가 불가능해진다. |
| Boot `schema.initialize=true` 사용 | jar 확인 결과 존재 여부를 보지 않고 `create`를 실행해 재기동에 실패한다. |
| Batch 청크 재시도(`faultTolerant().retry`)로 쓰기 충돌 처리 | Batch 6은 abort된 같은 Mongo 트랜잭션 안에서 다시 써서 항상 실패한다 (개정 P-5). |
| 청크 트랜잭션 없이 실행 키 인덱스로만 멱등 처리 | 중복은 막지만, 재시작 위치가 커밋된 쓰기와 어긋날 수 있다. 원자성과 인덱스를 함께 두면 둘 중 하나가 깨져도 결과가 같다. |
| 기준가를 시드(버전 1)로 고정 | 운영자가 바꾼 가격을 다음 배치가 무시한다. |
| Spring Batch 대신 `@Scheduled` 루프 | PLAN이 Spring Batch 잡과 재시작 검증을 요구한다. 재시작 위치·실행 이력을 직접 만들어야 한다. |

## 결과
- 얻는 것:
  - 가격 변경이 견적·예약에 소급되지 않는다. 스냅샷은 항상 버전 id로 추적된다.
  - 배치 재시작(청크 실패·프로세스 강제 종료)에서 요금 버전 중복 0을 트랜잭션과 고유 인덱스 두 겹으로 보장한다.
- 감수하는 것:
  - 실행 키가 같으면 하루 한 번만 가격을 바꾼다. 하루 안에 다시 맞추려면 운영자가 trigger를 바꿔 실행한다.
  - 커서 reader의 재시작 위치는 건수 기반이다. 실행 사이에 `inventory_days` 문서 집합이 바뀌면 위치가 어긋날 수 있다. 이때도 중복은 P-1이 막지만, 일부 날짜가 그 실행에서 빠질 수 있다. 재고 문서는 시드 뒤 추가·삭제가 없어서 현재 범위에서는 일어나지 않는다.
  - P-8은 단일 인스턴스 전제에 기댄다.
- 검증 방법: 리포트 06에 다음을 적는다.
  - 배치 중 예약 500건의 스냅샷 일치율. 검사기 `price-snapshot`·`rate-version-ref` 위반 0.
  - 청크 실패 재시작과 프로세스 강제 종료 재시작에서 `rate-version-unique` 위반 0, 그리고 재시작 후 생성 버전 수가 실패 없는 실행과 같은지.
