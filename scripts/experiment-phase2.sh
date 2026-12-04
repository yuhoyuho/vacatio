#!/usr/bin/env bash
# Phase 2 실험 (PLAN 6절, 구현 명세 11절): core·채널 시뮬레이터를 별도 프로세스로 띄우고(ADR 0004) k6 트래픽을 흘린 뒤
# 독립 검사기로 판정한다. 결과는 build/experiments/phase2/<mode>-<시각>/result.json.
#
# 모드
#   normal       장애 없음 → 전파 지연 p95 < 2초 판정
#   faults       PLAN 장애 비율(실패 20%·타임아웃 10%·중복 15%·순서 역전 10%·응답 유실 5%)
#                → 중앙 승인 모델(A)에서 초과 확정 0, 종료 후 2분 내 채널 불일치 0, 트래픽 중 불일치 비율 기록
#   isolation    naver만 100% 타임아웃 → 다른 채널 전파 p95 < 2초 (한 채널 장애가 다른 채널에 영향 없음)
#   kill-worker  트래픽 중 core 프로세스를 강제 종료(kill -9)했다가 재시작 → 유실 0(수렴)·중복 적용 0
#   modelb       airbnb·booking을 모델 B(채널 선확정)로 띄우고 웹훅 지연 3초·중복·순서 역전·응답 유실을 주입 (Phase 3, ADR 0012)
#                → 모든 외부 판매가 core에 도착(외부 상태 수 = 판매 수), 외부 확정인데 예약이 없는 미탐지 0, 웹훅 최종 실패 0,
#                  검사기 위반 0(중앙 재고 초과 0·PENDING_REVIEW 원장 0·외부 상태 일관성), 수렴. 탐지(PENDING_REVIEW) 수·탐지 지연 p95는 기록
#                MODEL_B_CHANNELS(기본 airbnb,booking) MODEL_B_RATIO(기본 0.3) MODELB_FAULTS(웹훅 장애 JSON)
#
# 전제: Mongo(rs0)·Redis가 떠 있다 (docker compose -f infra/docker-compose.yml up -d mongo redis [prometheus])
# 사용법: scripts/experiment-phase2.sh <mode>     환경변수: VUS DURATION CORE_PORT SIM_PORT ROOM_TYPES DAYS TOTAL CONVERGE_LIMIT PROFILE SKIP_BUILD
#   PROFILE=default  객실 타입 5 × 30일 × 재고 10 (Phase 2 기준, 매진이 빨리 온다)
#   PROFILE=wide     객실 타입 20 × 60일 × 재고 20, 확정 후 취소 40% (매진 비율을 낮춘 프로파일, ADR 0009)
#   CORE_ARGS="--staygate.outbox.dispatch-batch-size=300 ..."  core에 넘길 설정 (설정 비교 실험용)
#   CPU_LIMITS=1  단일 PC에서 구성 요소별 CPU 몫을 고정한다 (논리 코어 12개 기준 Mongo 5 · core 3 · 시뮬레이터 2 · k6 1 · OS 1)
#                 MONGO_CPUS·K6_CPUS = Docker 사용량 상한, CORE_AFFINITY·SIM_AFFINITY = Windows 코어 마스크 (16진수)
#                 Docker 쪽은 사용량 할당이라 고정 코어와 겹칠 수 있다 (총량 경쟁만 막는다)
#   REMOTE=1  다중 인스턴스 (ADR 0015): core·시뮬레이터를 다른 호스트에서 SSH로 띄우고 Mongo는 URI로 접속한다. 판정 코드는 같다.
#             필수: CORE_HOST SIM_HOST DATA_HOST(사설 IP), MONGO_URI. 선택: SSH_KEY(~/.ssh/staygate-exp.pem) SSH_USER(ec2-user)
#             jar는 모든 호스트의 같은 경로(이 저장소 위치)에 있어야 한다 (infra/aws/deploy.sh). 호스트별 CPU 사용률(vmstat)을 기록한다
# 주의: 실험 DB의 문서를 모두 지운다 (EXPERIMENT_RESET=0이면 지우지 않음). 로컬 8080은 다른 앱이 쓸 수 있어 core 기본 포트는 18080.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
mode="${1:-faults}"
case "$mode" in normal|faults|isolation|kill-worker|modelb) ;; *) echo "알 수 없는 모드: $mode" >&2; exit 2 ;; esac
# 모델 B 채널은 modelb 모드에서만 둔다. 다른 모드는 Phase 2와 같다 (전부 모델 A)
if [ "$mode" = modelb ]; then model_b="${MODEL_B_CHANNELS:-airbnb,booking}"; else model_b=""; fi

