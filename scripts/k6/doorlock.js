// Phase 4 실험 트래픽: 예약 1,000건 전체 생명주기 (PLAN 6절 Phase 4, 구현 명세 11절). scripts/experiment-doorlock.sh가 grafana/k6로 실행한다.
// 각 반복 = 예약 1건: 견적 → HOLD → 확정 → (체크인 당일이면 배정을 기다림) → 다음 중 하나
//   - 배정 후 취소 (CANCEL_RATIO, 기본 30%) → 권한 회수
//   - 체크인 → 잠시 뒤 체크아웃 (STAY_RATIO, 기본 50%) → 권한 회수
//   - 배정 상태 유지 (나머지) → 활성 권한
//   - 미래 체크인 (FUTURE_RATIO, 기본 10%) → 배정 전 취소 (도어락 전송 0)
// 판정(안전성 0·수렴)은 k6가 아니라 실험 스크립트가 독립 검사기로 한다. 여기서는 경로별 건수와 이상 신호만 센다.
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter } from 'k6/metrics';

const CORE = __ENV.CORE_URL;
const ROOMS = (__ENV.ROOM_TYPES || '').split(',').filter((r) => r);
const TODAY = __ENV.TODAY; // 숙소 시간대(Asia/Seoul) 오늘 yyyy-MM-dd
const ADMIN_TOKEN = __ENV.ADMIN_TOKEN || 'dev-only-admin-token';
const FUTURE_RATIO = parseFloat(__ENV.FUTURE_RATIO || '0.1');
const CANCEL_RATIO = parseFloat(__ENV.CANCEL_RATIO || '0.3');
const STAY_RATIO = parseFloat(__ENV.STAY_RATIO || '0.5');
const ASSIGN_WAIT_SECONDS = parseInt(__ENV.ASSIGN_WAIT_SECONDS || '120', 10);

const paths = {
  cancelAfterAssign: new Counter('path_cancel_after_assign'),
  checkInOut: new Counter('path_check_in_out'),
  keepAssigned: new Counter('path_keep_assigned'),
  cancelBeforeAssign: new Counter('path_cancel_before_assign'),
};
const soldOut = new Counter('sold_out');
const assignTimeouts = new Counter('assign_timeouts');
const errors = new Counter('lifecycle_errors');

export const options = {
  scenarios: {
    lifecycle: {
      executor: 'shared-iterations',
      vus: parseInt(__ENV.VUS || '20', 10),
      iterations: parseInt(__ENV.RESERVATIONS || '1000', 10),
      maxDuration: __ENV.MAX_DURATION || '40m',
    },
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'max'],
};

const JSON_HEADERS = { headers: { 'Content-Type': 'application/json' }, timeout: '60s' };
const ADMIN = { headers: { 'Content-Type': 'application/json', 'X-Admin-Token': ADMIN_TOKEN }, timeout: '60s' };

function addDays(date, days) {
  const d = new Date(`${date}T00:00:00Z`);
  d.setUTCDate(d.getUTCDate() + days);
  return d.toISOString().slice(0, 10);
}

/** 503(쓰기 충돌 재시도 소진)은 잠시 뒤 다시 보낸다. 그 밖의 응답은 그대로 돌려준다. */
function post(url, body, params) {
  for (let i = 0; i < 10; i++) {
    const res = http.post(url, body, params);
    if (res.status !== 503) return res;
    sleep(0.2 + Math.random() * 0.5);
  }
  return http.post(url, body, params);
}

function book(roomTypeId, checkIn, checkOut) {
  const quote = post(`${CORE}/quotes`, JSON.stringify({ roomTypeId, checkIn, checkOut }), JSON_HEADERS);
  if (quote.status !== 201) return null;
  const key = `k6-dl-${__VU}-${__ITER}-${Date.now()}`;
  const hold = post(`${CORE}/reservations/holds`, JSON.stringify({ quoteId: quote.json('quoteId') }), {
    headers: { 'Content-Type': 'application/json', 'X-Client-Id': 'k6-doorlock', 'Idempotency-Key': key },
    timeout: '60s',
  });
  if (hold.status === 409) {
    soldOut.add(1); // 매진은 정상 결과 (재고 = 객실 수)
    return SOLD_OUT;
  }
  if (hold.status !== 201) return null;
  const id = hold.json('reservationId');
  const confirm = post(`${CORE}/reservations/${id}/confirm`, null, JSON_HEADERS);
  return confirm.status === 200 ? id : null;
}

const SOLD_OUT = 'SOLD_OUT';

/** 배정 워커가 체크인 당일 예약을 배정할 때까지 기다린다. */
function waitAssigned(id) {
  for (let i = 0; i < ASSIGN_WAIT_SECONDS; i++) {
    const res = http.get(`${CORE}/reservations/${id}`, JSON_HEADERS);
    if (res.status === 200 && res.json('status') === 'ASSIGNED') return true;
    sleep(1);
  }
  return false;
}

export default function () {
  const roomTypeId = ROOMS[Math.floor(Math.random() * ROOMS.length)];
  const future = Math.random() < FUTURE_RATIO;
  const checkIn = future ? addDays(TODAY, 1 + Math.floor(Math.random() * 2)) : TODAY;
  const checkOut = addDays(checkIn, 1 + Math.floor(Math.random() * 2));
  const id = book(roomTypeId, checkIn, checkOut);
  if (id === SOLD_OUT) return;
  if (id === null) {
    errors.add(1);
    return;
  }
  if (future) {
    sleep(Math.random() * 3);
    if (post(`${CORE}/reservations/${id}/cancel`, null, JSON_HEADERS).status === 200) paths.cancelBeforeAssign.add(1);
    else errors.add(1);
    return;
  }
  if (!waitAssigned(id)) {
    assignTimeouts.add(1);
    return;
  }
  sleep(Math.random() * 5);
  const r = Math.random();
  if (r < CANCEL_RATIO) {
    if (post(`${CORE}/reservations/${id}/cancel`, null, JSON_HEADERS).status === 200) paths.cancelAfterAssign.add(1);
    else errors.add(1);
  } else if (r < CANCEL_RATIO + STAY_RATIO) {
    const checkInRes = post(`${CORE}/admin/reservations/${id}/check-in`, null, ADMIN);
    sleep(Math.random() * 10);
    const checkOutRes = post(`${CORE}/admin/reservations/${id}/check-out`, null, ADMIN);
    if (checkInRes.status === 200 && checkOutRes.status === 200) paths.checkInOut.add(1);
    else errors.add(1);
  } else {
    paths.keepAssigned.add(1);
  }
}

export function handleSummary(data) {
  const count = (name) => (data.metrics[name] ? data.metrics[name].values.count || 0 : 0);
  const summary = {
    iterations: count('iterations'),
    httpRequests: count('http_reqs'),
    httpFailedRate: data.metrics.http_req_failed ? data.metrics.http_req_failed.values.rate : 0,
    cancelAfterAssign: count('path_cancel_after_assign'),
    checkInOut: count('path_check_in_out'),
    keepAssigned: count('path_keep_assigned'),
    cancelBeforeAssign: count('path_cancel_before_assign'),
    soldOut: count('sold_out'),
    assignTimeouts: count('assign_timeouts'),
    lifecycleErrors: count('lifecycle_errors'),
  };
  return {
    '/out/k6-summary.json': JSON.stringify(summary, null, 2),
    stdout: `k6 summary: ${JSON.stringify(summary)}\n`,
  };
}
