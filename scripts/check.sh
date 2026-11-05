#!/usr/bin/env sh
# 독립 정합성 검사기 실행 래퍼 (ADR 0005). 종료 코드를 그대로 돌려준다.
#   0 위반 없음 / 1 위반 있음 / 2 실행 오류(접속 실패 등)
# gradlew run을 거치면 비정상 종료가 Gradle 실패(1)로 뭉개지므로, installDist 산출물을 직접 실행한다.
#
# 사용법:  scripts/check.sh [--uri=mongodb://...]   (또는 STAYGATE_MONGO_URI)
set -u

root="$(cd "$(dirname "$0")/.." && pwd)"

# 검사기가 실행되기 전의 실패(JDK 없음, 빌드 실패)는 모두 2(실행 오류)다.
# 1은 "위반 있음"이므로 여기서 절대 1로 끝나면 안 된다.
fail() { echo "StayGate consistency checker: ERROR $1" >&2; exit 2; }

# 로컬 개발 환경이면 세션 한정 JDK 21 적용 (CI는 setup-java가 이미 설정)
if [ -z "${CI:-}" ]; then
    . "$root/scripts/env.sh" >/dev/null || fail "JDK 21 setup failed (scripts/env.sh)"
fi

"$root/gradlew" -p "$root" -q :checker:installDist || fail "build failed (:checker:installDist)"
exec "$root/checker/build/install/checker/bin/checker" "$@"