vus="${VUS:-50}"
duration="${DURATION:-10m}"
core_port="${CORE_PORT:-18080}"
sim_port="${SIM_PORT:-8081}"
profile="${PROFILE:-default}"
case "$profile" in
    default) d_rooms=5; d_days=30; d_total=10; d_cancel=0.2 ;;
    wide) d_rooms=20; d_days=60; d_total=20; d_cancel=0.4 ;;
    *) echo "알 수 없는 프로파일: $profile" >&2; exit 2 ;;
esac
room_count="${ROOM_TYPES:-$d_rooms}"
days="${DAYS:-$d_days}"
total="${TOTAL:-$d_total}"
cancel_ratio="${CANCEL_RATIO:-$d_cancel}"
start_date="${START_DATE:-2027-01-04}"
converge_limit="${CONVERGE_LIMIT:-120}"
k6_image="${K6_IMAGE:-grafana/k6:0.54.0}"
if [ "${CPU_LIMITS:-0}" = "1" ]; then
    mongo_cpus="${MONGO_CPUS:-5}"; k6_cpus="${K6_CPUS:-1}"
    core_mask="${CORE_AFFINITY:-0x380}"; sim_mask="${SIM_AFFINITY:-0xC00}" # core = 논리 코어 7~9, 시뮬레이터 = 10~11
else
    mongo_cpus=""; k6_cpus=""; core_mask=""; sim_mask=""
fi

run="$(date +%Y%m%d-%H%M%S)"
out="$root/build/experiments/phase2/$mode-$run"
mkdir -p "$out"
core="http://localhost:$core_port"
# 운영자 API 토큰 (ADR 0012-10). core는 STAYGATE_ADMIN_TOKEN을 읽는다 → 같은 값으로 띄우고 같은 값으로 부른다
admin_token="${STAYGATE_ADMIN_TOKEN:-dev-only-admin-token}"
export STAYGATE_ADMIN_TOKEN="$admin_token"
sim="http://localhost:$sim_port"
compose="docker compose -f $root/infra/docker-compose.yml"
checker="$root/checker/build/install/checker/bin/checker"
remote="${REMOTE:-0}"
if [ "$remote" = 1 ]; then
    : "${CORE_HOST:?REMOTE=1에는 CORE_HOST가 필요합니다}" "${SIM_HOST:?SIM_HOST가 필요합니다}" "${DATA_HOST:?DATA_HOST가 필요합니다}" "${MONGO_URI:?MONGO_URI가 필요합니다}"
    ssh_key="${SSH_KEY:-$HOME/.ssh/staygate-exp.pem}"
    ssh_user="${SSH_USER:-ec2-user}"
    core="http://$CORE_HOST:$core_port"
    sim="http://$SIM_HOST:$sim_port"
    export STAYGATE_MONGO_URI="$MONGO_URI" # 검사기
fi

log() { echo "[$(date +%H:%M:%S)] $*" | tee -a "$out/run.log"; }
fail() { log "FAIL: $*"; exit 1; }
# 원격 호스트에서 명령 실행 (REMOTE=1)
rsh() { local host="$1"; shift; ssh -i "$ssh_key" -o StrictHostKeyChecking=accept-new -o BatchMode=yes -o ConnectTimeout=10 "$ssh_user@$host" "$@"; }
mongo_eval() {
    if [ "$remote" = 1 ]; then docker run --rm --network host mongo:7.0.45 mongosh "$MONGO_URI" --quiet --eval "$1"
    else $compose exec -T mongo mongosh --quiet staygate --eval "$1"; fi
}
# Git Bash(Windows)에서 docker -v에 넘길 경로
hostpath() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else echo "$1"; fi; }

pids_file="$out/pids"
: > "$pids_file"
# 원격 프로세스 "host pid" 목록 (REMOTE=1). 정리할 때 SSH로 끈다
remote_pids="$out/remote-pids"
: > "$remote_pids"
collected=0
# 원격 로그·vmstat을 가져오고 호스트별 vmstat을 멈춘다 (결과 작성 전과 종료 시, 한 번만)
collect_remote() {
    [ "$remote" = 1 ] && [ $collected -eq 0 ] || return 0
    collected=1
    for h in "$DATA_HOST" "$CORE_HOST" "$SIM_HOST"; do rsh "$h" "pkill -f 'vmstat 5' || true" 2>/dev/null || true; done
    pkill -f 'vmstat 5' 2>/dev/null || true
    for role in data core sim; do
        case $role in data) h=$DATA_HOST ;; core) h=$CORE_HOST ;; sim) h=$SIM_HOST ;; esac
        scp -q -i "$ssh_key" -o BatchMode=yes "$ssh_user@$h:staygate-logs/*-$run.log" "$out/" 2>/dev/null || true
    done
}
cleanup() {
    while read -r pid; do kill "$pid" 2>/dev/null || true; done < "$pids_file"
    while read -r host pid; do rsh "$host" "kill $pid" 2>/dev/null || true; done < "$remote_pids"
    collect_remote
    # Mongo CPU 상한은 실험 동안만 건다
    # docker update는 상한을 0(없음)으로 되돌리지 못한다 → Docker VM 코어 수 전체(= 사실상 상한 없음)로 돌린다
    [ -z "$mongo_cpus" ] || docker update --cpus "$(docker info --format "{{.NCPU}}")" "$($compose ps -q mongo)" > /dev/null 2>&1 || true
}
trap cleanup EXIT

