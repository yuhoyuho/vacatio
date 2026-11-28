#!/usr/bin/env bash
# Phase 5 가격·Batch 실험 (PLAN 6절 Phase 5, ADR 0014): core를 별도 프로세스로 띄우고 독립 검사기로 판정한다.
# 결과는 build/experiments/pricing/<mode>-<시각>/result.json. 공통 규칙(포트·토큰·검사기·결과 디렉터리)은 experiment-doorlock.sh와 같다.
#
# 모드
#   pricing        k6가 예약 RESERVATIONS건(견적 → HOLD → 확정)을 넣는 동안, 운영자 API로 가격 배치를 trigger를 바꿔 계속 돌리고
#                  운영자 요금 변경을 MANUAL_INTERVAL초마다 섞는다 → 스냅샷 = 사용한 견적 100% (검사기 price-snapshot·rate-version-ref),
#                  요금 버전 중복 0 (rate-version-unique), 재고 불변식 전체
#   pricing-crash  긴 배치(객실 타입 CRASH_TYPES × CRASH_DAYS일, 항목당 CRASH_DELAY) 도중 BATCH 버전이 CRASH_AT건 이상 커밋되면
#                  core를 kill -9 → 재기동(시작 시 STARTED 실행 recover) → 같은 파라미터로 다시 실행
#                  → 날짜마다 BATCH 버전 정확히 1개, rate-version-unique 위반 0
#
# 전제: Mongo(rs0)·Redis가 떠 있다 (docker compose -f infra/docker-compose.yml up -d mongo redis)
# 환경변수: RESERVATIONS(500) VUS(16) ROOM_TYPES(2) DAYS(10) TOTAL(120) ITEM_DELAY(20ms) MANUAL_INTERVAL(1)
#           CRASH_TYPES(3) CRASH_DAYS(120) CRASH_DELAY(30ms) CRASH_AT(120) CORE_PORT(18080) SIM_PORT(8081) SKIP_BUILD CORE_ARGS
# 주의: 실험 DB의 문서를 모두 지운다. 숙박일은 실제 시계 기준 내일부터다.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
mode="${1:-pricing}"
case "$mode" in pricing|pricing-crash) ;; *) echo "알 수 없는 모드: $mode" >&2; exit 2 ;; esac

reservations="${RESERVATIONS:-500}"
vus="${VUS:-16}"
room_types="${ROOM_TYPES:-2}"
days="${DAYS:-10}"
total="${TOTAL:-120}" # k6의 결정적 분포에서 매진 없이 RESERVATIONS건이 모두 확정되는 재고
item_delay="${ITEM_DELAY:-20ms}"
manual_interval="${MANUAL_INTERVAL:-1}"
crash_types="${CRASH_TYPES:-3}"
crash_days="${CRASH_DAYS:-120}"
crash_delay="${CRASH_DELAY:-30ms}"
crash_at="${CRASH_AT:-120}"
core_port="${CORE_PORT:-18080}"
sim_port="${SIM_PORT:-8081}"
k6_image="${K6_IMAGE:-grafana/k6:0.54.0}"
# 숙소 시간대(Asia/Seoul, UTC+9) 내일. GNU date(-d)와 BSD date(-v) 모두 지원
if date -u -d '+33 hours' +%F >/dev/null 2>&1; then start="$(date -u -d '+33 hours' +%F)"; else start="$(date -u -v+33H +%F)"; fi
# start + N일 (GNU / BSD)
plus_days() { if date -u -d "$start" >/dev/null 2>&1; then date -u -d "$start +$1 days" +%F; else date -u -j -v+"$1"d -f %F "$start" +%F; fi; }

run="$(date +%Y%m%d-%H%M%S)"
out="$root/build/experiments/pricing/$mode-$run"
mkdir -p "$out"
core="http://localhost:$core_port"
sim="http://localhost:$sim_port"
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

