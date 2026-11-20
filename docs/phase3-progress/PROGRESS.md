# Phase 3 진행 상황

기준 문서: Notion "Phase 3 구현 명세 · 테스트 규칙", ADR 0012. 상태 값: TODO / DOING / DONE / BLOCKED.

| 단위 | 내용 | 상태 | 커밋 | 검증 |
|---|---|---|---|---|
| U0 | 전파 p95 (로컬 미달 기록) | DONE | eb4fbb2, 13b5f02 | 리포트 03, ADR 0011 |
| ADR | ADR 0012 | DONE | a6a34b7 | - |
| P1 | 계약 DTO, 채널 모델 설정 | DONE | ca042ce | build 287 tests, skip 0 |
| P2 | 외부 상태·인바운드 이벤트·순서 역전 | DONE | 0eb52be (P3와 한 커밋) | 테스트 10, 동시성 20회 |
| P3 | 모델 B 수신 (SECURE / PENDING_REVIEW) | DONE | 0eb52be | 테스트 10, 20회 반복, D-3·D-6 변이 확인 |
| P4 | 리뷰 큐 수용·거절·acknowledge | DONE | 1a9dbb0 | 테스트 9 (실패 먼저), 경합 20회 |
| P5 | 가격 불일치 | DONE | b21932b | 테스트 5 (실패 4 먼저) |
| P6 | 시뮬레이터 모델 B 채널 + E2E | DONE | 3ac9619 | 시뮬레이터 8 + E2E 5 |
| P7 | 검사기 확장 | DONE | b3338d7 | 검사기 6 (실패 4 먼저) |
| P8 | 운영자 API·인증·재처리·타임라인 | DONE | dd90159 | 8 (실패 7 먼저) |
| P9 | 지표·Grafana | DONE | 63a5c53, 0dab937 | 지표 1 + 대시보드 3 |
| P10 | modelb 실험·CI·리포트 04 | DONE | b710682, 5641d37, c3f5781 | 50 VU·강한 장애 통과 |
| P11 | 리포트 01·README | DONE | c3f5781, 60abb79 | |
| 마감 | 코드 리뷰·반복 테스트·PR | DOING | 6ff5170 | PR #4 생성, CI·사용자 승인·squash 머지 남음 |

## 현재 작업
P10 modelb 실험

## 다음 작업
P11 리포트 01·README, 마감