# 마스크의 1인 비트 수 = JVM이 볼 프로세서 수
mask_cores() { local m=$(( $1 )) n=0; while [ $m -gt 0 ]; do n=$(( n + (m & 1) )); m=$(( m >> 1 )); done; echo $n; }
jvm_cpu_opts() { [ -z "$1" ] || echo "-XX:ActiveProcessorCount=$(mask_cores "$1")"; }
# Git Bash에서 띄운 프로세스($1 = MSYS pid)를 Windows 코어 마스크($2)에 고정한다
pin() {
    [ -n "$2" ] || return 0
    local winpid
    winpid="$(cat "/proc/$1/winpid" 2>/dev/null)" || fail "Windows pid를 찾지 못했습니다 (pid $1)"
    powershell -NoProfile -Command "(Get-Process -Id $winpid).ProcessorAffinity = $2" || fail "CPU 고정 실패 (pid $winpid, 마스크 $2)"
}

wait_up() {
    for _ in $(seq 1 120); do
        curl -fs "$1" >/dev/null 2>&1 && return 0
        sleep 1
    done
    fail "$2 가 준비되지 않았습니다 ($1)"
}

start_core() {
    if [ "$remote" = 1 ]; then
        # nohup만 백그라운드로 보낸다 (&&로 이은 목록 전체를 &로 보내면 SSH 출력이 java가 끝날 때까지 열려 $(...)가 돌아오지 않는다)
        local pid
        pid="$(rsh "$CORE_HOST" "mkdir -p staygate-logs; STAYGATE_ADMIN_TOKEN='$admin_token' nohup java -jar '$core_jar' --server.port=$core_port \
            --spring.mongodb.uri='$MONGO_URI' --spring.data.redis.host=$DATA_HOST --staygate.channels.base-url=$sim \
            --staygate.reservation.hold-ttl=${HOLD_TTL:-30s} ${model_b:+--staygate.channels.model-b=$model_b} ${CORE_ARGS:-} \
            >> staygate-logs/core-$run.log 2>&1 < /dev/null & echo \$!")"
        echo "$pid" > "$out/core.pid"
        echo "$CORE_HOST $pid" >> "$remote_pids"
        wait_up "$core/actuator/health/readiness" core
        return
    fi
    java $(jvm_cpu_opts "$core_mask") -jar "$core_jar" --server.port="$core_port" \
        --staygate.channels.base-url="$sim" \
        --staygate.reservation.hold-ttl="${HOLD_TTL:-30s}" ${model_b:+--staygate.channels.model-b=$model_b} ${CORE_ARGS:-} \
        >> "$out/core.log" 2>&1 &
    echo $! > "$out/core.pid"
    echo $! >> "$pids_file"
    pin $! "$core_mask"
    wait_up "$core/actuator/health/readiness" core
}

start_sim() {
    if [ "$remote" = 1 ]; then
        local pid
        pid="$(rsh "$SIM_HOST" "mkdir -p staygate-logs; nohup java -jar '$sim_jar' --server.port=$sim_port --channelsim.core.base-url=$core \
            ${model_b:+--channelsim.model-b=$model_b} >> staygate-logs/sim-$run.log 2>&1 < /dev/null & echo \$!")"
        echo "$SIM_HOST $pid" >> "$remote_pids"
        wait_up "$sim/actuator/health/readiness" channel-simulator
        return
    fi
    java $(jvm_cpu_opts "$sim_mask") -jar "$sim_jar" --server.port="$sim_port" --channelsim.core.base-url="$core" \
        ${model_b:+--channelsim.model-b=$model_b} >> "$out/sim.log" 2>&1 &
    echo $! >> "$pids_file"
    pin $! "$sim_mask"
    wait_up "$sim/actuator/health/readiness" channel-simulator
}

# 검사기 출력에서 검사별 위반 수: "check=count ..." (없으면 빈 문자열)
violations_by_check() { grep -o 'VIOLATION \[[a-z-]*\]' "$1" | sort | uniq -c | awk '{printf "%s=%s ", $3, $1}' | tr -d '[]' || true; }

# 검사기 실행. $1 = 출력 파일. 종료 코드를 돌려준다 (0 위반 없음 / 1 위반 / 2 판정 불가)
run_checker() {
    set +e
    STAYGATE_CHANNEL_SIM_URL="$sim" "$checker" > "$1" 2>&1
    local code=$?
    set -e
    return $code
}

