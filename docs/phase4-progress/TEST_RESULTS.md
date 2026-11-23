# Phase 4 테스트 결과

검증 빌드는 `./gradlew cleanTest build --no-build-cache` (Gradle 빌드 캐시가 skip된 테스트 결과를 되살리는 문제, Phase 3 TS).
Docker Desktop이 꺼져 있으면 Testcontainers 테스트가 skip되면서 빌드는 exit 0으로 끝난다 → 매번 skip 수를 집계한다.

| 날짜 | 단위 | 명령 | 결과 |
|---|---|---|---|
| 2026-11-23 | Q1 | 전체 빌드 (첫 실행) | exit 0이지만 skip 233 — Docker 꺼짐. 무효 |
| 2026-11-23 | Q1·Q2 | 전체 빌드 | 365 tests, skip 0, fail 0 |
| 2026-11-23 | Q3 | 전체 빌드 | 377 tests, skip 0, fail 0 |
| 2026-11-23 | Q3 | RoomAssignmentConcurrencyTest ×20 | 40/40 (같은 객실 경합 테스트 첫 버전은 20/20 실패 → 수정) |
| 2026-11-23 | Q4 | 전체 빌드 | 384 tests, skip 0, fail 0 |
| 2026-11-23 | Q4 | AssignCancelRaceTest ×20 | 20/20 (배정 먼저 10 · 취소 먼저 10) |
| 2026-11-23 | Q5 | :doorlock-simulator:build | 13 tests, skip 0 |
| 2026-11-23 | Q6 | 전체 빌드 | 398 tests, skip 0, fail 0 |
| 2026-11-23 | Q7 | 전체 빌드 | 402 tests, skip 0, fail 0 |
| 2026-11-23 | Q8 | 전체 빌드 | 406 tests, skip 0, fail 0 |
| 2026-11-23 | Q9 | 전체 빌드 | 417 tests, skip 0, fail 0 |
| 2026-11-23 | Q10 | 전체 빌드 | 421 tests, skip 0, fail 0 |
