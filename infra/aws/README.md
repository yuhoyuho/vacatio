# U0 다중 인스턴스 재측정 (ADR 0015)

ADR 0011 결정 4의 재측정 환경이다. Mongo+Redis(data), core, 채널 시뮬레이터(sim), 실험 실행기(driver: k6·검사기)를 각각 EC2 한 대에 둔다.
시드니(ap-southeast-2) 단일 가용 영역에서, 사설 IP로만 통신한다. 판정 코드는 로컬과 같은 `scripts/experiment-phase2.sh`다 (`REMOTE=1`).

> 비용이 생긴다. 측정할 때만 만들고, 끝나면 반드시 `teardown.sh`로 지운다 (stop이 아니라 terminate). 월 예산 알림을 먼저 건다.

## 전제
- AWS CLI 자격 증명(`aws sts get-caller-identity`)과 기본 리전 `ap-southeast-2`
- IAM 권한: `AmazonEC2FullAccess`
- 로컬 빌드 가능 (`. scripts/env.sh`)

## 순서

```bash
infra/aws/provision.sh                      # 키 페어(~/.ssh/staygate-exp.pem)·보안 그룹·인스턴스 4대 → build/aws/hosts.env
infra/aws/deploy.sh                         # 설치 완료 대기 → jar·스크립트·검사기 배포 → driver에서 각 호스트 연결 확인

infra/aws/run.sh start normal PROFILE=default DURATION=2m   # 실험 하나 (driver에서 nohup)
infra/aws/run.sh status                                     # 진행 상황
infra/aws/run.sh fetch                                      # 결과 → build/experiments/phase2-aws/

infra/aws/teardown.sh                       # terminate·삭제 → 남은 리소스 0 확인
```

## 측정 목록 (ADR 0011 결정 4)

| 실험 | 명령 | 판정 |
|---|---|---|
| normal default × 3 | `run.sh start normal PROFILE=default DURATION=2m` | 2초 안 전파 ≥ 95% (p95 < 2초) |
| normal wide × 3 | `run.sh start normal PROFILE=wide DURATION=2m` | 같음 |
| faults 10분 | `run.sh start faults` | 중앙 승인 모델(A)에서 초과 확정 0, 2분 내 수렴, 중복 적용 0 |
| isolation | `run.sh start isolation DURATION=2m` | naver 장애 중 다른 채널 p95 < 2초 |
| kill-worker | `run.sh start kill-worker DURATION=2m` | 유실 0(수렴)·중복 적용 0 |

결과의 `hostCpu`에 호스트별 CPU 사용률(평균·최대·steal)이 남는다. 미달이면 병목 위치를 이 값으로 적는다.

## 보안
- SSH(22)는 provision을 실행한 공인 IP만 허용한다. 그 밖의 포트는 같은 보안 그룹 안에서만 열린다.
- 실험 전용 키는 `~/.ssh/staygate-exp.pem`과 driver에만 있고, teardown이 키 페어와 로컬 파일을 지운다. 저장소에 두지 않는다.