# 지연 히스토그램 버킷 (core /actuator/prometheus): 전파 지연과 단계별 지연 (Phase 3 U0)
scrape_buckets() { curl -fs "$core/actuator/prometheus" | grep -E '^staygate_[a-z_]+_seconds_bucket' || true; }

# 두 스크레이프의 차이로 대상별·전체 p95 (초, 버킷 상한). $3 = 지표 이름(기본 전파 지연)
# 결과: "all=0.25(n=..) naver=0.3(n=..) ..." (op 태그가 있으면 "naver/complete=..", 대상 태그가 없으면 all만)
p95_from() {
    awk -v metric="${3:-staygate_delivery_propagation}" '
        function parse(line,   d, le) {
            d = "all"
            if (match(line, /destination="[^"]*"/)) d = substr(line, RSTART + 13, RLENGTH - 14)
            if (match(line, /op="[^"]*"/)) d = d "/" substr(line, RSTART + 4, RLENGTH - 5)
            if (match(line, /step="[^"]*"/)) d = d "/" substr(line, RSTART + 6, RLENGTH - 7)
            match(line, /le="[^"]*"/); le = substr(line, RSTART + 4, RLENGTH - 5)
            return d SUBSEP le SUBSEP $NF
        }
        index($0, metric "_seconds_bucket{") != 1 { next }
        FNR == NR { split(parse($0), p, SUBSEP); before[p[1], p[2]] = p[3]; next }
        {
            split(parse($0), p, SUBSEP); d = p[1]; le = p[2]
            delta = p[3] - before[d, le]
            cnt[d, le] += delta; if (d != "all") cnt["all", le] += delta
            dests[d] = 1; dests["all"] = 1; les[le] = 1
        }
        END {
            n = 0; for (le in les) if (le != "+Inf") { sorted[++n] = le + 0; name[le + 0] = le }
            for (i = 1; i <= n; i++) for (j = i + 1; j <= n; j++) if (sorted[j] < sorted[i]) { t = sorted[i]; sorted[i] = sorted[j]; sorted[j] = t }
            for (d in dests) {
                totalc = cnt[d, "+Inf"]; if (totalc <= 0) continue
                ans = "inf"
                for (i = 1; i <= n; i++) if (cnt[d, name[sorted[i]]] >= 0.95 * totalc) { ans = sorted[i]; break }
                printf "%s=%s(n=%d) ", d, ans, totalc
            }
        }' "$1" "$2"
}

log "모드=$mode 프로파일=$profile VUS=$vus 기간=$duration core=$core sim=$sim 결과=$out"

[ -z "${CI:-}" ] && . "$root/scripts/env.sh" >/dev/null
# SKIP_BUILD=1: 미리 빌드한 jar를 쓴다 (연속 실행 시 Gradle·Kotlin 데몬이 메모리를 잡지 않게)
[ "${SKIP_BUILD:-0}" = "1" ] || "$root/gradlew" -p "$root" -q :core:bootJar :channel-simulator:bootJar :checker:installDist
core_jar="$(ls "$root"/core/build/libs/*.jar | grep -v plain)"
sim_jar="$(ls "$root"/channel-simulator/build/libs/*.jar | grep -v plain)"

if [ "${EXPERIMENT_RESET:-1}" = "1" ]; then
    log "실험 DB 문서 비우기 (인덱스는 유지)"
    mongo_eval 'db.getCollectionNames().filter(c => !c.startsWith("system.")).forEach(c => db[c].deleteMany({}))' > /dev/null
fi

rooms=""
for i in $(seq 1 "$room_count"); do rooms="${rooms:+$rooms,}exp-$run-rt$i"; done
log "재고·요금 시드: 객실 타입 ${room_count}개 × ${days}일 × 재고 $total (${start_date}부터)"
mongo_eval "
  const rooms = '$rooms'.split(',');
  const start = new Date('${start_date}T00:00:00Z');
  const days = [], rates = [];
  for (const rt of rooms) for (let i = 0; i < $days; i++) {
    const date = new Date(start.getTime() + i * 86400000).toISOString().slice(0, 10);
    days.push({ propertyId: 'p1', roomTypeId: rt, date, total: $total, held: 0, confirmed: 0, version: NumberLong('0') });
    rates.push({ roomTypeId: rt, date, price: NumberLong('100000'), version: 1, effectiveFrom: new Date(0) });
  }
  db.inventory_days.insertMany(days); db.rate_versions.insertMany(rates);" > /dev/null

if [ -n "$mongo_cpus" ]; then
    docker update --cpus "$mongo_cpus" "$($compose ps -q mongo)" > /dev/null
    log "CPU 상한: Mongo ${mongo_cpus}코어 · k6 ${k6_cpus}코어 · core 마스크 $core_mask · 시뮬레이터 마스크 $sim_mask"
fi
start_sim
start_core

log "초기 재고 노출: 대사 1회 실행 후 수렴 대기"
curl -fs -X POST -H "X-Admin-Token: $admin_token" "$core/admin/reconciliation-runs" > /dev/null
initial_ok=0
for _ in $(seq 1 60); do
    if run_checker "$out/checker-initial.txt"; then initial_ok=1; break; fi
    sleep 2
done
[ $initial_ok -eq 1 ] || fail "초기 재고가 채널에 수렴하지 않았습니다: $(violations_by_check "$out/checker-initial.txt")"
scrape_buckets > "$out/buckets-before.txt"

case "$mode" in
    faults)
        faults='{"failureRate":0.2,"timeoutRate":0.1,"timeoutDelayMs":3000,"responseLossRate":0.05,"lossDelayMs":3000,"delayedApplyRate":0.1,"applyDelayMs":1500,"duplicateRate":0.15,"replayOldRate":0.1,"confirmResponseLossRate":0.05}'
        curl -fs -X PUT "$sim/admin/faults/*" -H 'Content-Type: application/json' -d "$faults" > /dev/null
        log "장애 주입 (전 채널): $faults" ;;
    isolation)
        curl -fs -X PUT "$sim/admin/faults/naver" -H 'Content-Type: application/json' -d '{"timeoutRate":1.0,"timeoutDelayMs":3000}' > /dev/null
        log "장애 주입: naver 100% 타임아웃" ;;
    modelb)
        # 웹훅 지연 = 노출 재고가 늦게 갱신되는 효과 → 채널이 이미 팔린 재고를 판다 (모델 B 초과 판매 재현)
        mb_default='{"webhookDelayMs":3000,"webhookDuplicateRate":0.1,"webhookReorderRate":0.1,"webhookLossRate":0.05}'
        mb_faults="${MODELB_FAULTS:-$mb_default}"
        for ch in ${model_b//,/ }; do
            curl -fs -X PUT "$sim/admin/faults/$ch" -H 'Content-Type: application/json' -d "$mb_faults" > /dev/null
        done
        log "모델 B 채널 $model_b, 웹훅 장애: $mb_faults" ;;
esac

if [ "$remote" = 1 ]; then
    # 호스트별 CPU 사용률 (5초 간격). 미달일 때 병목 위치를 말하기 위한 기록 (ADR 0015-7)
    for role in data core sim; do
        case $role in data) h=$DATA_HOST ;; core) h=$CORE_HOST ;; sim) h=$SIM_HOST ;; esac
        rsh "$h" "mkdir -p staygate-logs; nohup vmstat 5 > staygate-logs/vmstat-$role-$run.log 2>&1 < /dev/null &" || fail "vmstat 시작 실패 ($role)"
    done
    vmstat 5 > "$out/vmstat-driver-$run.log" 2>&1 &
    echo $! >> "$pids_file"
