#!/usr/bin/env bash
# Phase 4 도어락 실험 (PLAN 6절 Phase 4, 구현 명세 11절, ADR 0013): core·채널 시뮬레이터·도어락 시뮬레이터를 별도 프로세스로 띄우고
# 예약 1,000건의 전체 생명주기(k6 scripts/k6/doorlock.js)를 흘린 뒤 독립 검사기로 판정한다.
# 결과는 build/experiments/doorlock/<mode>-<시각>/result.json. 공통 규칙(포트·토큰·검사기·결과 디렉터리)은 experiment-phase2.sh와 같다.
#
# 모드
#   doorlock         도어락 실패 30% + 타임아웃 5% + 지연 적용(늦게 도착한 오래된 명령) 5%를 계속 주입
#                    → 안전성(되살아난 권한·배정 충돌·유효기간 밖 권한 0)은 모든 표본에서 판정,
#                      진행성(5분 내 반영 비율·반영 지연 p50/p95/max·미처리 수·회수 확인 지연)은 장애 지속 구간에서 측정·기록
#   doorlock-outage  트래픽 중 OUTAGE_AFTER초에 도어락 100% 장애(명령·조회 503)를 OUTAGE초 동안 → 해제 → 재시도·대사로 수렴한 시간 (목표 5분)
#
# 진행성은 보장이 아니라 측정값이다 (PLAN 6절). 스크립트는 안전성 위반·수렴 실패·생명주기 오류에서만 실패한다.
# 전제: Mongo(rs0)·Redis가 떠 있다 (docker compose -f infra/docker-compose.yml up -d mongo redis)
# 환경변수: RESERVATIONS(1000) VUS(20) ROOM_TYPES(5) ROOMS_PER_TYPE(220) FAULT_SEED(42) FAULT_TAIL(300) OUTAGE_AFTER(60) OUTAGE(600)
#           CONVERGE_LIMIT(900) SAMPLE_INTERVAL(10) CORE_PORT(18080) SIM_PORT(8081) DOORLOCK_PORT(8082) SKIP_BUILD CORE_ARGS
# 주의: 실험 DB의 문서를 모두 지운다. 로컬 8080은 다른 앱이 쓸 수 있어 core 기본 포트는 18080. 시각은 실제 시계다 (ADR 0013-14).
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
mode="${1:-doorlock}"
case "$mode" in doorlock|doorlock-outage) ;; *) echo "알 수 없는 모드: $mode" >&2; exit 2 ;; esac

reservations="${RESERVATIONS:-1000}"
vus="${VUS:-20}"
room_types="${ROOM_TYPES:-5}"
rooms_per_type="${ROOMS_PER_TYPE:-220}"
fault_seed="${FAULT_SEED:-42}"
fault_tail="${FAULT_TAIL:-300}"
outage_after="${OUTAGE_AFTER:-60}"
outage="${OUTAGE:-600}"
converge_limit="${CONVERGE_LIMIT:-900}"
sample_interval="${SAMPLE_INTERVAL:-10}"
core_port="${CORE_PORT:-18080}"
sim_port="${SIM_PORT:-8081}"
doorlock_port="${DOORLOCK_PORT:-8082}"
k6_image="${K6_IMAGE:-grafana/k6:0.54.0}"
# 숙소 시간대(Asia/Seoul, UTC+9 고정) 오늘. Git Bash에 시간대 DB가 없을 수 있어 UTC에 9시간을 더한다
# GNU date(-d, Linux·Git Bash)와 BSD date(-v, macOS) 모두 지원
if date -u -d '+9 hours' +%F >/dev/null 2>&1; then today="$(date -u -d '+9 hours' +%F)"; else today="$(date -u -v+9H +%F)"; fi

run="$(date +%Y%m%d-%H%M%S)"
out="$root/build/experiments/doorlock/$mode-$run"
mkdir -p "$out"
core="http://localhost:$core_port"
sim="http://localhost:$sim_port"
doorlock="http://localhost:$doorlock_port"
admin_token="${STAYGATE_ADMIN_TOKEN:-dev-only-admin-token}"
export STAYGATE_ADMIN_TOKEN="$admin_token"
compose="docker compose -f $root/infra/docker-compose.yml"
checker="$root/checker/build/install/checker/bin/checker"