run_checker() {
    set +e
    "$checker" > "$1" 2>&1
    local code=$?
    set -e
    return $code
}
violations_by_check() { grep -o 'VIOLATION \[[a-z-]*\]' "$1" | sort | uniq -c | awk '{printf "%s=%s ", $3, $1}' | tr -d '[]' || true; }
admin_post() { curl -s -o "$out/last-admin.json" -w '%{http_code}' -X POST "$core$1" -H 'Content-Type: application/json' -H "X-Admin-Token: $admin_token" -d "$2"; }
metric_sum() { curl -fs "$core/actuator/prometheus" | awk -v m="$1" -v f="$2" 'index($0, m "{") == 1 && index($0, f) {s += $NF} END {printf "%d", s}'; }

runs_json() { curl -fs "$core/admin/pricing-runs?limit=100" -H "X-Admin-Token: $admin_token"; }
# 지금까지 가장 큰 실행 id (요청 전에 기억해 두고, 그보다 새 실행만 본다 → 이전 실행의 상태를 결과로 읽지 않는다)
max_execution_id() { runs_json | grep -o '"executionId":[0-9]*' | cut -d: -f2 | sort -n | tail -1 | grep . || echo 0; }
# 실행 키 $1의 실행 중 id가 $2보다 큰 최신 실행 상태 (자동 재시작 포함). 아직 없거나 끝나지 않았으면 RUNNING
run_status() {
    local status
    status="$(latest_status "$1" "$2")"
    # 실행기는 일시적 실패(FAILED) 뒤 50ms × 회차 대기 후 같은 파라미터로 재시작한다 → FAILED는 잠시 뒤 다시 보고, 그대로일 때만 최종
    if [ "$status" = FAILED ]; then sleep 2; status="$(latest_status "$1" "$2")"; fi
    echo "$status"
}
latest_status() {
    local status
    status="$(runs_json | grep -o "{[^{}]*\"runKey\":\"$1\"[^{}]*}" \
        | awk -v after="$2" '{ match($0, /"executionId":[0-9]+/); id = substr($0, RSTART + 14, RLENGTH - 14) + 0; if (id > after) print }' \
        | head -1 | grep -o '"status":"[A-Z]*"' | cut -d'"' -f4 || true)"
    case "$status" in COMPLETED|FAILED|ABANDONED) echo "$status" ;; *) echo RUNNING ;; esac
}
await_run() {
    local status=RUNNING
    for _ in $(seq 1 "$3"); do
        status="$(run_status "$1" "$2")"
        [ "$status" = RUNNING ] || break
        sleep 1
    done
    echo "$status"
}

start_core() {
    java -jar "$core_jar" --server.port="$core_port" --staygate.channels.base-url="$sim" "$@" ${CORE_ARGS:-} >> "$out/core.log" 2>&1 &
    core_pid=$!
    echo $core_pid >> "$pids_file"
    wait_up "$core/actuator/health/readiness" core
}

seed() { # $1 = 객실 타입 수, $2 = 일수, $3 = 재고
    types=""
    for i in $(seq 1 "$1"); do types="${types:+$types,}pr-$run-rt$i"; done
    mongo_eval "
      const types = '$types'.split(',');
      const start = new Date('${start}T00:00:00Z');
      const days = [], rates = [];
      for (const rt of types) for (let i = 0; i < $2; i++) {
        const date = new Date(start.getTime() + i * 86400000).toISOString().slice(0, 10);
        days.push({ propertyId: 'p1', roomTypeId: rt, date, total: $3, held: 0, confirmed: 0, version: NumberLong('0') });
        rates.push({ roomTypeId: rt, date, price: NumberLong('100000'), version: 1, effectiveFrom: new Date(0), source: 'SEED' });
      }
      db.inventory_days.insertMany(days); db.rate_versions.insertMany(rates);" > /dev/null
}

log "모드=$mode 첫 숙박일=$start 결과=$out"
[ -z "${CI:-}" ] && . "$root/scripts/env.sh" >/dev/null
[ "${SKIP_BUILD:-0}" = "1" ] || "$root/gradlew" -p "$root" -q :core:bootJar :channel-simulator:bootJar :checker:installDist
core_jar="$(ls "$root"/core/build/libs/*.jar | grep -v plain)"
sim_jar="$(ls "$root"/channel-simulator/build/libs/*.jar | grep -v plain)"

