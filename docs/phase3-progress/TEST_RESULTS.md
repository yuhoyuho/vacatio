# Phase 3 테스트 결과

실행 환경: Windows 10 + Docker Desktop(WSL2, 논리 코어 12), JDK 21 (scripts/env.sh), Mongo 7.0 Testcontainers.

> 주의: `org.gradle.caching=true`라 Docker 없이 돈 테스트 결과(skip)가 빌드 캐시에서 되살아날 수 있다. 판정용 빌드는 `./gradlew cleanTest build --no-build-cache`로 한다.

| 날짜 | 명령 | 결과 | tests | skip | fail | 비고 |
|---|---|---|---|---|---|---|
| 2026-11-20 | `./gradlew cleanTest build --no-build-cache` (P1) | PASS | 287 | 0 | 0 | 캐시 사용 시 skip 174가 되살아남 |
| 2026-11-20 | `cleanTest build --no-build-cache` (P2+P3) | PASS | 307 | 0 | 0 | 상태 표 테스트 1건 실패 → ADR 0012-13 기록 후 기대 표 갱신 |
| 2026-11-20 | `:core:test --tests '*InboundConcurrencyTest' --tests '*ModelBConcurrencyTest' -Dstaygate.stress.repeat=20` | PASS | 80 | 0 | 0 | 재고 10에 외부 확정 50건 → 매회 CONFIRMED 10 / PENDING_REVIEW 40 |
| 2026-11-20 | D-3·D-6 변이 (`ModelBReceiveTest`) | 의도된 FAIL | 8 | 0 | 4 | 변이를 잡는지 확인 후 원복 |
| 2026-11-20 | `:core:test --tests '*ReviewRaceTest' -Dstaygate.stress.repeat=20` | PASS | 40 | 0 | 0 | 수용 승 11 / 거절 승 9 |
| 2026-11-20 | `cleanTest build --no-build-cache` (P4) | PASS | 316 | 0 | 0 | |
| 2026-11-20 | `cleanTest build --no-build-cache` (P5) | PASS | 321 | 0 | 0 | |
| 2026-11-20 | `:channel-simulator:test` (P6) | PASS | 46 | 0 | 0 | ModelBChannelTest 8 |
| 2026-11-20 | `cleanTest build --no-build-cache` (P6) | PASS | 334 | 0 | 0 | ModelBEndToEndTest 5 (양방향 실제 HTTP) |
| 2026-11-20 | `cleanTest build --no-build-cache` (P7) | PASS | 340 | 0 | 0 | 검사기 초기화 누락·테스트 데이터 오류 수정 |
| 2026-11-20 | `cleanTest build --no-build-cache` (P8) | PASS | 348 | 0 | 0 | |
| 2026-11-20 | `cleanTest build --no-build-cache` (P9, 63a5c53) | FAIL | 352 | 0 | 3 | 대시보드 JSON 누락 상태로 커밋됨 → 0dab937에서 수정 |
| 2026-11-20 | `cleanTest build --no-build-cache` (P9, 0dab937) | PASS | 352 | 0 | 0 | |
