#!/usr/bin/env bash
# U0 재측정 배포 (ADR 0015): user-data 설치 완료를 기다린 뒤 jar·스크립트·검사기를 모든 호스트의 같은 경로에 둔다.
# 사용법: infra/aws/deploy.sh   (SKIP_BUILD=1이면 로컬 빌드를 건너뛴다)
. "$(dirname "$0")/common.sh"
load_state

if [ "${SKIP_BUILD:-0}" != "1" ]; then
    [ -z "${CI:-}" ] && . "$aws_root/scripts/env.sh" >/dev/null
    "$aws_root/gradlew" -p "$aws_root" -q :core:bootJar :channel-simulator:bootJar :checker:installDist
fi
core_jar="$(ls "$aws_root"/core/build/libs/*.jar | grep -v plain)"
sim_jar="$(ls "$aws_root"/channel-simulator/build/libs/*.jar | grep -v plain)"

for role in "${roles[@]}"; do
    var="$(echo "$role" | tr a-z A-Z)_PUBLIC"
    host="${!var}"
    log "$role($host): SSH·설치 완료 대기"
    for _ in $(seq 1 90); do
        rsh "$host" 'test -f /var/tmp/staygate-ready' 2>/dev/null && break
        sleep 5
    done
    rsh "$host" 'test -f /var/tmp/staygate-ready' || die "$role 설치가 끝나지 않았습니다 (sudo cat /var/log/cloud-init-output.log 확인)"
done

sync_to() { # $1 = 호스트, 나머지 = 저장소 기준 상대 경로
    local host="$1"; shift
    (cd "$aws_root" && rsync -az --relative -e "ssh ${ssh_opts[*]}" "$@" "$ssh_user@$host:$remote_root/")
}
rel() { echo "${1#"$aws_root"/}"; }

sync_to "$CORE_PUBLIC" "$(rel "$core_jar")"
sync_to "$SIM_PUBLIC" "$(rel "$sim_jar")"
# driver: 실험 스크립트가 core·sim jar 경로를 계산하므로 같은 jar도 둔다. core·sim 제어용 실험 전용 키를 함께 보낸다 (ADR 0015-4)
sync_to "$DRIVER_PUBLIC" "$(rel "$core_jar")" "$(rel "$sim_jar")" scripts checker/build/install infra/docker-compose.yml
scp -q "${ssh_opts[@]}" "$key_file" "$ssh_user@$DRIVER_PUBLIC:.ssh/staygate-exp.pem"
rsh "$DRIVER_PUBLIC" 'chmod 600 ~/.ssh/staygate-exp.pem'

# driver에서 각 호스트로 SSH·포트가 닿는지 확인 (보안 그룹 내부 통신)
rsh "$DRIVER_PUBLIC" "for h in $CORE_PRIVATE $SIM_PRIVATE; do ssh -i ~/.ssh/staygate-exp.pem -o StrictHostKeyChecking=accept-new -o BatchMode=yes ec2-user@\$h 'java -version 2>&1 | head -1' || exit 1; done"
rsh "$DRIVER_PUBLIC" "docker run --rm --network host mongo:7.0.45 mongosh 'mongodb://$DATA_PRIVATE:27017/staygate?directConnection=true' --quiet --eval 'quit(db.hello().isWritablePrimary ? 0 : 1)'" \
    || die "driver에서 Mongo($DATA_PRIVATE) primary에 닿지 않습니다"
rsh "$DRIVER_PUBLIC" "timeout 3 bash -c '</dev/tcp/$DATA_PRIVATE/6379'" || die "driver에서 Redis($DATA_PRIVATE:6379)에 닿지 않습니다"
log "배포 완료. 다음: infra/aws/run.sh start <mode> [VAR=값 ...]"
