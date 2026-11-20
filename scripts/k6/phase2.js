// Phase 2 실험 트래픽 (ADR 0008-6, 구현 명세 11절). scripts/experiment-phase2.sh가 grafana/k6 컨테이너로 실행한다.
// k6 → 채널 시뮬레이터의 예약 시도(/admin/traffic/book) → 시뮬레이터가 채널 역할로 core 채널 API를 HMAC 서명과 함께 호출한다.
// 일부(DIRECT_RATIO)는 core 공개 API(견적 → HOLD → 확정)를 직접 부른다.
// 판정(초과 확정 0, 수렴)은 k6가 아니라 실험 스크립트가 독립 검사기로 한다. 여기서는 이상 신호(anomaly)만 0이어야 한다.
import http from 'k6/http';
import { Counter } from 'k6/metrics';

const SIM = __ENV.SIM_URL;
const CORE = __ENV.CORE_URL;
const ROOMS = (__ENV.ROOM_TYPES || '').split(',').filter((r) => r);
const START = __ENV.START_DATE; // yyyy-MM-dd
const DAYS = parseInt(__ENV.DAYS || '30', 10);
const DIRECT_RATIO = parseFloat(__ENV.DIRECT_RATIO || '0.1');
const CANCEL_RATIO = parseFloat(__ENV.CANCEL_RATIO || '0.2');
// 모델 B 채널 (Phase 3 modelb 모드, ADR 0012-1). 비어 있으면 Phase 2와 같다 (모든 채널 모델 A)
const MODEL_B = (__ENV.MODEL_B_CHANNELS || '').split(',').filter((c) => c);
const MODEL_B_RATIO = parseFloat(__ENV.MODEL_B_RATIO || '0');
const CHANNELS = ['naver', 'yanolja', 'yeogi', 'airbnb', 'booking', 'agoda', 'expedia', 'trip'].filter((c) => !MODEL_B.includes(c));

const anomalies = new Counter('booking_anomalies');
const bookingErrors = new Counter('booking_errors');
const modelBSold = new Counter('model_b_sold');
const modelBSoldOutLocal = new Counter('model_b_sold_out_local');

export const options = {
  scenarios: {
    traffic: { executor: 'constant-vus', vus: parseInt(__ENV.VUS || '50', 10), duration: __ENV.DURATION || '10m' },
  },
  // 오래된 생성 요청 재전송이 새 예약을 만드는 등 이상 신호가 하나라도 있으면 실패 (PLAN 5.3)
  thresholds: { booking_anomalies: ['count==0'] },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

const JSON_HEADERS = { headers: { 'Content-Type': 'application/json' }, timeout: '60s' };

function pick(list) {
  return list[Math.floor(Math.random() * list.length)];
}

function addDays(date, days) {
  const d = new Date(`${date}T00:00:00Z`);
  d.setUTCDate(d.getUTCDate() + days);
  return d.toISOString().slice(0, 10);
}

/** 1~3박을 섞어 기간이 겹치는 예약을 만든다 (Phase 1 동시성 실험과 같은 혼합). */
function stay() {
  const nights = 1 + Math.floor(Math.random() * 3);
  const offset = Math.floor(Math.random() * (DAYS - nights + 1));
  const checkIn = addDays(START, offset);
  return { checkIn, checkOut: addDays(checkIn, nights) };
}

/** HOLD만 20%, 확정 후 취소 CANCEL_RATIO(기본 20%), 나머지 확정. wide 프로파일은 취소를 늘려 매진을 늦춘다. */
function action() {
  const r = Math.random();
  if (r < 0.2) return 'HOLD_ONLY';
  if (r < 0.2 + CANCEL_RATIO) return 'CONFIRM_THEN_CANCEL';
  return 'CONFIRM';
}

/** core 공개 API 직접 호출 (API 예약). 결과 판정은 검사기가 한다. */
function direct(roomTypeId, s) {
  const quote = http.post(`${CORE}/quotes`, JSON.stringify({ roomTypeId, checkIn: s.checkIn, checkOut: s.checkOut }), JSON_HEADERS);
  if (quote.status !== 201) return;
  const key = `k6-${__VU}-${__ITER}-${Date.now()}`;
  const hold = http.post(`${CORE}/reservations/holds`, JSON.stringify({ quoteId: quote.json('quoteId') }), {
    headers: { 'Content-Type': 'application/json', 'X-Client-Id': 'k6', 'Idempotency-Key': key },
    timeout: '60s',
  });
  if (hold.status === 201 && Math.random() < 0.75) {
    http.post(`${CORE}/reservations/${hold.json('reservationId')}/confirm`, null, JSON_HEADERS);
  }
}

/**
 * 모델 B 판매: 채널이 자기 노출 재고로 팔고 웹훅으로 알린다 (시뮬레이터 /admin/traffic/book-b).
 * core 결과(CONFIRMED·PENDING_REVIEW)는 나중에 웹훅 응답으로 정해지므로 여기서는 판매 여부만 센다. 판정은 실험 스크립트가 한다.
 */
function modelB(roomTypeId, s) {
  const res = http.post(
    `${SIM}/admin/traffic/book-b`,
    JSON.stringify({
      channel: pick(MODEL_B), roomTypeId, checkIn: s.checkIn, checkOut: s.checkOut,
      action: Math.random() < CANCEL_RATIO ? 'CONFIRM_THEN_CANCEL' : 'CONFIRM',
    }),
    JSON_HEADERS,
  );
  if (res.status !== 200) {
    bookingErrors.add(1);
    return;
  }
  if (res.json('outcome') === 'SOLD') modelBSold.add(1);
  else modelBSoldOutLocal.add(1);
}

export default function () {
  const roomTypeId = pick(ROOMS);
  const s = stay();
  if (MODEL_B.length > 0 && Math.random() < MODEL_B_RATIO) {
    modelB(roomTypeId, s);
    return;
  }
  // 모든 채널이 모델 B면 모델 A 채널 예약은 없다 → 공개 API 직접 호출만 한다
  if (CHANNELS.length === 0 || Math.random() < DIRECT_RATIO) {
    direct(roomTypeId, s);
    return;
  }
  const res = http.post(
    `${SIM}/admin/traffic/book`,
    JSON.stringify({ channel: pick(CHANNELS), roomTypeId, checkIn: s.checkIn, checkOut: s.checkOut, action: action() }),
    JSON_HEADERS,
  );
  if (res.status !== 200) {
    bookingErrors.add(1);
    return;
  }
  const found = res.json('anomalies') || [];
  if (found.length > 0) anomalies.add(found.length);
}

export function handleSummary(data) {
  const values = (name) => (data.metrics[name] ? data.metrics[name].values : {});
  const summary = {
    iterations: values('iterations').count || 0,
    httpRequests: values('http_reqs').count || 0,
    httpFailedRate: values('http_req_failed').rate || 0,
    httpDurationMs: values('http_req_duration'),
    bookingAnomalies: values('booking_anomalies').count || 0,
    bookingErrors: values('booking_errors').count || 0,
    modelBSold: values('model_b_sold').count || 0,
    modelBSoldOutLocal: values('model_b_sold_out_local').count || 0,
  };
  return {
    '/out/k6-summary.json': JSON.stringify(summary, null, 2),
    stdout: `k6 summary: ${JSON.stringify(summary)}\n`,
  };
}