log() { echo "[$(date +%H:%M:%S)] $*" | tee -a "$out/run.log"; }
fail() { log "FAIL: $*"; exit 1; }
mongo_eval() { $compose exec -T mongo mongosh --quiet staygate --eval "$1"; }
hostpath() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else echo "$1"; fi; }

pids_file="$out/pids"
: > "$pids_file"
cleanup() { while read -r pid; do kill "$pid" 2>/dev/null || true; done < "$pids_file"; }
trap cleanup EXIT

wait_up() {
    for _ in $(seq 1 120); do
        curl -fs "$1" >/dev/null 2>&1 && return 0
        sleep 1
    done
    fail "$2 가 준비되지 않았습니다 ($1)"
}

# 검사기: Mongo 검사(배정·권한 포함) + 도어락 안전성·수렴. 0 위반 없음 / 1 위반 / 2 판정 불가
run_checker() {
    set +e
    STAYGATE_DOORLOCK_SIM_URL="$doorlock" "$checker" > "$1" 2>&1
    local code=$?
    set -e
    return $code
}
violations_by_check() { grep -o 'VIOLATION \[[a-z-]*\]' "$1" | sort | uniq -c | awk '{printf "%s=%s ", $3, $1}' | tr -d '[]' || true; }
# 안전성 위반 = 수렴 검사(doorlock-convergence)를 뺀 모든 위반. 수렴은 장애 중에는 기록만 한다
safety_violations() { grep 'VIOLATION \[' "$1" | grep -vc 'VIOLATION \[doorlock-convergence\]' || true; }
convergence_violations() { grep -c 'VIOLATION \[doorlock-convergence\]' "$1" || true; }

doorlock_faults() { curl -fs -X PUT "$doorlock/admin/faults" -H 'Content-Type: application/json' -d "$1" > /dev/null; }
metric_sum() { curl -fs "$core/actuator/prometheus" | awk -v m="$1" -v f="$2" 'index($0, m "{") == 1 && index($0, f) {s += $NF} END {printf "%d", s}'; }
scrape_buckets() { curl -fs "$core/actuator/prometheus" | grep -E '^staygate_(delivery_propagation|doorlock_revoke_confirmation|doorlock_issue_confirmation)_seconds_bucket' || true; }

