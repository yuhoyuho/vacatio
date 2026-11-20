# Phase 3 인계 (2026-11-20, 사용량 한도로 중단)

- 브랜치: `phase/3-ops-evidence` (푸시 전). 최신 c3f5781
- 재개: 이 폴더 + `git log --oneline main..HEAD` + `git status`

## 완료
P1~P10, 리포트 01·04, 코드 리뷰(high) important 4 + nit 8 수정(6ff5170), 동시성 6종 20회 반복 240/240,
modelb 50 VU·강한 장애 재실행 통과, 모델 A 회귀(faults 10분·isolation·kill-worker) 통과, normal 50 VU 미달(ADR 0011과 같음)

## 남은 일 (순서대로)
1. README: 초안이 스크래치패드 `README.draft.md`에 있다(사라졌으면 다시 쓴다). {{R01}}·{{R04}}를 리포트 수치로 채워 루트 `README.md`로 커밋
2. ADR 0012 82행 "모델 A 초과 확정 0" → "중앙 승인 모델(A)에서 초과 확정 0"
3. 전체 빌드 `./gradlew cleanTest build --no-build-cache` (마지막 358 tests skip 0)
4. Notion: P10·리뷰 수정·실험 결과 기록, TS(채널 자체 판매 수렴 실패, 빌드 캐시 skip 부활)
5. 사용자 확인 후 push → PR (본문: 구현, 테스트 증거, U0 미달, 한계, perf 커밋 타입은 squash로 정리) → 승인 후 squash 머지
6. 남긴 리뷰 nit: recordAll 실패 시 배치 전체 IN_FLIGHT, 422 거절이 inbound 기록에 안 남음
