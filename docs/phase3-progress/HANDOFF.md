# Phase 3 인계

- 브랜치: `phase/3-ops-evidence` (푸시됨), PR https://github.com/yuhoyuho/vacatio/pull/4
- 재개: 이 폴더 + `git log --oneline main..HEAD` + `gh pr checks 4`

## 완료
P1~P11, 코드 리뷰 반영, 전체 빌드 358 skip 0, 동시성 20회 240/240, modelb·모델 A 회귀 실험, README, Notion(Phase 3 페이지·TS 2건)

## 남은 일
1. PR #4 CI 통과 (run 44679015151: build·infra success, Phase 2 faults·Phase 3 modelb 축소 실험 PASS)
2. 사용자 승인 후 squash 머지 (perf 커밋 타입은 squash 메시지에서 feat/fix로)
3. 머지 후 Notion Phase 3 상태 완료·기간·회고, 메모리 갱신
4. Phase 6 전: 다중 인스턴스 전파 지연 재측정 (ADR 0011)
5. 남긴 리뷰 nit: recordAll 실패 시 배치 전체 IN_FLIGHT, 422 거절이 inbound 기록에 없음