# 두 스크레이프 차이로 분위수(버킷 상한, 초). $3 = 지표, $4 = 라벨 필터, $5 = 분위수. "inf"는 최대 경계 초과
quantile_from() {
    awk -v metric="$3" -v filter="$4" -v q="$5" '
        index($0, metric "_seconds_bucket{") != 1 || (filter != "" && index($0, filter) == 0) { next }
        { match($0, /le="[^"]*"/); le = substr($0, RSTART + 4, RLENGTH - 5) }
        FNR == NR { before[le] += $NF; next }
        { cnt[le] += $NF; les[le] = 1 }
        END {
            for (le in cnt) cnt[le] -= before[le]
            total = cnt["+Inf"]; if (total <= 0) { print "n/a"; exit }
            n = 0; for (le in les) if (le != "+Inf") { s[++n] = le + 0; name[le + 0] = le }
            for (i = 1; i <= n; i++) for (j = i + 1; j <= n; j++) if (s[j] < s[i]) { t = s[i]; s[i] = s[j]; s[j] = t }
            for (i = 1; i <= n; i++) if (cnt[name[s[i]]] >= q * total) { printf "%s", s[i]; exit }
            print "inf"
        }' "$1" "$2"
}
# 경계(초) 이하 비율과 표본 수
within_from() {
    awk -v metric="$3" -v filter="$4" -v bound="$5" '
        index($0, metric "_seconds_bucket{") != 1 || (filter != "" && index($0, filter) == 0) { next }
        { match($0, /le="[^"]*"/); le = substr($0, RSTART + 4, RLENGTH - 5) }
        FNR == NR { before[le] += $NF; next }
        { cnt[le] += $NF }
        END {
            total = cnt["+Inf"] - before["+Inf"]; within = cnt[bound] - before[bound]
            if (total <= 0) print "n/a 0"; else printf "%.4f %d\n", within / total, total
        }' "$1" "$2"
}

log "모드=$mode 예약=$reservations VUS=$vus 객실 타입 $room_types × 객실 $rooms_per_type 오늘(KST)=$today 결과=$out"

[ -z "${CI:-}" ] && . "$root/scripts/env.sh" >/dev/null
[ "${SKIP_BUILD:-0}" = "1" ] || "$root/gradlew" -p "$root" -q :core:bootJar :channel-simulator:bootJar :doorlock-simulator:bootJar :checker:installDist
core_jar="$(ls "$root"/core/build/libs/*.jar | grep -v plain)"
sim_jar="$(ls "$root"/channel-simulator/build/libs/*.jar | grep -v plain)"
doorlock_jar="$(ls "$root"/doorlock-simulator/build/libs/*.jar | grep -v plain)"

log "실험 DB 문서 비우기 (인덱스는 유지)"
mongo_eval 'db.getCollectionNames().filter(c => !c.startsWith("system.")).forEach(c => db[c].deleteMany({}))' > /dev/null

types=""
for i in $(seq 1 "$room_types"); do types="${types:+$types,}dl-$run-rt$i"; done
log "재고·요금·객실 시드: 객실 타입 $room_types × 4일($today~) × 재고 $rooms_per_type = 객실 $rooms_per_type (배정 보장 전제 total ≤ 객실 수)"
mongo_eval "
  const types = '$types'.split(',');
  const start = new Date('${today}T00:00:00Z');
  const days = [], rates = [], rooms = [];
  for (const rt of types) {
    for (let i = 0; i < 4; i++) {
      const date = new Date(start.getTime() + i * 86400000).toISOString().slice(0, 10);
      days.push({ propertyId: 'p1', roomTypeId: rt, date, total: $rooms_per_type, held: 0, confirmed: 0, version: NumberLong('0') });
      rates.push({ roomTypeId: rt, date, price: NumberLong('100000'), version: 1, effectiveFrom: new Date(0) });
    }
    for (let n = 1; n <= $rooms_per_type; n++) {
      const roomId = rt + '-' + String(n).padStart(3, '0');
      rooms.push({ _id: roomId, propertyId: 'p1', roomTypeId: rt, doorlockDeviceId: 'dl-' + roomId });
    }
  }
  db.inventory_days.insertMany(days); db.rate_versions.insertMany(rates); db.rooms.insertMany(rooms);" > /dev/null

java -jar "$sim_jar" --server.port="$sim_port" --channelsim.core.base-url="$core" >> "$out/sim.log" 2>&1 &
echo $! >> "$pids_file"
java -jar "$doorlock_jar" --server.port="$doorlock_port" >> "$out/doorlock.log" 2>&1 &
echo $! >> "$pids_file"
wait_up "$sim/actuator/health/readiness" channel-simulator
wait_up "$doorlock/actuator/health/readiness" doorlock-simulator
# 배정 워커 2초 (기본 10초): 1,000건 생명주기를 실험 시간 안에 돌리기 위해서만 줄인다. 도어락 대사 1분·회수 감시 30초는 기본값
java -jar "$core_jar" --server.port="$core_port" --staygate.channels.base-url="$sim" --staygate.doorlock.base-url="$doorlock" \
    --staygate.rooms.assign-interval=2s ${CORE_ARGS:-} >> "$out/core.log" 2>&1 &
echo $! >> "$pids_file"
wait_up "$core/actuator/health/readiness" core

curl -fs -X PUT "$doorlock/admin/faults/seed" -H 'Content-Type: application/json' -d "{\"seed\":$fault_seed}" > /dev/null
case "$mode" in
    doorlock)
        faults='{"failureRate":0.3,"timeoutRate":0.05,"timeoutDelayMs":3000,"delayedApplyRate":0.05,"applyDelayMs":5000}'
        doorlock_faults "$faults"
        log "도어락 장애 주입 (고정 시드 $fault_seed): $faults" ;;
    doorlock-outage)
        log "도어락 전면 장애: 트래픽 시작 ${outage_after}초 뒤부터 ${outage}초 동안" ;;
