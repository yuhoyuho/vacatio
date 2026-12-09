# StayGate

여러 OTA 채널에 같은 객실 재고를 팔 때 **재고·예약 상태가 어긋나지 않게 지키는 정합성 엔진**이다. 범위는 예약·재고(Phase 1), 채널 연동(Phase 2), 운영자 처리·채널 선확정 모델(Phase 3, 지원 가능 MVP), 객실 배정·도어락 출입 권한(Phase 4), 요금 버전·점유율 가격 배치(Phase 5)이다.

**상태:** 기획서([`docs/PLAN.md`](docs/PLAN.md) v3.1)의 필수 범위 Phase 0~6을 마쳤다. Phase 6에서는 전파 지연을 EC2 다중 인스턴스에서 다시 재서 미달을 확정했다. 선택 과제인 Phase 7은 착수하지 않았다 ([진행 단계](#진행-단계)).

> 모든 연동 계약은 가상(`contracts` 모듈)이며 실제 업체 API를 재현하지 않는다. 채널 8개와 장애는 `channel-simulator`가, 도어락 게이트웨이와 장애는 `doorlock-simulator`가 흉내 낸다.

## 한눈에: 과제 → 설계 → 결과

숙박 운영 백엔드의 세 가지 정합성 과제를 하나의 시스템으로 재현했다. 결과는 앱 응답이 아니라 Mongo를 직접 읽는 독립 검사기로 판정했고, 장애를 일부러 주입한 실험으로 쟀다.

| 과제 | 설계 | 결과 (근거) |
|---|---|---|
| 하나의 재고를 8개 채널에 팔 때 초과 판매 | **중앙 승인(A):** 여러 날짜 원자적 HOLD + 영속 멱등성 + 버전 기반 상태 전송. **채널 선확정(B):** 막을 수 없으므로 탐지·보류·운영자 처리 | A: **중앙 승인 모델(A)에서 초과 확정 0** (재고 10에 1,000건 동시 ×20, 장애 주입 50 VU 10분, 리포트 01·02). B: 외부 판매 531건 전부 기록, 미탐지 0, 확보 실패 303건 전부 PENDING_REVIEW로 탐지 (리포트 04) |
| 매일 바뀌는 가격과 실시간 예약 | 견적으로만 HOLD, 요금은 추가만 하는 버전, 점유율 가격 Spring Batch(청크 트랜잭션 + 실행 키 고유 인덱스) | 배치·운영자 변경 중 예약 500건 스냅샷 = 사용한 견적 100% (×5), 배치 도중 kill -9 후 재시작 요금 버전 중복 0 (×4) (리포트 06) |
| 예약 상태 = 도어락 출입 권한 | 체크인 당일 배정, 유효기간 있는 권한, 권한별 단조 버전 + 회수 묘비, 1분 대사 | 되살아난 권한 0·이중 배정 0·유효기간 밖 권한 0 (1,000건), 도어락 100% 장애 10분 해제 후 73초에 수렴 (리포트 05) |
| (성능 목표) 정상 50 VU 전파 p95 < 2초 | Outbox → 대상별 전달 작업 → 채널별 워커 | **미달.** 로컬 2초 안 89~93%, EC2 2 vCPU 분리 환경 71~85%(wide 10~12%). 병목은 Mongo CPU. 정합성은 두 환경 모두 유지 (리포트 03, ADR 0016) |

## 무엇을 보장하나

보장 범위는 채널이 예약을 **언제 확정하느냐**에 따라 다르다 (ADR 0002).

| 모델 | 흐름 | 보장 | 근거 |
|---|---|---|---|
| **A. 중앙 승인** | 견적 → HOLD → 만료 전 확정 응답을 받아야 최종 확정 | **중앙 승인 모델(A)에서 초과 확정 0** | 리포트 01·02 |
| **B. 채널 선확정** | 채널이 자기 노출 재고로 먼저 팔고 웹훅으로 알림 → 재고 확보 성공 CONFIRMED / 실패 PENDING_REVIEW | 초과 판매는 막지 못한다. **중앙 재고는 넘치지 않고, 확보하지 못한 외부 판매는 빠짐없이 PENDING_REVIEW로 탐지**되어 운영자가 수용·거절한다 | 리포트 04 |

공통으로 지키는 것:
- 여러 날짜 HOLD·확보는 전부 되거나 전부 안 된다 (한 날짜라도 매진이면 모든 날짜 변화 0)
- 같은 요청·같은 이벤트를 여러 번 받아도 한 번만 반영된다 (영속 멱등 기록, 생성 키, `inbound_events`)
- 늦게 도착한 오래된 상태는 새 상태를 덮지 않는다 (리소스 버전, 외부 예약 버전. 취소 v2 → 생성 v1이면 예약 0)
- 채널 전달은 대상별로 분리되고 상태 기반이라, 한 채널 장애가 다른 채널을 막지 않고 장애가 끝나면 대사가 수렴시킨다
- 판정은 앱 응답이 아니라 **독립 검사기**(`checker`)가 Mongo를 직접 읽어 한다 (초과 확정, 카운터, 원장 재생, 원장 대응, 외부 상태 일관성, 채널 수렴, 객실 배정·권한, 도어락 안전성·수렴, 가격 스냅샷·요금 버전)

객실 배정과 출입 권한 (Phase 4, ADR 0013):

| 성질 | 보장 / 측정 | 근거 |
|---|---|---|
| 같은 객실·같은 날짜 이중 배정 | **0** (RoomNight 고유 인덱스 + 검사기) | 리포트 05 |
| 배정 실패 | 재고 total ≤ 객실 수이면 **0** (체크인 당일 체크인 순 그리디, 미래 선배정 없음). 전제가 깨지면 운영자 큐 | 리포트 05, `RoomAssignmentTest` |
| 되살아난 권한 (회수 v2 뒤 늦게 온 발급 v1) | **0** (권한별 단조 버전 + 도어락 회수 묘비, 재활성화 경로 없음) | 리포트 05, `CredentialDeliveryTest` |
| 유효기간 밖 권한 | **0** (체크인일 15:00 ~ 체크아웃일 11:00) | 리포트 05 |
| 장애 중 반영 (실패 30%·타임아웃 5%) | 측정값: 5분 내 반영 100%, p95 10초 (1,000건, 고정 시드) | 리포트 05 |
| 도어락 100% 장애 10분 → 해제 | 측정값: 최종 정합성 100%까지 73초 (목표 5분) | 리포트 05 |
| 취소 후 회수 확인 | 2분 넘게 미확인이면 경보, 15분 넘으면 운영자 큐 (현장 조치) | `RevocationMonitorTest` |

배정 보장의 전제: 미래 선배정 없음, 같은 타입 객실은 모두 동등, 고장·판매 중지 객실 없음, 숙박 중 객실 이동 없음, 재고 total ≤ 객실 수.

가격과 배치 (Phase 5, ADR 0014):

| 성질 | 보장 / 측정 | 근거 |
|---|---|---|
| 가격 변경 중 예약 스냅샷 | **사용한 견적과 100% 같다** (HOLD는 견적에서만 가격을 가져온다. 요금은 추가만 하는 버전) | 리포트 06: 배치 반복 + 운영자 변경 중 예약 500건 ×5, 검사기 위반 0 |
| 배치 재시작 후 요금 버전 중복 | **0** (청크 쓰기와 읽은 위치가 한 트랜잭션 + 실행 키 고유 인덱스) | 리포트 06: 360항목 배치 도중 kill -9 → 재시작 ×4, 날짜마다 1개 |
| 배치 중 쓰기 충돌 | 실행기가 같은 파라미터로 재시작 (커밋된 위치부터). Batch 청크 재시도는 Mongo에서 쓰지 않는다 | 리포트 06 4절, `PricingRestartTest` |
| 가격 공식 | 기준가(운영자·시드 최고 버전) × 점유율 구간 배수, 100원 단위. 매일 00:10, 운영자 API로도 실행 | `PricingPolicyTest`, `PricingJobTest` |

## 구성

| 모듈 | 역할 | 포트 |
|---|---|---|
| `core` | 견적·예약·재고·Outbox·전달 워커(채널·도어락)·대사·모델 B 수신·리뷰 큐·객실 배정·출입 권한·요금 버전·가격 배치(Spring Batch)·운영자 API | 8080 (로컬 실험은 18080) |
| `channel-simulator` | 가짜 OTA 8개: 수신 계약, 장애 주입, 채널 역할 예약(모델 A HOLD / 모델 B 선확정 웹훅) | 8081 |
| `contracts` | core와 시뮬레이터가 공유하는 가상 연동 계약 (Spring 의존성 없음) | - |
| `checker` | 독립 정합성 검사기 (종료 코드 0 위반 없음 / 1 위반 / 2 판정 불가) | - |
| `doorlock-simulator` | 가짜 도어락 게이트웨이: 권한 버전·회수 묘비, HMAC 검증, 출입 판정, 장애 주입(실패·타임아웃·지연 적용·전면 장애) | 8082 |

스택: Kotlin 2.3 · JDK 21 · Spring Boot 4.1 (MVC) · MongoDB 7.0 단일 노드 replica set · Redis · Spring Batch 6 (Mongo JobRepository) · Micrometer/Prometheus/Grafana · Testcontainers · k6

```text
채널(모델 A) ── HMAC ──▶ /channel-api/{ch}/holds·confirm·cancel ─┐
채널(모델 B) ── HMAC ──▶ /channel-api/{ch}/reservation-events ───┤
공개 API ──────────────▶ /quotes, /reservations/** ──────────────┤
                                                                 ▼
                         Mongo 트랜잭션: 재고 조건부 갱신 + 예약 + 원장 + Outbox
                                                                 │
             디스패처(fan-out) → 대상별 전달 작업 → 채널별 워커(상태 기반 전송, commandId)
                                                                 │
                                          30초 대사(채널 노출 재고 ↔ core) → 다시 열기

체크인 당일 00:05~ 배정 워커 → 예약 ASSIGNED + RoomNight + 권한 v1(Outbox CREDENTIAL) → 도어락 전달 작업 → 도어락
취소·체크아웃 → 권한 v2 REVOKED → 같은 경로      1분 도어락 대사 · 30초 회수 확인 감시(2분 경보 / 15분 운영자 큐)

매일 00:10·운영자 API → dailyPricingJob: inventory_days(점유율) → 목표 가격 → 청크 트랜잭션 안 BATCH 요금 버전 추가 → 다음 견적부터 적용
```

## 실행

전역 `JAVA_HOME`은 바꾸지 않는다. 세션 한정 스크립트로 JDK 21을 쓴다.

```bash
. scripts/env.sh                                   # PowerShell: . .\scripts\env.ps1
docker compose -f infra/docker-compose.yml up -d   # Mongo(rs0)·Redis·Prometheus(9090)·Grafana(3000)
./gradlew build                                    # 전체 빌드 + 테스트 (Docker 필요, skip 0이어야 한다)
./gradlew :core:bootRun                            # core
scripts/check.sh                                   # 독립 검사기
```

실험 (core·시뮬레이터 별도 프로세스 + k6 + 독립 검사기 판정, 결과는 `build/experiments/phase2/<mode>-<시각>/result.json`):

```bash
scripts/experiment-phase2.sh faults        # 모델 A, PLAN 장애 비율
scripts/experiment-phase2.sh modelb        # 모델 B (airbnb·booking), 웹훅 지연·중복·순서 역전·응답 유실
VUS=10 DURATION=1m scripts/experiment-phase2.sh modelb   # CI 축소판
scripts/experiment-doorlock.sh doorlock        # 예약 1,000건 생명주기 + 도어락 실패 30%·타임아웃 5%·지연 적용 5%
scripts/experiment-doorlock.sh doorlock-outage # 도어락 100% 장애 10분 → 해제 후 수렴 (결과 build/experiments/doorlock/)
scripts/experiment-pricing.sh pricing          # 배치 반복 + 운영자 요금 변경 중 예약 500건 → 스냅샷 = 견적
scripts/experiment-pricing.sh pricing-crash    # 배치 도중 kill -9 → 재시작 → 요금 버전 중복 0 (결과 build/experiments/pricing/)
```

전파 지연 다중 인스턴스 재측정 (AWS EC2 4대, ADR 0015): `infra/aws/provision.sh` → `deploy.sh` → `run.sh start <mode>` → `teardown.sh` ([`infra/aws/README.md`](infra/aws/README.md)). 판정은 로컬과 같은 스크립트(`experiment-phase2.sh`, `REMOTE=1`)가 한다.

> 로컬 판정용 빌드는 `./gradlew cleanTest build --no-build-cache`로 한다. 빌드 캐시가 켜져 있어 Docker 없이 돈 결과(skip)가 되살아날 수 있다.

## API 요약

| 구분 | 경로 | 비고 |
|---|---|---|
| 공개 | `POST /quotes`, `POST /reservations/holds`(Idempotency-Key), `POST /reservations/{id}/confirm·cancel`, `GET /reservations/{id}` | 매진 409 `SOLD_OUT`, 쓰기 충돌 재시도 소진 503 `RETRY_LATER` |
| 채널 (모델 A) | `POST /channel-api/{ch}/holds`, `.../reservations/{ext}/confirm·cancel`, `GET .../reservations/{ext}` | HMAC 서명 `X-Channel-Signature`. 모델 B 채널이면 409 `CHANNEL_MODEL_MISMATCH` |
| 채널 (모델 B) | `POST /channel-api/{ch}/reservation-events` | 항상 200 `{result: APPLIED·STALE·DUPLICATE, reservationId, status}` (재고 부족도 200) |
| 운영자 | `GET /admin/review-queue`, `POST /admin/review-queue/{id}/accept·reject·acknowledge` | `X-Admin-Token` (`STAYGATE_ADMIN_TOKEN`) |
| 운영자 | `GET /admin/deliveries?status=FAILED·DLQ`, `POST /admin/deliveries/{id}/retry` | 재처리는 작업을 다시 열기만 한다 (전송은 워커) |
| 운영자 | `GET /admin/reservations/{id}/timeline`, `GET·POST /admin/reconciliation-runs[?target=doorlock]` | 타임라인은 Outbox·원장·전달·받은 이벤트·외부 상태·리뷰 항목을 모은다 |
| 운영자 (프런트) | `POST /admin/reservations/{id}/check-in·check-out` | 체크아웃이 권한을 회수한다. 숙박 중(CHECKED_IN) 취소는 409 |
| 운영자 (가격) | `POST /admin/rate-versions`, `POST·GET /admin/pricing-runs` | 요금 변경은 MANUAL 버전 추가. 배치는 비동기 202, 같은 실행 키(runDate#trigger)는 409 |
| core → 도어락 | `PUT /doorlock/credentials/{credentialId}` | HMAC `X-Doorlock-Signature`, 같거나 낮은 버전은 STALE |

## 증거 (실험 리포트)

| 리포트 | 내용 | 핵심 결과 |
|---|---|---|
| [01 Phase 1 동시성](docs/experiments/01-phase1-concurrency.md) | 재고 10에 1,000건 동시, 겹치는 1~3박, 확정·만료 경합, 같은 키 동시 | 중앙 승인 모델(A)에서 재고 10·1,000건 동시: 안전성 확정 3~7(≤ 10), 전량 판매 매회 정확히 10, 같은 키 50건 예약 1, 검사기 위반 0 (20회 반복) |
| [02 채널 모델 A](docs/experiments/02-channel-model-a.md) | 장애 주입 중 정합성·수렴·채널 격리·프로세스 강제 종료 | faults 50 VU 10분: 중앙 승인 모델(A)에서 초과 확정 0, 수렴 4초, 중복 적용 0 |
| [03 U0 전파 지연 미달](docs/experiments/03-u0-propagation-failure.md) | 정상 50 VU 전파 p95 < 2초 목표 | **미달** (필요 95%): 로컬 단일 PC 2초 안 89~93%, EC2 2 vCPU 분리 환경 71~85%(wide 10~12%). 병목은 Mongo CPU. 정합성은 두 환경 모두 유지 (9절, ADR 0016) |
| [04 채널 모델 B](docs/experiments/04-model-b.md) | 웹훅 지연으로 초과 판매 재현, 탐지·보류·운영자 처리 | 50 VU 3분: 외부 판매 531 = 기록 531, 미탐지 0, 확보 실패 303건 전부 PENDING_REVIEW, 중앙 재고 초과 0, 수렴 26초. 순서 역전 50% 변형에서 예약 부활 0 (7절 정정: external-state는 Phase 4에서 고친 CLI로 재확인) |
| [05 객실 배정·도어락](docs/experiments/05-doorlock.md) | 예약 1,000건 생명주기, 도어락 장애 지속 / 전면 장애 10분 | 안전성(되살아난 권한·배정 충돌·유효기간 밖 권한) 모든 표본 0. 장애 지속 중 5분 내 반영 100%·p95 10초, 전면 장애 해제 후 73초에 수렴 |
| [06 가격·Batch](docs/experiments/06-pricing-batch.md) | 배치 반복 + 운영자 변경 중 예약 500건, 배치 도중 kill -9 재시작 | 500/500 스냅샷 = 사용한 견적 (×5, 예약 뒤 가격이 바뀐 예약 457~500건), kill -9 시점 커밋 150/360 → 재시작 → 날짜마다 BATCH 버전 1개 (×4), 검사기 위반 0 |

실행 중 Grafana 대시보드 화면은 [대시보드 화면](docs/experiments/dashboards.md)에 있다. 2026-12-09에 같은 스크립트를 다시 돌리며 캡처했고, 화면의 수치는 재실행 값이다.

[![Phase 4 도어락 대시보드: 장애 지속 중 5분 내 반영 100%](docs/experiments/img/phase4-doorlock.png)](docs/experiments/dashboards.md)

## 한계 (정직하게)

- **전파 지연:** 정상 50 VU에서 전파 p95 < 2초는 **미달**이다. 로컬 단일 PC에서 2초 안 전파 89~93%, 구성 요소를 EC2 4대(각 2 vCPU)로 나눈 재측정에서 71~85%(wide 10~12%)였다. 재측정의 병목은 Mongo CPU(wide에서 평균 96~98%)다. 개선 후보(Mongo 증설, 채널 일괄 전송, 리소스 단위 전달 상태)는 Phase 7로 둔다 (리포트 03 9절, ADR 0015·0016).
- **모델 B:** 초과 판매 자체는 막지 못한다. 순서 역전 방지는 채널이 외부 예약마다 단조 증가 버전을 준다는 전제 위에 있다. 숙박 내용 변경은 지원하지 않는다 (422).
- **운영자 인증:** 정적 토큰 하나다. 권한 체계는 범위 밖이다.
- **타임라인:** 새 이력 컬렉션 없이 Outbox·받은 이벤트를 모은다. 받은 이벤트는 TTL 7일이 지나면 타임라인에서 빠진다.
- **채널·도어락 시뮬레이터:** 실제 OTA·도어락이 아니다. 상태는 메모리에만 있고, 재시작은 "상태를 잃는" 장애로 쓴다.
- **도어락:** "늦은 명령 거절"은 도어락이 권한별 버전과 회수 묘비를 유지한다는 가상 계약 위에 있다. 상태 유실 뒤 도착한 늦은 명령은 막지 못하고 대사가 다시 회수한다. 장애 중에는 회수가 확인될 때까지 출입할 수 있는 창이 생긴다 (경보·운영자 큐로 관리, 유효기간이 끝나면 도어락이 만료).
- **객실:** 객실 변경·업그레이드, 숙박 중 이동, 조기 체크아웃 정산은 범위 밖이다. 숙박이 시작된 뒤(CHECKED_IN·CHECKED_OUT)의 외부 취소는 외부 상태로만 남는다 (정산·환불은 범위 밖).
- **가격 배치:** 시작 시 중단된 실행 정리는 단일 인스턴스 전제다. 실행 키마다 날짜당 한 번만 가격을 바꾼다. 재시작 위치는 읽은 건수라, 실행 사이에 재고 문서 집합이 바뀌면 일부 날짜가 그 실행에서 빠질 수 있다 (중복은 고유 인덱스가 막는다).
- **범위 밖 (Phase 7, 선택, 미착수):** 채널 어댑터 유형 2(필드·코드 체계 차이 + 호출 제한)·유형 3(변경 피드 폴링 + API 버전), 전파 지연 개선(Outbox Change Streams 전환 포함), EC2 상시 배포, Redis Lua 재고 차감 비교.

## 진행 단계

| Phase | 내용 | 결과 | PR |
|---|---|---|---|
| 0 | 범위 고정·뼈대 (모듈, CI, Mongo 7.0 replica set) | 완료 | [#1](https://github.com/yuhoyuho/vacatio/pull/1) |
| 1 | 예약·재고: 견적, 여러 날짜 원자적 HOLD, 영속 멱등성, 독립 검사기 | 완료 (리포트 01) | [#2](https://github.com/yuhoyuho/vacatio/pull/2) |
| 2 | 채널 연동, 모델 A: Outbox → 대상별 전달, 상태 기반 전송, 대사 | 완료 (리포트 02). 50 VU 전파 p95는 미달 (ADR 0009) | [#3](https://github.com/yuhoyuho/vacatio/pull/3) |
| 3 | 운영과 증거 (지원 가능 MVP): 모델 B 수신·리뷰 큐·운영자 API, 전파 지연 개선 | 완료 (리포트 03·04). 전파 지연 미달 기록 (ADR 0011) | [#4](https://github.com/yuhoyuho/vacatio/pull/4) |
| 4 | 객실 배정·도어락 출입 권한 | 완료 (리포트 05) | [#5](https://github.com/yuhoyuho/vacatio/pull/5) |
| 5 | 요금 버전·점유율 가격 배치 (Spring Batch) | 완료 (리포트 06) | [#6](https://github.com/yuhoyuho/vacatio/pull/6) |
| 6 | 지원 자료 연결: 전파 지연 EC2 재측정, README 요약표 | 완료. 재측정도 미달 → 확정 (리포트 03 9절, ADR 0016) | [#7](https://github.com/yuhoyuho/vacatio/pull/7)·[#8](https://github.com/yuhoyuho/vacatio/pull/8)·[#9](https://github.com/yuhoyuho/vacatio/pull/9) |
| 7 | (선택) 위 "범위 밖" 항목 | 미착수 | - |

Phase별 진행 기록(단위 작업·테스트 결과·이월 항목): [`docs/phase3-progress/`](docs/phase3-progress/) ~ [`docs/phase6-progress/`](docs/phase6-progress/).

## 설계 기록

- 기획 기준: [`docs/PLAN.md`](docs/PLAN.md) (v3.1). 이후 변경은 ADR로만 남긴다.
- ADR: [`docs/adr/`](docs/adr/) — 0001 재고 원천은 Mongo · 0002 채널 확정 모델 A/B · 0003 상태 기반 Outbox 전달 · 0004 시뮬레이터 별도 프로세스 · 0005 검사기 모듈 · 0006 Mongo 7.0 · 0007 Phase 1 세부 · 0008 Phase 2 세부 · 0009·0010·0011 전파 지연 · 0012 Phase 3 모델 B·운영자 API · 0013 Phase 4 객실 배정·도어락 권한 · 0014 Phase 5 요금 버전·가격 배치 · 0015·0016 전파 지연 다중 인스턴스 재측정
