# Phase 4 진행 상황

기준 문서: Notion "Phase 4 구현 명세 · 테스트 규칙", ADR 0013. 상태 값: TODO / DOING / DONE / BLOCKED.

| 단위 | 내용 | 상태 | 커밋 | 검증 |
|---|---|---|---|---|
| ADR | ADR 0013 | DONE | aaa0415 | - |
| Q1 | 도어락 계약 DTO, ResourceType.CREDENTIAL | DONE | 96fb53e | 계약 테스트 5 (실패 먼저), 365 tests skip 0 |
| Q2 | (이월) 전달 기록 실패 시 배치 즉시 반환 | DONE | a4fd51a | 2건 (수정 전 2건 실패 확인) |
| Q3 | Room·RoomNight, 체크인 당일 배정 워커 | DONE | b3b2e73 | 배정 7 + 동시성 2종 × 20회 40/40 + D-7 3, 377 tests |
| Q4 | 권한 발급·회수, 체크인·체크아웃, ASSIGNED 취소 | DONE | 9253fb3 | 6 + 경합 20/20 (양쪽 순서 10/10), 384 tests |
| Q5 | 도어락 시뮬레이터 | DONE | 33962d2 | 시뮬레이터 13 (구현 전 11건 실패) |
| Q6 | 도어락 전달 (워커 재사용) | DONE | 51316bb | CredentialDeliveryTest 3 (v1 지연 → v2 → v1 STALE, 되살아난 권한 0), 398 tests |
| Q7 | 도어락 대사 1분 | DONE | a4e55d6 | DoorlockReconcilerTest 4 (상태 유실·전면 장애→DLQ→수렴·unknown·범위), 402 tests |
| Q8 | 회수 경보 2분·수동 큐 15분 | DONE | c50381b | RevocationMonitorTest 4, 406 tests |
| Q9 | 검사기 DoorlockChecks | DONE | d4aec71 | 검사기 11 (DoorlockChecks 6 + 시뮬레이터 검사 5), CLI external-state 누락 발견·수정, 417 tests |
| Q10 | 지표·Grafana | DONE | 8b25963 | DoorlockMetricsTest 1 + GrafanaPhase4DashboardTest 3 |
| Q11 | 실험 doorlock·doorlock-outage, CI, 리포트 05 | DONE | 83080b3, b550a4a | doorlock 1,000건 PASS · outage 10분 PASS(수렴 73초) · modelb 재확인 PASS |
| Q12 | README, (선택) 422 inbound 기록 | DONE (422는 이월) | f8f62fb | - |
| 마감 | 코드 리뷰·반복 테스트·PR | DONE | 946ac5f (PR #5 머지) | 리뷰 9건 반영, 428 tests |

## 현재 작업
없음 (Phase 4 종료, PR #5 머지)

## 다음 작업
Phase 5 (`docs/phase5-progress/`)