esac
scrape_buckets > "$out/buckets-before.txt"

log "k6 시작 ($k6_image): 예약 ${reservations}건 생명주기"
MSYS_NO_PATHCONV=1 docker run --rm --add-host=host.docker.internal:host-gateway \
    -v "$(hostpath "$root/scripts/k6"):/scripts:ro" -v "$(hostpath "$out"):/out" \
    -e CORE_URL="http://host.docker.internal:$core_port" -e ROOM_TYPES="$types" -e TODAY="$today" -e ADMIN_TOKEN="$admin_token" \
    -e RESERVATIONS="$reservations" -e VUS="$vus" \
    "$k6_image" run --quiet /scripts/doorlock.js > "$out/k6.log" 2>&1 &
k6_pid=$!
echo $k6_pid >> "$pids_file"

# 트래픽(·장애) 중 표본: 안전성 위반은 항상 0이어야 한다. 수렴 위반·미확인 회수는 기록만
samples="$out/samples.tsv"
printf 'time\tviolations\tsafety_violations\tconvergence_violations\tunconfirmed_over_2m\tdoorlock_pending\n' > "$samples"
sample() {
    run_checker "$out/sample.txt" || true
    local over2 pending safety
    over2=$(metric_sum staygate_doorlock_revoke_unconfirmed 'age="over_2m"')
    pending=$(metric_sum staygate_delivery_pending 'destination="doorlock"')
    safety=$(safety_violations "$out/sample.txt")
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$(date +%s)" "$(grep -c VIOLATION "$out/sample.txt" || true)" "$safety" \
        "$(convergence_violations "$out/sample.txt")" "$over2" "$pending" >> "$samples"
    [ "$safety" -eq 0 ] || cp "$out/sample.txt" "$out/safety-violation-$(date +%s).txt"
}
started=$(date +%s)
outage_on=0; outage_released=""
outage_tick() {
    [ "$mode" = doorlock-outage ] || return 0
    local elapsed=$(( $(date +%s) - started ))
    if [ $outage_on -eq 0 ] && [ -z "$outage_released" ] && [ $elapsed -ge "$outage_after" ]; then
        doorlock_faults '{"outage":true}'; outage_on=1; log "도어락 전면 장애 시작"
    elif [ $outage_on -eq 1 ] && [ $elapsed -ge $(( outage_after + outage )) ]; then
        curl -fs -X DELETE "$doorlock/admin/faults" > /dev/null; outage_on=0; outage_released=$(date +%s); log "도어락 전면 장애 해제"
    fi
}
while kill -0 "$k6_pid" 2>/dev/null; do
    outage_tick
    sample
    for _ in $(seq 1 "$sample_interval"); do kill -0 "$k6_pid" 2>/dev/null || break; sleep 1; done
done
k6_code=0
wait "$k6_pid" || k6_code=$?
log "k6 종료 코드 $k6_code ($(grep 'k6 summary' "$out/k6.log" | tail -1))"

if [ "$mode" = doorlock-outage ]; then
    # 트래픽이 먼저 끝나도 장애 구간(OUTAGE초)은 채운다
    while [ -z "$outage_released" ]; do outage_tick; sample; sleep "$sample_interval"; done
    fault_window_end=$outage_released
else
    # 장애를 유지한 채 남은 작업이 재시도로 반영되기를 기다린다 (상한 FAULT_TAIL초). 이 구간까지가 "장애 지속 중" 측정이다
    tail_start=$(date +%s)
    while [ $(( $(date +%s) - tail_start )) -lt "$fault_tail" ]; do
        sample
        [ "$(metric_sum staygate_delivery_pending 'destination="doorlock"')" = "0" ] && break
        sleep "$sample_interval"
    done
    fault_window_end=$(date +%s)
