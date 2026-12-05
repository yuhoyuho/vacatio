# Phase 5 진행 상황

기준 문서: ADR 0014, PLAN 5.6·6절(Phase 5). 상태 값: TODO / DOING / DONE / BLOCKED.

| 단위 | 내용 | 상태 | 커밋 | 검증 |
|---|---|---|---|---|
| ADR | ADR 0014 | DONE | - | - |
| R1 | RateVersion source·pricingRunKey, 버전 추가(동시 충돌 재시도), 운영자 요금 변경 API | DONE | 7425010 | 15 tests, 경합 10/10 |
| R2 | Spring Batch Mongo JobRepository, 멱등 메타데이터 스키마, STARTED 실행 recover | DONE | (R3과 한 커밋: 잡 없이는 설정을 검증할 수 없음) | 아래 R3 |
| R3 | 점유율 가격 공식, dailyPricingJob (reader·processor·writer) | DONE | (다음 커밋) | PricingPolicy 4 + PricingJobTest 7 |
| R4 | 청크 실패 후 재시작 → 버전 중복 0 | DONE | (다음 커밋) | PricingRestartTest 3, 전체 452 skip 0 |
| R5 | 배치 중 예약 500건 → 스냅샷 = 견적 100% | DONE | (다음 커밋) | ×5 통과, 500/500, 검사기 위반 0. 청크 재시도 결함 발견 → 실행기 재시작 (ADR 0014 P-5 개정) |
| R6 | 검사기 PriceSnapshotChecks | DONE | (다음 커밋, R5보다 먼저) | checker 58 |
| R7 | 운영자 실행 API·스케줄, 지표·Grafana, 실험 스크립트, 리포트 06, README | DONE | 604108b, 47f23a5, ea8487f, 6938f6f, (다음 커밋) | pricing ×5·pricing-crash ×4 PASS |
| 마감 | 코드 리뷰·반복 테스트·PR | DONE (PR #6 squash merge 93c643a) | - | 자체 리뷰(recent 정렬·기준가 조회·재시작 조건 확인), 반복: 경합 ×10·배치 중 예약 ×5·실험 ×5/×4, 전체 469 skip 0 → CI 수정 후 470 skip 0 |

## 현재 작업
없음 (Phase 5 종료)

## 다음 작업
Phase 6 (`docs/phase6-progress/`)
