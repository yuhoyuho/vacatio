# 0006. Mongo는 8.x 커널 비호환이 풀릴 때까지 7.0을 쓴다

- 상태: 채택
- 날짜: 2026-11-05
- 관련: PLAN.md 3절 기술 스택(DB), 9절 위험(Mongo replica set 설정), ADR 0001

## 맥락
- Phase 0에서 compose와 Testcontainers 모두 `mongo:8.0.34`로 고정했다.
- PR #1 첫 CI에서 Mongo가 시작 직후 종료했다.
  `MongoDB cannot start: Linux kernel versions 6.19 and newer has a known incompatibility with this version of MongoDB. See SERVER-121912`
- 원인: Mongo 8.0부터 쓰는 TCMalloc이 커널 6.19의 rseq 변경과 충돌한다(SERVER-121912). 그래서 Mongo는 커널 6.19 이상에서 시작을 거부한다.
  - 수정 커널(7.0.14+)을 예외로 두는 처리(SERVER-125742, 8.0.30+·8.3.9+·9.0+)가 있지만, Ubuntu 커널은 버전 문자열이 `7.0.0-xxxx`라서 예외로 인식되지 않는다(SERVER-136848, 2026-11-05 기준 미해결).
- GitHub 호스팅 러너는 ubuntu-24.04(`7.0.0-1017-azure`)와 ubuntu-26.04(`7.0.0-1016-aws`)가 모두 커널 7.0이다. 러너를 바꾸는 것으로는 피할 수 없음을 CI 두 번의 실행으로 확인했다.
- PLAN이 Mongo에 요구하는 것은 단일 노드 replica set의 멀티 도큐먼트 트랜잭션과 readConcern `snapshot` 읽기다. 둘 다 Mongo 4.x부터 지원한다. 8.x 전용 기능에는 의존하지 않는다.

## 결정
- compose와 Testcontainers 모두 `mongo:7.0.45`로 고정한다. 두 곳은 계속 같은 태그를 쓴다.
- CI 러너는 `ubuntu-24.04`로 고정한다(`latest` 금지 원칙). 다만 이 고정이 Mongo 문제를 해결하지는 않는다.

## 대안과 기각 이유
| 대안 | 기각 이유 |
|---|---|
| 러너만 ubuntu-24.04로 고정 | 24.04 러너도 커널 7.0이라 같은 이유로 실패한다(CI에서 확인) |
| 로컬은 8.0, CI만 7.0 | 개발 환경과 검증 환경의 DB 메이저 버전이 달라진다. 동시성 실험 결과의 재현성이 깨진다 |
| 8.x 유지, 시작 차단 우회(`GLIBC_TUNABLES` 등) | 지원되는 우회 방법이 아니다. 차단을 풀어도 할당기 충돌(SIGSEGV) 위험이 그대로 남는다 |
| 8.x 유지, 수정 릴리스 대기 | 수정 시점을 알 수 없다. 그동안 CI가 실패해 Phase 0 완료 기준(CI 통과)을 채울 수 없다 |

## 결과
- 얻는 것: 호스팅 러너와 로컬에서 같은 Mongo로 트랜잭션·스냅샷 검증을 할 수 있다.
- 감수하는 것:
  - 7.0은 2027-08에 지원이 끝난다. 8.0의 성능 개선을 쓰지 못하므로, 성능 실험 수치는 "Mongo 7.0 기준"으로 적는다.
  - 커널 이슈가 풀리면 8.x로 올리는 작업이 따로 필요하다.
- 8.x로 되돌아갈 조건: SERVER-136848이 수정된 8.x 이미지가 나오고, 그 이미지가 CI `infra` 잡과 Testcontainers 테스트를 통과할 때. 이때 새 ADR로 이 결정을 대체한다.
- 검증 방법: CI `build`(Testcontainers 트랜잭션·스냅샷 테스트)와 `infra`(compose 기동, rs0 primary, 검사기 종료 코드 0)가 통과하는지.