fi
log "k6 시작 ($k6_image)"
if [ "$remote" = 1 ]; then k6_sim="$sim"; k6_core="$core"; k6_net="--network=host"
else k6_sim="http://host.docker.internal:$sim_port"; k6_core="http://host.docker.internal:$core_port"; k6_net="--add-host=host.docker.internal:host-gateway"; fi
MSYS_NO_PATHCONV=1 docker run --rm ${k6_cpus:+--cpus "$k6_cpus"} $k6_net \
    -v "$(hostpath "$root/scripts/k6"):/scripts:ro" -v "$(hostpath "$out"):/out" \
    -e SIM_URL="$k6_sim" -e CORE_URL="$k6_core" \
    -e ROOM_TYPES="$rooms" -e START_DATE="$start_date" -e DAYS="$days" -e VUS="$vus" -e DURATION="$duration" -e CANCEL_RATIO="$cancel_ratio" \
    -e MODEL_B_CHANNELS="$model_b" -e MODEL_B_RATIO="${MODEL_B_RATIO:-0.3}" \
    "$k6_image" run --quiet /scripts/phase2.js > "$out/k6.log" 2>&1 &
k6_pid=$!
echo $k6_pid >> "$pids_file"

# 트래픽 중 수렴 표본 (기록용 지표: 정상 트래픽 중 불일치 비율). 표본마다 검사기 JVM을 새로 띄워 CPU를 쓰므로
# 판정이 지연 시간인 normal은 30초, 나머지는 5초 간격 (SAMPLE_INTERVAL로 바꿀 수 있음)
sample_interval="${SAMPLE_INTERVAL:-$([ "$mode" = normal ] && echo 30 || echo 5)}"
samples="$out/samples.tsv"
printf 'time\texit\tconvergence_violations\tover_confirm_violations\n' > "$samples"
killed=0
started=$(date +%s)
while kill -0 "$k6_pid" 2>/dev/null; do
    if [ "$mode" = "kill-worker" ] && [ $killed -eq 0 ] && [ $(( $(date +%s) - started )) -ge 30 ]; then
        log "core 강제 종료 (kill -9) → 5초 뒤 재시작"
        if [ "$remote" = 1 ]; then rsh "$CORE_HOST" "kill -9 $(cat "$out/core.pid")" || true
        else kill -9 "$(cat "$out/core.pid")" 2>/dev/null || true; fi
        sleep 5
        start_core
        killed=1
        log "core 재시작 완료"
    fi
    code=0
    run_checker "$out/sample.txt" || code=$?
    conv=$(grep -c 'VIOLATION \[channel-convergence\]' "$out/sample.txt" || true)
    over=$(grep -c 'VIOLATION \[over-confirm\]' "$out/sample.txt" || true)
    printf '%s\t%s\t%s\t%s\n' "$(date +%s)" "$code" "$conv" "$over" >> "$samples"
    for _ in $(seq 1 "$sample_interval"); do kill -0 "$k6_pid" 2>/dev/null || break; sleep 1; done
