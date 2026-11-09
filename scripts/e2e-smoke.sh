#!/usr/bin/env bash
# E2E 스모크: compose 스택 + 실행 중인 core 앱으로 실제 흐름을 돌리고 독립 검사기로 판정한다.
#   1) 재고·요금 시드 (실행마다 고유한 객실 타입 → 여러 번 돌려도 서로 섞이지 않는다)
#   2) 견적 → HOLD 3건 → 확정 1·취소 1·HOLD 유지 1, 같은 키 재전송은 같은 예약
#   3) 검사기 종료 코드 0 (위반 없음)
#   4) 재고 카운터를 일부러 어긋나게 → 검사기 1 (위반 탐지) → 원복
#
# 전제: docker compose -f infra/docker-compose.yml up -d --wait, core가 ${STAYGATE_BASE_URL:-http://localhost:8080}에서 실행 중
# 사용법: scripts/e2e-smoke.sh
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
base="${STAYGATE_BASE_URL:-http://localhost:8080}"
run="$(date +%s)$$"
room="e2e-$run"

fail() { echo "E2E FAIL: $1" >&2; exit 1; }
mongo() { docker compose -f "$root/infra/docker-compose.yml" exec -T mongo mongosh --quiet staygate --eval "$1" >/dev/null; }
field() { sed -n "s/.*\"$1\":\"\([^\"]*\)\".*/\1/p"; }
post() { curl -fsS -X POST "$base$1" -H 'Content-Type: application/json' "${@:3}" -d "$2"; }
hold() { post /reservations/holds "{\"quoteId\":\"$quote_id\"}" -H "X-Client-Id: e2e" -H "Idempotency-Key: $run-$1"; }

echo "1) 재고·요금 시드 roomTypeId=$room (2026-12-24 ~ 26, 재고 3)"
mongo "
  for (const date of ['2026-12-24', '2026-12-25', '2026-12-26']) {
    db.inventory_days.insertOne({ propertyId: 'p1', roomTypeId: '$room', date, total: 3, held: 0, confirmed: 0, version: NumberLong('0') });
    db.rate_versions.insertOne({ roomTypeId: '$room', date, price: NumberLong('100000'), version: 1, effectiveFrom: new Date(0) });
  }"

echo "2) 견적 → HOLD 3건 → 확정·취소"
quote_id="$(post /quotes "{\"roomTypeId\":\"$room\",\"checkIn\":\"2026-12-24\",\"checkOut\":\"2026-12-27\"}" | field quoteId)"
[ -n "$quote_id" ] || fail "견적 발급 실패"
r1="$(hold k1 | field reservationId)"
r2="$(hold k2 | field reservationId)"
r3="$(hold k3 | field reservationId)"
[ -n "$r1" ] && [ -n "$r2" ] && [ -n "$r3" ] || fail "HOLD 실패"
[ "$(hold k1 | field reservationId)" = "$r1" ] || fail "같은 키 재전송이 다른 예약을 돌려줌"
post "/reservations/$r1/confirm" "" | grep -q '"status":"CONFIRMED"' || fail "확정 실패"
post "/reservations/$r2/cancel" "" | grep -q '"status":"CANCELLED"' || fail "취소 실패"
echo "   확정 $r1 / 취소 $r2 / HOLD $r3"

echo "3) 검사기 → 0 (위반 없음)"
"$root/scripts/check.sh" || fail "정상 흐름 뒤 검사기가 0이 아님 (종료 코드 $?)"

echo "4) 재고 카운터 변조 → 검사기 1 (위반 탐지)"
mongo "db.inventory_days.updateOne({ roomTypeId: '$room', date: '2026-12-25' }, { \$inc: { held: 1 } })"
set +e
"$root/scripts/check.sh"
code=$?
set -e
mongo "db.inventory_days.updateOne({ roomTypeId: '$room', date: '2026-12-25' }, { \$inc: { held: -1 } })"
[ "$code" -eq 1 ] || fail "변조된 카운터를 검사기가 위반(1)으로 보고하지 않음 (종료 코드 $code)"

echo "E2E OK"
