#!/usr/bin/env sh
# StayGate 개발용 JDK 21을 "현재 셸 세션에만" 적용한다 (Git Bash / Linux / macOS).
# 전역 JAVA_HOME은 바꾸지 않는다.
#
# 사용법:  . scripts/env.sh
# 다른 JDK 경로를 쓰려면:  STAYGATE_JDK=/path/to/jdk-21 . scripts/env.sh

jdk="${STAYGATE_JDK:-$HOME/.jdks/corretto-21}"

if [ ! -x "$jdk/bin/java" ] && [ ! -x "$jdk/bin/java.exe" ]; then
    echo "JDK 21을 찾을 수 없습니다: $jdk (STAYGATE_JDK로 경로를 지정하세요)" >&2
    return 1 2>/dev/null || exit 1
fi

export JAVA_HOME="$jdk"
export PATH="$jdk/bin:$PATH"
echo "JAVA_HOME (이 세션만) = $JAVA_HOME"
"$jdk/bin/java" -version