done
k6_code=0
wait "$k6_pid" || k6_code=$?
log "k6 종료 코드 $k6_code ($(grep 'k6 summary' "$out/k6.log" | tail -1))"

# 모델 B: 채널이 아직 보내지 않은 웹훅(지연·재시도 중)이 다 나갈 때까지 기다린다. 그 전에는 판매 수와 core 기록을 비교할 수 없다
mb_outstanding() { curl -fs "$sim/admin/model-b/stats" | grep -o '"outstanding":[0-9]*' | cut -d: -f2 | awk '{s += $1} END {print s + 0}'; }
if [ -n "$model_b" ]; then
    for _ in $(seq 1 120); do [ "$(mb_outstanding)" = "0" ] && break; sleep 1; done
    log "모델 B 웹훅 대기 남음: $(mb_outstanding)"
fi

curl -fs -X DELETE "$sim/admin/faults" > /dev/null
log "장애 해제 → 수렴 대기 (상한 ${converge_limit}초, 10초 간격 검사)"
# 수렴 = 남은 HOLD 0건(트래픽 종료 뒤 만료로 생기는 재고 변경까지 끝남) + 채널 수렴 검사 통과.
# HOLD가 남아 있으면 곧 만료되어 재고가 또 바뀌므로, 그 전의 통과는 수렴으로 보지 않는다.
converge_start=$(date +%s)
converged=""
while [ $(( $(date +%s) - converge_start )) -le "$converge_limit" ]; do
    holds=$(mongo_eval "print(db.reservations.countDocuments({status: \"HOLD\"}))" | tr -d "[:space:]")
    if [ "$holds" = "0" ] && run_checker "$out/checker-converge.txt"; then converged=$(( $(date +%s) - converge_start )); break; fi
    sleep 10
done

final_code=0
run_checker "$out/checker-final.txt" || final_code=$?
scrape_buckets > "$out/buckets-after.txt"
p95="$(p95_from "$out/buckets-before.txt" "$out/buckets-after.txt")"
# 단계별 p95 (Phase 3 U0): 디스패치 지연 / 작업 대기(디스패치 포함) / 전송 / 완료·실패 기록 / 배치 1회 (전 채널 합산)
stage_p95() { p95_from "$out/buckets-before.txt" "$out/buckets-after.txt" "$1" | tr ' ' '\n' | grep -E '^all=' | tr -d '\n' || true; }
stages="dispatchLag:$(stage_p95 staygate_outbox_dispatch_lag) dispatchRound:$(stage_p95 staygate_outbox_dispatch_round) claimDelay:$(stage_p95 staygate_delivery_claim_delay) claim:$(stage_p95 staygate_delivery_claim) read:$(stage_p95 staygate_delivery_read) send:$(stage_p95 staygate_delivery_send) store:$(stage_p95 staygate_delivery_store) batch:$(stage_p95 staygate_delivery_batch) expiryLag:$(stage_p95 staygate_hold_expiry_lag)"
# 디스패처 1회 안의 단계별 p95와 1회 평균 이벤트 수
dispatch_steps="$(p95_from "$out/buckets-before.txt" "$out/buckets-after.txt" staygate_outbox_dispatch_step | tr ' ' '\n' | grep -E '^all/' | tr '\n' ' ')"
dispatch_avg_events="$(curl -fs "$core/actuator/prometheus" | awk '/^staygate_outbox_dispatch_events_(count|sum)/ { if ($0 ~ /_count/) c = $NF; else s = $NF } END { if (c > 0) printf "%.1f", s / c; else print "n/a" }')"
stats="$(curl -fs "$sim/admin/stats")"
echo "$stats" > "$out/sim-stats.json"
dup_applies=$(echo "$stats" | grep -o '"duplicateApplies":[0-9]*' | awk -F: '{s += $2} END {print s + 0}')
# k6 요약은 표준 출력 줄에서 읽는다 (CI의 k6 컨테이너는 /out에 쓰지 못한다 → 요약 파일이 없을 수 있다)
anomalies=$(grep -m1 'k6 summary' "$out/k6.log" | grep -o '"bookingAnomalies": *[0-9]*' | grep -o '[0-9]*$' || echo "?")