fi
scrape_buckets > "$out/buckets-fault.txt"
unprocessed_pending=$(metric_sum staygate_delivery_pending 'destination="doorlock"')
unprocessed_dlq=$(metric_sum staygate_delivery_dlq 'destination="doorlock"')

curl -fs -X DELETE "$doorlock/admin/faults" > /dev/null
log "장애 해제 → 수렴 대기 (상한 ${converge_limit}초, ${sample_interval}초 간격: 검사기 전체 통과 = 도어락 상태 = core 기대 상태)"
converge_start=$fault_window_end
converged=""
while [ $(( $(date +%s) - converge_start )) -le "$converge_limit" ]; do
    if run_checker "$out/checker-converge.txt"; then converged=$(( $(date +%s) - converge_start )); break; fi
    sleep "$sample_interval"
done

final_code=0
run_checker "$out/checker-final.txt" || final_code=$?
scrape_buckets > "$out/buckets-after.txt"

dl='destination="doorlock"'
read -r within5 propagation_n <<< "$(within_from "$out/buckets-before.txt" "$out/buckets-fault.txt" staygate_delivery_propagation "$dl" 300.0)"
p50=$(quantile_from "$out/buckets-before.txt" "$out/buckets-fault.txt" staygate_delivery_propagation "$dl" 0.5)
p95=$(quantile_from "$out/buckets-before.txt" "$out/buckets-fault.txt" staygate_delivery_propagation "$dl" 0.95)
pmax=$(quantile_from "$out/buckets-before.txt" "$out/buckets-fault.txt" staygate_delivery_propagation "$dl" 1.0)
revoke_p50=$(quantile_from "$out/buckets-before.txt" "$out/buckets-after.txt" staygate_doorlock_revoke_confirmation "" 0.5)
revoke_p95=$(quantile_from "$out/buckets-before.txt" "$out/buckets-after.txt" staygate_doorlock_revoke_confirmation "" 0.95)
revoke_max=$(quantile_from "$out/buckets-before.txt" "$out/buckets-after.txt" staygate_doorlock_revoke_confirmation "" 1.0)
read -r revoke_within2 revoke_n <<< "$(within_from "$out/buckets-before.txt" "$out/buckets-after.txt" staygate_doorlock_revoke_confirmation "" 120.0)"
max_over2=$(awk -F'\t' 'NR > 1 && $5 > m {m = $5} END {print m + 0}' "$samples")
sample_count=$(( $(wc -l < "$samples") - 1 ))
safety_samples=$(awk -F'\t' 'NR > 1 && $3 > 0' "$samples" | wc -l | tr -d ' ')
read -r queued queued_open assign_failed rooms_assigned credentials_total active_now <<< "$(mongo_eval "
  print([
    db.review_items.countDocuments({type: 'DOORLOCK_REVOKE_UNCONFIRMED'}),
    db.review_items.countDocuments({type: 'DOORLOCK_REVOKE_UNCONFIRMED', status: 'OPEN'}),
    db.review_items.countDocuments({type: 'ROOM_ASSIGNMENT_FAILED'}),
    db.reservations.countDocuments({assignedAt: {\$exists: true}}),
    db.credentials.countDocuments({}),
    db.credentials.countDocuments({desiredState: 'ACTIVE'}),
  ].join(' '))" | tail -1)"
doorlock_stats="$(curl -fs "$doorlock/admin/stats")"
echo "$doorlock_stats" > "$out/doorlock-stats.json"
resurrections=$(echo "$doorlock_stats" | grep -o '"resurrections":[0-9]*' | cut -d: -f2)
dup_applies=$(echo "$doorlock_stats" | grep -o '"duplicateApplies":[0-9]*' | cut -d: -f2)
# k6 요약은 표준 출력의 "k6 summary" 줄에서 읽는다. CI(Linux)의 k6 컨테이너는 마운트한 /out에 쓸 권한이 없어 요약 파일이 생기지 않는다
# (permission denied → 예전에는 모든 값을 0으로 읽었다). 요약 줄이 없으면 판정 불가로 실패한다
grep -q 'k6 summary' "$out/k6.log" || fail "k6 요약 줄이 없습니다 ($out/k6.log)"
k6_field() { grep -m1 'k6 summary' "$out/k6.log" | grep -o "\"$1\": *[0-9]*" | grep -o '[0-9]*$'; }
curl -fs "$core/actuator/prometheus" > "$out/core-metrics.txt" || true

