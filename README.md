# StayGate

여러 OTA 채널에 같은 객실 재고를 팔 때 **재고·예약 상태가 어긋나지 않게 지키는 정합성 엔진**이다. 현재 범위는 예약·재고(Phase 1)부터 채널 연동(Phase 2), 운영자 처리·채널 선확정 모델(Phase 3)까지이며, 이것이 지원 가능 MVP다.

> 모든 채널 계약은 가상(`contracts` 모듈)이며 실제 업체 API를 재현하지 않는다. 채널 8개와 장애는 `channel-simulator`가 흉내 낸다.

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
- 판정은 앱 응답이 아니라 **독립 검사기**(`checker`)가 Mongo를 직접 읽어 한다 (초과 확정, 카운터, 원장 재생, 원장 대응, 외부 상태 일관성, 채널 수렴)

## 구성

| 모듈 | 역할 | 포트 |
|---|---|---|
| `core` | 견적·예약·재고·Outbox·채널 전달 워커·대사·모델 B 수신·리뷰 큐·운영자 API | 8080 (로컬 실험은 18080) |
| `channel-simulator` | 가짜 OTA 8개: 수신 계약, 장애 주입, 채널 역할 예약(모델 A HOLD / 모델 B 선확정 웹훅) | 8081 |
| `contracts` | core와 시뮬레이터가 공유하는 가상 연동 계약 (Spring 의존성 없음) | - |
| `checker` | 독립 정합성 검사기 (종료 코드 0 위반 없음 / 1 위반 / 2 판정 불가) | - |
| `doorlock-simulator` | 도어락 게이트웨이 (Phase 4 예정) | 8082 |

스택: Kotlin 2.3 · JDK 21 · Spring Boot 4.1 (MVC) · MongoDB 7.0 단일 노드 replica set · Redis · Micrometer/Prometheus/Grafana · Testcontainers · k6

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
```

> 로컬 판정용 빌드는 `./gradlew cleanTest build --no-build-cache`로 한다. 빌드 캐시가 켜져 있어 Docker 없이 돈 결과(skip)가 되살아날 수 있다.

## API 요약

| 구분 | 경로 | 비고 |
|---|---|---|
| 공개 | `POST /quotes`, `POST /reservations/holds`(Idempotency-Key), `POST /reservations/{id}/confirm·cancel`, `GET /reservations/{id}` | 매진 409 `SOLD_OUT`, 쓰기 충돌 재시도 소진 503 `RETRY_LATER` |
| 채널 (모델 A) | `POST /channel-api/{ch}/holds`, `.../reservations/{ext}/confirm·cancel`, `GET .../reservations/{ext}` | HMAC 서명 `X-Channel-Signature`. 모델 B 채널이면 409 `CHANNEL_MODEL_MISMATCH` |
| 채널 (모델 B) | `POST /channel-api/{ch}/reservation-events` | 항상 200 `{result: APPLIED·STALE·DUPLICATE, reservationId, status}` (재고 부족도 200) |
| 운영자 | `GET /admin/review-queue`, `POST /admin/review-queue/{id}/accept·reject·acknowledge` | `X-Admin-Token` (`STAYGATE_ADMIN_TOKEN`) |
| 운영자 | `GET /admin/deliveries?status=FAILED·DLQ`, `POST /admin/deliveries/{id}/retry` | 재처리는 작업을 다시 열기만 한다 (전송은 워커) |
| 운영자 | `GET /admin/reservations/{id}/timeline`, `GET·POST /admin/reconciliation-runs` | 타임라인은 Outbox·원장·전달·받은 이벤트·외부 상태·리뷰 항목을 모은다 |

## 증거 (실험 리포트)

| 리포트 | 내용 | 핵심 결과 |
|---|---|---|
| [01 Phase 1 동시성](docs/experiments/01-phase1-concurrency.md) | 재고 10에 1,000건 동시, 겹치는 1~3박, 확정·만료 경합, 같은 키 동시 | 중앙 승인 모델(A)에서 재고 10·1,000건 동시: 안전성 확정 3~7(≤ 10), 전량 판매 매회 정확히 10, 같은 키 50건 예약 1, 검사기 위반 0 (20회 반복) |
| [02 채널 모델 A](docs/experiments/02-channel-model-a.md) | 장애 주입 중 정합성·수렴·채널 격리·프로세스 강제 종료 | faults 50 VU 10분: 중앙 승인 모델(A)에서 초과 확정 0, 수렴 4초, 중복 적용 0 |
| [03 U0 전파 지연 미달](docs/experiments/03-u0-propagation-failure.md) | 정상 50 VU 전파 p95 < 2초 목표 | **로컬 단일 PC에서 미달** (2초 안 89~93%, 필요 95%). 다중 인스턴스 재측정 예정 (ADR 0011) |
| [04 채널 모델 B](docs/experiments/04-model-b.md) | 웹훅 지연으로 초과 판매 재현, 탐지·보류·운영자 처리 | 50 VU 3분: 외부 판매 531 = 기록 531, 미탐지 0, 확보 실패 303건 전부 PENDING_REVIEW, 중앙 재고 초과 0, 수렴 26초. 순서 역전 50% 변형에서 예약 부활 0 |

## 한계 (정직하게)

- **전파 지연:** 정상 50 VU에서 전파 p95 < 2초는 로컬 단일 PC에서 **미달**이다 (2초 안 전파 89~93%). core·시뮬레이터·Mongo·k6가 한 PC의 CPU를 나눠 쓴 결과이며, Phase 6 전에 다중 인스턴스에서 다시 잰다 (리포트 03, ADR 0011). 그 전까지 "달성"이라고 쓰지 않는다.
- **모델 B:** 초과 판매 자체는 막지 못한다. 순서 역전 방지는 채널이 외부 예약마다 단조 증가 버전을 준다는 전제 위에 있다. 숙박 내용 변경은 지원하지 않는다 (422).
- **운영자 인증:** 정적 토큰 하나다. 권한 체계는 범위 밖이다.
- **타임라인:** 새 이력 컬렉션 없이 Outbox·받은 이벤트를 모은다. 받은 이벤트는 TTL 7일이 지나면 타임라인에서 빠진다.
- **채널 시뮬레이터:** 실제 OTA가 아니다. 시뮬레이터 상태는 메모리에만 있고, 재시작은 "채널이 상태를 잃는" 장애로 쓴다.
- **범위 밖 (이후 Phase):** 객실 배정·도어락(4), 동적 가격·Batch(5), 채널 어댑터 유형 2·3(7). `ASSIGNED` 예약의 외부 취소는 Phase 4에서 붙인다.

## 설계 기록

- 기획 기준: [`docs/PLAN.md`](docs/PLAN.md) (v3.1). 이후 변경은 ADR로만 남긴다.
- ADR: [`docs/adr/`](docs/adr/) — 0001 재고 원천은 Mongo · 0002 채널 확정 모델 A/B · 0003 상태 기반 Outbox 전달 · 0004 시뮬레이터 별도 프로세스 · 0005 검사기 모듈 · 0006 Mongo 7.0 · 0007 Phase 1 세부 · 0008 Phase 2 세부 · 0009·0010·0011 전파 지연 · 0012 Phase 3 모델 B·운영자 API