# 모델 B 판정 재료 (ADR 0012): 시뮬레이터가 센 외부 판매 vs core 기록. 탐지 = 확보 실패로 PENDING_REVIEW를 새로 만든 수(누적)
mb_sold=0; mb_failed=0; mb_reordered=0; mb_states=0; mb_undetected=0; mb_confirmed=0; mb_pending=0; mb_cancelled=0; mb_price=0; mb_conflicts=0
mb_detection="n/a"
if [ -n "$model_b" ]; then
    mb_stats="$(curl -fs "$sim/admin/model-b/stats")"
    echo "$mb_stats" > "$out/sim-model-b-stats.json"
    mb_field() { for ch in ${model_b//,/ }; do echo "$mb_stats" | grep -o "\"$ch\":{[^}]*" | grep -o "\"$1\":[0-9]*" | cut -d: -f2; done | awk '{s += $1} END {print s + 0}'; }
    mb_sold=$(mb_field sold); mb_failed=$(mb_field failedWebhooks); mb_reordered=$(mb_field reordered)
    read -r mb_states mb_undetected mb_confirmed mb_pending mb_cancelled mb_price <<< "$(mongo_eval "
      const b = '$model_b'.split(',');
      const r = s => db.reservations.countDocuments({channelModel: 'B', status: s});
      print([
        db.external_reservation_states.countDocuments({channel: {\$in: b}}),
        db.external_reservation_states.countDocuments({channel: {\$in: b}, lastExternalStatus: 'CONFIRMED', reservationId: null}),
        r('CONFIRMED'), r('PENDING_REVIEW'), r('CANCELLED'),
        db.review_items.countDocuments({type: 'PRICE_MISMATCH'}),
      ].join(' '))" | tail -1)"
    mb_conflicts=$(curl -fs "$core/actuator/prometheus" | awk '/^staygate_inbound_events_total\{/ && /result="conflict"/ {s += $NF} END {printf "%d", s}')
    mb_detection="$(p95_from "$out/buckets-before.txt" "$out/buckets-after.txt" staygate_modelb_detection | tr ' ' '\n' | grep -E '^all=' | tr -d '\n' || true)"
fi
sample_count=$(( $(wc -l < "$samples") - 1 ))
mismatch_samples=$(awk -F'\t' 'NR > 1 && $3 > 0' "$samples" | wc -l | tr -d ' ')
over_samples=$(awk -F'\t' 'NR > 1 && $4 > 0' "$samples" | wc -l | tr -d ' ')
curl -fs "$core/actuator/prometheus" > "$out/core-metrics.txt" || true
curl -fs "$sim/actuator/prometheus" > "$out/sim-metrics.txt" || true
# Mongo 명령별 평균·누적 상위 10개 (core 드라이버 지표, 프로세스 시작부터 누적. kill-worker는 재시작 뒤 구간만)
awk '
    /^mongodb_driver_commands_seconds_(count|sum)\{/ && /status="SUCCESS"/ {
        match($0, /collection="[^"]*"/); c = substr($0, RSTART + 12, RLENGTH - 13)
        match($0, /command="[^"]*"/); m = substr($0, RSTART + 9, RLENGTH - 10)
        k = c " " m
        if ($0 ~ /_count\{/) n[k] += $NF; else t[k] += $NF
    }
    END { for (k in n) if (n[k] > 0) printf "%-45s n=%8d avg=%7.1fms total=%8.1fs\n", k, n[k], 1000 * t[k] / n[k], t[k] }
' "$out/core-metrics.txt" | sort -t= -k4 -rn | head -10 > "$out/mongo-commands.txt" || true
prom_buckets="n/a"
if curl -fs "http://localhost:9090/-/ready" >/dev/null 2>&1; then
    prom_buckets=$(curl -fs "http://localhost:9090/api/v1/query?query=count(staygate_delivery_propagation_seconds_bucket)" | grep -o '"[0-9]*"\]' | tr -d '"]' || echo 0)
fi

# 호스트별 CPU (REMOTE=1): vmstat의 사용률(100 - idle) 평균·최대와 steal 평균. 첫 줄(부팅 이후 평균)은 뺀다
host_cpu="n/a"
if [ "$remote" = 1 ]; then
    collect_remote
    host_cpu=""
    for role in data core sim driver; do
        f="$out/vmstat-$role-$run.log"
        [ -f "$f" ] || { host_cpu="$host_cpu $role=missing"; continue; }
        host_cpu="$host_cpu $(awk -v r="$role" '$1 ~ /^[0-9]+$/ { n++; if (n == 1) next; busy = 100 - $15; s += busy; st += $17; if (busy > m) m = busy; c++ }
            END { if (c) printf "%s=avg%.0f%%/max%.0f%%/steal%.1f%%", r, s / c, m, st / c; else printf "%s=n/a", r }' "$f")"
    done
    host_cpu="${host_cpu# }"
fi

cat > "$out/result.json" <<EOF
{
  "mode": "$mode", "vus": $vus, "duration": "$duration", "roomTypes": $room_count, "days": $days, "total": $total,
  "k6ExitCode": $k6_code, "bookingAnomalies": "$anomalies",
  "convergedAfterSeconds": "${converged:-not within ${converge_limit}s}",
  "finalCheckerExitCode": $final_code, "finalViolations": "$(violations_by_check "$out/checker-final.txt")",
  "samplesDuringTraffic": $sample_count, "samplesWithChannelMismatch": $mismatch_samples, "samplesWithOverConfirm": $over_samples,
  "profile": "$profile", "cancelRatio": $cancel_ratio, "coreArgs": "${CORE_ARGS:-}",
  "cpuLimits": "${mongo_cpus:+mongo=$mongo_cpus k6=$k6_cpus core=$core_mask sim=$sim_mask}", "sampleIntervalSeconds": $sample_interval,
  "propagationP95Seconds": "$p95",
  "stageP95Seconds": "$stages",
  "dispatchStepP95Seconds": "$dispatch_steps", "dispatchAvgEventsPerRound": "$dispatch_avg_events",
  "simulatorDuplicateApplies": $dup_applies,
  "modelB": { "channels": "$model_b", "sold": $mb_sold, "externalStates": $mb_states, "undetected": $mb_undetected,
              "detectedConflicts": $mb_conflicts, "confirmed": $mb_confirmed, "pendingReview": $mb_pending, "cancelled": $mb_cancelled,
              "priceMismatchItems": $mb_price, "reorderedSales": $mb_reordered, "failedWebhooks": $mb_failed, "detectionP95Seconds": "$mb_detection" },
  "prometheusPropagationBucketSeries": "$prom_buckets",
  "remote": "$remote", "hostCpu": "$host_cpu"
}
EOF
tee -a "$out/run.log" < "$out/result.json"
log "Mongo 명령 누적 상위 10개 (core)"
tee -a "$out/run.log" < "$out/mongo-commands.txt"

# 판정
[ "$final_code" -eq 0 ] || fail "최종 검사기 위반(또는 판정 불가 $final_code): $(violations_by_check "$out/checker-final.txt")"
[ "$over_samples" -eq 0 ] || fail "트래픽 중 초과 확정 표본 ${over_samples}개"
[ -n "$converged" ] || fail "장애·트래픽 종료 후 ${converge_limit}초 안에 채널 재고가 수렴하지 않았습니다"
[ "$dup_applies" -eq 0 ] || fail "시뮬레이터 중복 적용 ${dup_applies}건"
[ "$k6_code" -eq 0 ] || fail "k6 실패 (이상 신호 또는 실행 오류, 종료 코드 $k6_code)"
case "$mode" in
    modelb)
        # 모델 B는 초과 판매를 막지 못한다. 보장은 "모든 외부 판매를 받아 중앙 재고는 넘치지 않고, 확보 못 한 건은 빠짐없이 PENDING_REVIEW"
        [ "$mb_failed" -eq 0 ] || fail "채널이 끝내 보내지 못한 웹훅 ${mb_failed}건"
        [ "$mb_states" -eq "$mb_sold" ] || fail "외부 판매 ${mb_sold}건 중 core에 기록된 외부 상태 ${mb_states}건 (누락)"
        [ "$mb_undetected" -eq 0 ] || fail "외부 확정인데 예약이 없는 외부 상태 ${mb_undetected}건 (미탐지)"
        [ "$mb_conflicts" -gt 0 ] || log "주의: 이번 실행에서는 확보 실패(초과 판매)가 재현되지 않았다 (탐지 0건)" ;;
    normal)
        echo "$p95" | grep -oE 'all=[0-9.]+' | awk -F= '{exit !($2 < 2)}' || fail "정상 시 전파 p95가 2초 이상: $p95" ;;
    isolation)
        for v in $(echo "$p95" | tr ' ' '\n' | grep -vE '^(all|naver)=' | sed -E 's/^[a-z]+=([0-9.]+|inf).*/\1/'); do
            [ "$v" != "inf" ] && awk -v v="$v" 'BEGIN {exit !(v < 2)}' || fail "naver 장애 중 다른 채널 p95가 2초 이상: $p95"
        done ;;
esac
log "PASS ($mode): 수렴 ${converged}초, p95 $p95"