cat > "$out/result.json" <<EOF
{
  "mode": "$mode", "reservations": $reservations, "vus": $vus, "roomTypes": $room_types, "roomsPerType": $rooms_per_type, "today": "$today",
  "faultSeed": $fault_seed, "outageSeconds": $([ "$mode" = doorlock-outage ] && echo "$outage" || echo 0),
  "k6ExitCode": $k6_code,
  "lifecycle": { "cancelAfterAssign": $(k6_field cancelAfterAssign), "checkInOut": $(k6_field checkInOut), "keepAssigned": $(k6_field keepAssigned),
                 "cancelBeforeAssign": $(k6_field cancelBeforeAssign), "soldOut": $(k6_field soldOut),
                 "assignTimeouts": $(k6_field assignTimeouts), "lifecycleErrors": $(k6_field lifecycleErrors) },
  "assigned": $rooms_assigned, "credentials": $credentials_total, "activeCredentialsAtEnd": $active_now, "roomAssignmentFailures": $assign_failed,
  "safety": { "samples": $sample_count, "samplesWithSafetyViolation": $safety_samples, "resurrections": ${resurrections:-0},
              "doorlockDuplicateApplies": ${dup_applies:-0}, "finalCheckerExitCode": $final_code,
              "finalViolations": "$(violations_by_check "$out/checker-final.txt")" },
  "progressDuringFaults": { "propagationSamples": $propagation_n, "within5MinRatio": "$within5",
                            "p50Seconds": "$p50", "p95Seconds": "$p95", "maxBucketSeconds": "$pmax",
                            "unprocessedPendingAtWindowEnd": $unprocessed_pending, "unprocessedDlqAtWindowEnd": $unprocessed_dlq },
  "revocation": { "confirmations": $revoke_n, "within2MinRatio": "$revoke_within2", "p50Seconds": "$revoke_p50", "p95Seconds": "$revoke_p95",
                  "maxBucketSeconds": "$revoke_max", "maxUnconfirmedOver2m": $max_over2, "manualQueueItems": $queued, "manualQueueOpenAtEnd": $queued_open },
  "convergedAfterSeconds": "${converged:-not within ${converge_limit}s}", "convergenceTargetSeconds": 300
}
EOF
tee -a "$out/run.log" < "$out/result.json"

# 판정: 안전성은 모든 실행에서 0, 최종 수렴은 필수. 진행성 수치는 기록 (목표 대비는 리포트에 적는다)
[ "$safety_samples" -eq 0 ] || fail "트래픽·장애 중 안전성 위반 표본 ${safety_samples}개 (safety-violation-*.txt)"
[ "${resurrections:-0}" -eq 0 ] || fail "되살아난 권한 ${resurrections}건"
[ "${dup_applies:-0}" -eq 0 ] || fail "도어락 중복 적용 ${dup_applies}건"
[ "$final_code" -eq 0 ] || fail "최종 검사기 위반(또는 판정 불가 $final_code): $(violations_by_check "$out/checker-final.txt")"
[ -n "$converged" ] || fail "장애 해제 후 ${converge_limit}초 안에 도어락이 수렴하지 않았습니다"
[ "$(k6_field assignTimeouts)" -eq 0 ] || fail "배정 대기 시간 초과 $(k6_field assignTimeouts)건"
[ "$(k6_field lifecycleErrors)" -eq 0 ] || fail "생명주기 오류 $(k6_field lifecycleErrors)건"
[ "$k6_code" -eq 0 ] || fail "k6 실행 실패 (종료 코드 $k6_code)"
log "PASS ($mode): 안전성 위반 0 (표본 $sample_count), 수렴 ${converged}초, 5분 내 반영 $within5 (n=$propagation_n), 반영 p95 ${p95}초, 회수 확인 p95 ${revoke_p95}초"