log "실험 DB 문서 비우기 (인덱스는 유지)"
mongo_eval 'db.getCollectionNames().filter(c => !c.startsWith("system.")).forEach(c => db[c].deleteMany({}))' > /dev/null
$compose exec -T redis redis-cli FLUSHALL > /dev/null # 멱등 캐시: DB를 비웠으므로 함께 비운다

java -jar "$sim_jar" --server.port="$sim_port" --channelsim.core.base-url="$core" >> "$out/sim.log" 2>&1 &
echo $! >> "$pids_file"
wait_up "$sim/actuator/health/readiness" channel-simulator

if [ "$mode" = pricing ]; then
    seed "$room_types" "$days" "$total"
    log "시드: 객실 타입 $room_types × ${days}일 × 재고 $total, 기준가 100,000원. 배치 항목당 지연 $item_delay"
    start_core --staygate.pricing.item-delay="$item_delay"

    log "k6 시작 ($k6_image): 예약 ${reservations}건, VU $vus"
    MSYS_NO_PATHCONV=1 docker run --rm --add-host=host.docker.internal:host-gateway \
        -v "$(hostpath "$root/scripts/k6"):/scripts:ro" -v "$(hostpath "$out"):/out" \
        -e CORE_URL="http://host.docker.internal:$core_port" -e ROOM_TYPES="$types" -e START="$start" -e DAYS="$days" -e RUN="$run" \
        -e RESERVATIONS="$reservations" -e VUS="$vus" \
        "$k6_image" run --quiet /scripts/pricing.js > "$out/k6.log" 2>&1 &
    k6_pid=$!
    echo $k6_pid >> "$pids_file"

    runs=0; failed_runs=0; manual=0; last_manual=0
    IFS=',' read -r -a type_list <<< "$types"
    while kill -0 "$k6_pid" 2>/dev/null; do
        trigger="load-$runs"
        before_id="$(max_execution_id)"
        code="$(admin_post /admin/pricing-runs "{\"runDate\":\"$start\",\"trigger\":\"$trigger\",\"horizonDays\":$days}")"
        [ "$code" = 202 ] || fail "가격 배치 요청 실패 HTTP $code $(cat "$out/last-admin.json")"
        # 배치가 도는 동안 운영자 요금 변경을 섞는다
        while [ "$(run_status "$start#$trigger" "$before_id")" = RUNNING ]; do
            if [ $(( $(date +%s) - last_manual )) -ge "$manual_interval" ]; then
                rt="${type_list[$(( manual % ${#type_list[@]} ))]}"
                admin_post /admin/rate-versions "{\"roomTypeId\":\"$rt\",\"date\":\"$(plus_days $(( manual % days )))\",\"price\":$(( 90000 + (manual % 30) * 1000 ))}" > /dev/null
                manual=$(( manual + 1 )); last_manual=$(date +%s)
            fi
            sleep 0.2
        done
        [ "$(run_status "$start#$trigger" "$before_id")" = COMPLETED ] || failed_runs=$(( failed_runs + 1 ))
        runs=$(( runs + 1 ))
    done
    k6_code=0
    wait "$k6_pid" || k6_code=$?
    log "k6 종료 코드 $k6_code ($(grep 'k6 summary' "$out/k6.log" | tail -1)), 배치 ${runs}회 (최종 FAILED $failed_runs), 운영자 변경 ${manual}회"

    final_code=0
    run_checker "$out/checker-final.txt" || final_code=$?
    read -r reservations_db repriced batch_versions <<< "$(mongo_eval "
      const now = new Date(), cur = {};
      db.rate_versions.find({effectiveFrom: {\$lte: now}}).forEach(r => { const k = r.roomTypeId + '|' + r.date; if (!cur[k] || cur[k].version < r.version) cur[k] = r; });
      let n = 0, rep = 0;
      db.reservations.find({quoteId: {\$exists: true}}).forEach(r => { n++;
        if (r.priceSnapshot.nightlyPrices.some(p => cur[r.roomTypeId + '|' + p.date]._id.toHexString() !== p.rateVersionId)) rep++; });
      print([n, rep, db.rate_versions.countDocuments({source: 'BATCH'})].join(' '));" | tail -1)"
    restarts=$(metric_sum staygate_pricing_auto_restarts_total '')
    # k6 요약은 표준 출력의 "k6 summary" 줄에서 읽는다. CI(Linux)의 k6 컨테이너는 마운트한 /out에 쓸 권한이 없어 요약 파일이 생기지 않는다
    # (permission denied → 예전에는 모든 값을 0으로 읽었다). 요약 줄이 없으면 판정 불가로 실패한다
    grep -q 'k6 summary' "$out/k6.log" || fail "k6 요약 줄이 없습니다 ($out/k6.log)"
    k6_field() { grep -m1 'k6 summary' "$out/k6.log" | grep -o "\"$1\": *[0-9]*" | grep -o '[0-9]*$'; }
    curl -fs "$core/actuator/prometheus" > "$out/core-metrics.txt" || true
    cat > "$out/result.json" <<EOF
{
  "mode": "$mode", "reservations": $reservations, "vus": $vus, "roomTypes": $room_types, "days": $days, "total": $total, "itemDelay": "$item_delay",
  "k6ExitCode": $k6_code, "confirmed": $(k6_field confirmed), "soldOut": $(k6_field soldOut), "client503Retries": $(k6_field client503Retries), "clientNetworkRetries": $(k6_field clientNetworkRetries),
  "bookingErrors": $(k6_field bookingErrors),
  "pricingRuns": $runs, "pricingRunsFailedFinal": $failed_runs, "autoRestarts": $restarts, "batchVersions": ${batch_versions:-0}, "manualChanges": $manual,
  "reservationsInDb": ${reservations_db:-0}, "repricedAfterBooking": ${repriced:-0},
  "finalCheckerExitCode": $final_code, "finalViolations": "$(violations_by_check "$out/checker-final.txt")"
}
EOF
    tee -a "$out/run.log" < "$out/result.json"
    [ "$final_code" -eq 0 ] || fail "검사기 위반(또는 판정 불가 $final_code): $(violations_by_check "$out/checker-final.txt")"
    [ "$failed_runs" -eq 0 ] || fail "최종 FAILED 가격 배치 ${failed_runs}회"
    [ "$(k6_field confirmed)" -eq "$reservations" ] || fail "확정 $(k6_field confirmed)/${reservations}건 (매진 $(k6_field soldOut)) — TOTAL을 늘리세요"
    [ "$(k6_field bookingErrors)" -eq 0 ] || fail "예약 오류 $(k6_field bookingErrors)건"
    [ "$k6_code" -eq 0 ] || fail "k6 실행 실패 (종료 코드 $k6_code)"
    [ "$runs" -ge 2 ] || fail "배치가 예약과 겹쳐 돈 횟수가 부족합니다 (${runs}회)"
    log "PASS ($mode): 예약 ${reservations_db}건 스냅샷 = 견적 (검사기 위반 0), 예약 뒤 가격이 바뀐 예약 ${repriced}건, 배치 ${runs}회·자동 재시작 ${restarts}회"
else
    items=$(( crash_types * crash_days ))
    seed "$crash_types" "$crash_days" 10
    # 점유율 0%에도 ×1.10 → 모든 날짜가 새 가격 = 날짜마다 BATCH 버전이 정확히 1개 생겨야 한다
    tiers="0:1.10"
    log "시드: 객실 타입 $crash_types × ${crash_days}일 = 항목 $items, 구간 $tiers, 항목당 지연 $crash_delay, BATCH ${crash_at}건 이상 커밋되면 kill -9"
    start_core --staygate.pricing.item-delay="$crash_delay" --staygate.pricing.tiers="$tiers"
    code="$(admin_post /admin/pricing-runs "{\"runDate\":\"$start\",\"trigger\":\"crash\",\"horizonDays\":$crash_days}")"
    [ "$code" = 202 ] || fail "가격 배치 요청 실패 HTTP $code"
    committed=0
    for _ in $(seq 1 300); do
        committed="$(mongo_eval "print(db.rate_versions.countDocuments({source: 'BATCH'}))" | tail -1)"
        [ "$committed" -ge "$crash_at" ] && break
        sleep 0.2
    done
    kill -9 "$core_pid"
    wait "$core_pid" 2>/dev/null || true
    at_crash="$(mongo_eval "print(db.rate_versions.countDocuments({source: 'BATCH'}))" | tail -1)"
    stale="$(mongo_eval "print(db.BATCH_JOB_EXECUTION.countDocuments({status: 'STARTED'}))" | tail -1)"
    log "kill -9: 커밋된 BATCH 버전 $at_crash / $items, STARTED로 남은 실행 $stale"
    [ "$stale" -ge 1 ] || fail "강제 종료 뒤 STARTED 실행이 없습니다 (배치가 이미 끝났나요? CRASH_AT·CRASH_DELAY를 조정하세요)"

    start_core --staygate.pricing.item-delay="$crash_delay" --staygate.pricing.tiers="$tiers"
    recovered="$(mongo_eval "print(db.BATCH_JOB_EXECUTION.countDocuments({status: 'STARTED'}))" | tail -1)"
    before_id="$(max_execution_id)"
    code="$(admin_post /admin/pricing-runs "{\"runDate\":\"$start\",\"trigger\":\"crash\",\"horizonDays\":$crash_days}")"
    [ "$code" = 202 ] || fail "재시작 요청 실패 HTTP $code $(cat "$out/last-admin.json")"
    status="$(await_run "$start#crash" "$before_id" 600)"
    log "재시작 결과 $status"

    final_code=0
    run_checker "$out/checker-final.txt" || final_code=$?
    read -r batch_versions distinct_days max_per_day <<< "$(mongo_eval "
      const g = db.rate_versions.aggregate([{\$match: {source: 'BATCH'}}, {\$group: {_id: {rt: '\$roomTypeId', d: '\$date'}, n: {\$sum: 1}}}]).toArray();
      print([db.rate_versions.countDocuments({source: 'BATCH'}), g.length, Math.max(0, ...g.map(x => x.n))].join(' '));" | tail -1)"
    restart_read="$(curl -fs "$core/admin/pricing-runs?limit=1" -H "X-Admin-Token: $admin_token" | grep -o '"readCount":[0-9]*' | head -1 | cut -d: -f2)"
    cat > "$out/result.json" <<EOF
{
  "mode": "$mode", "items": $items, "itemDelay": "$crash_delay", "crashAt": $crash_at,
  "committedAtCrash": $at_crash, "staleStartedAfterCrash": $stale, "staleStartedAfterRestart": $recovered,
  "restartStatus": "$status", "restartReadCount": ${restart_read:-0},
  "batchVersions": $batch_versions, "daysWithBatchVersion": $distinct_days, "maxBatchVersionsPerDay": $max_per_day,
  "finalCheckerExitCode": $final_code, "finalViolations": "$(violations_by_check "$out/checker-final.txt")"
}
EOF
    tee -a "$out/run.log" < "$out/result.json"
    [ "$status" = COMPLETED ] || fail "재시작이 끝나지 않았습니다 ($status)"
    [ "$recovered" -eq 0 ] || fail "재기동 뒤에도 STARTED 실행 ${recovered}개"
    [ "$final_code" -eq 0 ] || fail "검사기 위반(또는 판정 불가 $final_code): $(violations_by_check "$out/checker-final.txt")"
    [ "$batch_versions" -eq "$items" ] && [ "$distinct_days" -eq "$items" ] && [ "$max_per_day" -eq 1 ] \
        || fail "날짜마다 BATCH 버전 1개가 아닙니다 (버전 $batch_versions, 날짜 $distinct_days/$items, 날짜당 최대 $max_per_day)"
    log "PASS ($mode): kill -9 시점 커밋 $at_crash/$items → 재시작(read $restart_read) → 날짜마다 BATCH 버전 1개, 검사기 위반 0"
fi
