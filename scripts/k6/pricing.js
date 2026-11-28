// Phase 5 실험 트래픽: 가격 배치가 도는 동안 예약 RESERVATIONS건 (PLAN 6절 Phase 5). scripts/experiment-pricing.sh가 grafana/k6로 실행한다.
// 각 반복 = 예약 1건: 견적 → HOLD → 확정. 객실 타입·체크인·숙박일(1~3박)은 반복 번호로 정한다 (실행마다 같다).
// 판정(스냅샷 = 견적 100%, 요금 버전 중복 0)은 k6가 아니라 실험 스크립트가 독립 검사기로 한다. 여기서는 결과별 건수만 센다.
import http from 'k6/http';
import { sleep } from 'k6';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';

const CORE = __ENV.CORE_URL;
const ROOMS = (__ENV.ROOM_TYPES || '').split(',').filter((r) => r);
const START = __ENV.START; // 첫 숙박일 yyyy-MM-dd
const DAYS = parseInt(__ENV.DAYS || '10', 10);
const RUN = __ENV.RUN || 'local'; // 실행마다 다른 멱등 키 (이전 실행의 Redis 멱등 캐시와 겹치지 않게)

const confirmed = new Counter('confirmed');
const soldOut = new Counter('sold_out');
const retried = new Counter('client_503_retries');
const networkRetried = new Counter('client_network_retries');
const errors = new Counter('booking_errors');

export const options = {
  scenarios: {
    bookings: {
      executor: 'shared-iterations',
      vus: parseInt(__ENV.VUS || '16', 10),
      iterations: parseInt(__ENV.RESERVATIONS || '500', 10),
      maxDuration: __ENV.MAX_DURATION || '20m',
    },
  },
};

const JSON_HEADERS = { headers: { 'Content-Type': 'application/json' }, timeout: '60s' };

function addDays(date, days) {
  const d = new Date(`${date}T00:00:00Z`);
  d.setUTCDate(d.getUTCDate() + days);
  return d.toISOString().slice(0, 10);
}

/**
 * 503(쓰기 충돌 재시도 소진)은 잠시 뒤 다시 보낸다. 날짜가 적어 HOLD끼리 자주 부딪힌다.
 * 연결 실패(status 0: Docker Desktop의 컨테이너 → 호스트 dial timeout)도 다시 보낸다. HOLD는 멱등 키, 확정은 같은 상태 응답이라 안전하다.
 */
function post(url, body, params) {
  for (let i = 0; i < 30; i++) {
    const res = http.post(url, body, params);
    if (res.status === 503) retried.add(1);
    else if (res.status === 0) networkRetried.add(1);
    else return res;
    sleep(0.01 + Math.random() * 0.09);
  }
  return http.post(url, body, params);
}

export default function () {
  const i = exec.scenario.iterationInTest;
  const roomTypeId = ROOMS[i % ROOMS.length];
  const nights = 1 + (i % 3);
  const checkIn = addDays(START, (i * 7) % (DAYS - nights + 1));
  const checkOut = addDays(checkIn, nights);

  const quote = post(`${CORE}/quotes`, JSON.stringify({ roomTypeId, checkIn, checkOut }), JSON_HEADERS);
  if (quote.status !== 201) { errors.add(1); console.error(`견적 ${quote.status} ${quote.body}`); return; }
  const hold = post(`${CORE}/reservations/holds`, JSON.stringify({ quoteId: quote.json('quoteId') }), {
    headers: { 'Content-Type': 'application/json', 'X-Client-Id': 'pricing-exp', 'Idempotency-Key': `pricing-${RUN}-${i}` },
    timeout: '60s',
  });
  if (hold.status === 409 && hold.json('code') === 'SOLD_OUT') { soldOut.add(1); return; }
  if (hold.status !== 201) { errors.add(1); console.error(`HOLD ${hold.status} ${hold.body}`); return; }
  const confirm = post(`${CORE}/reservations/${hold.json('reservationId')}/confirm`, '', JSON_HEADERS);
  if (confirm.status !== 200) { errors.add(1); console.error(`확정 ${confirm.status} ${confirm.body}`); return; }
  confirmed.add(1);
}

export function handleSummary(data) {
  const v = (name) => (data.metrics[name] ? data.metrics[name].values.count : 0);
  const summary = { confirmed: v('confirmed'), soldOut: v('sold_out'), client503Retries: v('client_503_retries'), clientNetworkRetries: v('client_network_retries'), bookingErrors: v('booking_errors') };
  return { '/out/k6-summary.json': JSON.stringify(summary, null, 2), stdout: `k6 summary ${JSON.stringify(summary)}\n` };
}
