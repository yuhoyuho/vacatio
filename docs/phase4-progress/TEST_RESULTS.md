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
| 2026-11-23 | Q11 | experiment-doorlock.sh doorlock (100건 스모크) | PASS, 안전성 0, 수렴 4초 |
| 2026-11-23 | Q11 | experiment-doorlock.sh doorlock (1,000건) | PASS, 안전성 표본 26/26 0, 5분 내 반영 100% (n=1,487), p95 10초, 수렴 4초 |
| 2026-11-23 | Q11 | experiment-doorlock.sh doorlock-outage (1,000건, 10분) 1차 | FAIL — 검사기 거짓 양성 1표본 (스냅샷 뒤 발급된 권한). 수렴 19초 |
| 2026-11-23 | Q11 | experiment-doorlock.sh doorlock-outage 2차 (검사기 수정 후) | PASS, 안전성 표본 48/48 0, 해제 후 수렴 73초, DLQ 749 → 대사로 수렴 |
| 2026-11-23 | Q11 | experiment-phase2.sh modelb (10 VU 1분, 고친 CLI) | PASS, external-state 포함 12 checks 위반 0 |
| 2026-11-23 | Q11 | 전체 빌드 | 422 tests, skip 0, fail 0 |
| 2026-11-23 | 마감 | 리뷰 수정 후 전체 빌드 | 428 tests, skip 0, fail 0 |
