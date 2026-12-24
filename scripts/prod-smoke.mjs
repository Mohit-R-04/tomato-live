#!/usr/bin/env node
/**
 * End-to-end production smoke test for a deployed Tomato Live instance.
 *
 * Exercises the full customer journey against real infrastructure:
 *   actors -> order (idempotent) -> signed payment webhook -> restaurant transitions
 *   -> async dispatch -> rider offer -> accept -> SSE tracking -> pickup -> delivery.
 *
 * Usage:
 *   node scripts/prod-smoke.mjs [baseUrl]
 *
 * Env: PAYMENT_WEBHOOK_SECRET (the challenge value by default), SMOKE_LAT / SMOKE_LNG optional.
 * Never prints tokens, JWTs, signatures or secrets.
 */
import crypto from 'node:crypto';

const BASE = (process.argv[2] || process.env.BASE_URL || 'https://tomato-live-6udm.onrender.com').replace(/\/$/, '');
const SECRET = process.env.PAYMENT_WEBHOOK_SECRET || 'whsec_aiopen_r2_test';
const LAT = Number(process.env.SMOKE_LAT || 13.0827);
const LNG = Number(process.env.SMOKE_LNG || 80.2707);

const results = [];
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function record(name, ok, detail = '') {
  results.push({ name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`);
}

async function api(method, path, token, body, extraHeaders = {}, timeoutMs = 30000) {
  const headers = { 'Content-Type': 'application/json', ...extraHeaders };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(BASE + path, {
    method,
    headers,
    body: body === undefined ? undefined : typeof body === 'string' ? body : JSON.stringify(body),
    signal: AbortSignal.timeout(timeoutMs),
  });
  const text = await res.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* not json */ }
  return { status: res.status, json, text };
}

function signWebhook(body, timestamp) {
  const v1 = crypto.createHmac('sha256', SECRET).update(`${timestamp}.${body}`).digest('hex');
  return `t=${timestamp},v1=${v1}`;
}

async function sendWebhook(orderId, amount, eventId) {
  const body = JSON.stringify({ id: eventId, type: 'payment.succeeded', data: { order_id: orderId, amount } });
  return api('POST', '/api/payments/webhook', null, body, { 'X-Signature': signWebhook(body, Math.floor(Date.now() / 1000)) });
}

async function poll(fn, timeoutMs, intervalMs = 500) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const value = await fn();
    if (value) return value;
    await sleep(intervalMs);
  }
  return null;
}

/** Reads the SSE stream in the background and lets the test wait for matching events. */
function openSse(orderId, token) {
  const controller = new AbortController();
  const events = [];
  const waiters = [];
  let closed = false;
  let signalHeaders;
  const ready = new Promise((resolve) => { signalHeaders = resolve; });
  const notify = () => waiters.slice().forEach((w) => w());

  fetch(`${BASE}/api/orders/${orderId}/track`, {
    headers: { Authorization: `Bearer ${token}`, Accept: 'text/event-stream' },
    signal: controller.signal,
  }).then(async (res) => {
    signalHeaders(res.status);            // resolves as soon as response headers arrive
    if (res.status !== 200 || !res.body) { closed = true; notify(); return; }
    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    try {
      for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        let idx;
        while ((idx = buffer.indexOf('\n\n')) >= 0) {
          const block = buffer.slice(0, idx);
          buffer = buffer.slice(idx + 2);
          const evt = { name: 'message', data: '' };
          for (const line of block.split('\n')) {
            if (line.startsWith('event:')) evt.name = line.slice(6).trim();
            if (line.startsWith('data:')) evt.data += line.slice(5).trim();
            if (line.startsWith('id:')) evt.id = line.slice(3).trim();
          }
          if (evt.data || evt.name !== 'message') {
            events.push(evt);
            notify();
          }
        }
      }
    } catch { /* aborted or stream closed */ }
    closed = true;
    notify();
  }).catch(() => { signalHeaders(0); closed = true; notify(); });

  return {
    ready,
    events,
    isClosed: () => closed,
    waitFor(predicate, timeoutMs) {
      return new Promise((resolve) => {
        const existing = events.find(predicate);
        if (existing) { resolve(existing); return; }
        if (closed) { resolve(null); return; }
        const timer = setTimeout(() => { cleanup(); resolve(events.find(predicate) ?? null); }, timeoutMs);
        const waiter = () => {
          const hit = events.find(predicate);
          if (hit || closed) { clearTimeout(timer); cleanup(); resolve(hit ?? null); }
        };
        const cleanup = () => { const i = waiters.indexOf(waiter); if (i >= 0) waiters.splice(i, 1); };
        waiters.push(waiter);
      });
    },
    close() { controller.abort(); },
  };
}

async function main() {
  console.log(`Production smoke test against ${BASE}\n`);

  // 0. health (first call may cold-start a sleeping free instance)
  const started = Date.now();
  const health = await api('GET', '/health', null, undefined, {}, 90000);
  record('health endpoint', health.status === 200 && health.json?.status === 'UP', `HTTP ${health.status}, ${Date.now() - started} ms`);

  // 1. actors
  const actors = await api('POST', '/api/eval/actors', null,
    { riders: 1, restaurants: 1, customers: 2, near: { lat: LAT, lng: LNG }, rider_capacity: 1 });
  const rider = actors.json?.riders?.[0];
  const restaurant = actors.json?.restaurants?.[0];
  const customer = actors.json?.customers?.[0];
  const otherCustomer = actors.json?.customers?.[1];
  record('POST /api/eval/actors', actors.status === 200 && !!rider && !!restaurant && !!customer,
    `HTTP ${actors.status}, riders=${actors.json?.riders?.length}, restaurants=${actors.json?.restaurants?.length}, customers=${actors.json?.customers?.length}`);
  if (!rider || !restaurant || !customer) return finish();

  // 2. rider presence
  const ping = await api('POST', `/api/riders/${rider.id}/location`, rider.token, { lat: LAT, lng: LNG });
  record('POST /api/riders/:id/location', ping.status === 202, `HTTP ${ping.status}`);

  // 3. create order with Idempotency-Key
  const idemKey = `smoke-${crypto.randomUUID()}`;
  const orderBody = {
    restaurant_id: restaurant.id,
    delivery_lat: LAT + 0.01,
    delivery_lng: LNG + 0.01,
    items: [{ name: 'Tomato Dosa', quantity: 2, unit_price: 210 }],
  };
  const created = await api('POST', '/api/orders', customer.token, orderBody, { 'Idempotency-Key': idemKey });
  const order = created.json;
  record('POST /api/orders (201, server-side total)', created.status === 201 && order?.status === 'PLACED' && Number(order?.total) === 450,
    `HTTP ${created.status}, status=${order?.status}, total=${order?.total}`);

  // 4. idempotent replay
  const replay = await api('POST', '/api/orders', customer.token, orderBody, { 'Idempotency-Key': idemKey });
  record('Idempotency-Key replay returns original order', replay.status === 200 && replay.json?.id === order.id,
    `HTTP ${replay.status}, same_id=${replay.json?.id === order.id}`);

  // 5. same key, different payload
  const conflictBody = { ...orderBody, items: [{ name: 'Tomato Dosa', quantity: 3, unit_price: 210 }] };
  const conflict = await api('POST', '/api/orders', customer.token, conflictBody, { 'Idempotency-Key': idemKey });
  record('Idempotency-Key reuse with different payload rejected', conflict.status === 409 && conflict.json?.code === 'IDEMPOTENCY_KEY_REUSED',
    `HTTP ${conflict.status}, code=${conflict.json?.code}`);

  // 6. ownership + payment gate
  const foreign = await api('GET', `/api/orders/${order.id}`, otherCustomer.token);
  record('Other customer cannot read the order', foreign.status === 403, `HTTP ${foreign.status}`);
  const earlyAccept = await api('POST', `/api/orders/${order.id}/status`, restaurant.token, { status: 'ACCEPTED' });
  record('ACCEPTED before payment is rejected', earlyAccept.status === 409 && earlyAccept.json?.code === 'PAYMENT_REQUIRED',
    `HTTP ${earlyAccept.status}, code=${earlyAccept.json?.code}`);

  // 7. forged signature rejected
  const forgedBody = JSON.stringify({ id: `smoke-forged-${crypto.randomUUID()}`, type: 'payment.succeeded', data: { order_id: order.id, amount: 450 } });
  const forged = await api('POST', '/api/payments/webhook', null, forgedBody, { 'X-Signature': signWebhook(forgedBody, Math.floor(Date.now() / 1000) - 3600) });
  record('Stale-timestamp webhook rejected', forged.status === 401 && forged.json?.code === 'SIGNATURE_EXPIRED', `HTTP ${forged.status}, code=${forged.json?.code}`);

  // 8. valid signed webhook
  const eventId = `smoke-evt-${crypto.randomUUID()}`;
  const paid = await sendWebhook(order.id, order.total, eventId);
  record('Signed payment webhook processed', paid.status === 200 && paid.json?.status === 'processed', `HTTP ${paid.status}, status=${paid.json?.status}`);
  const afterPay = await api('GET', `/api/orders/${order.id}`, customer.token);
  record('Order payment_status = PAID', afterPay.json?.payment_status === 'PAID', `payment_status=${afterPay.json?.payment_status}`);

  // 9. replay of same event
  const replayWebhook = await sendWebhook(order.id, order.total, eventId);
  record('Replayed webhook is a duplicate, not reprocessed', replayWebhook.status === 200 && replayWebhook.json?.status === 'duplicate',
    `HTTP ${replayWebhook.status}, status=${replayWebhook.json?.status}`);

  // 10. restaurant transitions
  const accepted = await api('POST', `/api/orders/${order.id}/status`, restaurant.token, { status: 'ACCEPTED' });
  record('Restaurant accepts paid order', accepted.status === 200 && accepted.json?.status === 'ACCEPTED', `HTTP ${accepted.status}`);
  const ready = await api('POST', `/api/orders/${order.id}/status`, restaurant.token, { status: 'READY' });
  record('Restaurant marks READY (queues dispatch)', ready.status === 200 && ready.json?.status === 'READY', `HTTP ${ready.status}`);

  // 11. async dispatch -> rider offer
  const dispatchStarted = Date.now();
  const offer = await poll(async () => {
    const offers = await api('GET', `/api/riders/${rider.id}/offers`, rider.token);
    return offers.json?.offers?.[0] ?? null;
  }, 20000, 400);
  record('Dispatch worker offers the order to nearest rider', !!offer && offer.order_id === order.id,
    offer ? `offer_id=${offer.offer_id}, latency=${Date.now() - dispatchStarted} ms` : 'no offer within 20 s');

  // 12. accept offer
  const acceptedOffer = await api('POST', `/api/riders/${rider.id}/offers/${offer.offer_id}/accept`, rider.token);
  record('Rider accepts offer', acceptedOffer.status === 200 && acceptedOffer.json?.status === 'ACCEPTED' && !!acceptedOffer.json?.assignment_id,
    `HTTP ${acceptedOffer.status}, assignment=${acceptedOffer.json?.assignment_id ? 'created' : 'missing'}`);
  const afterAssign = await api('GET', `/api/orders/${order.id}`, customer.token);
  record('Order now carries rider_id', afterAssign.json?.rider_id === rider.id, `rider assigned=${afterAssign.json?.rider_id === rider.id}`);
  const offersAfter = await api('GET', `/api/riders/${rider.id}/offers`, rider.token);
  record('Offer list is empty after acceptance', (offersAfter.json?.offers ?? []).length === 0, `open offers=${(offersAfter.json?.offers ?? []).length}`);

  // 13. SSE tracking (headers are awaited with a hard bound so a stalled stream fails fast)
  const sse = openSse(order.id, customer.token);
  const sseStatus = await Promise.race([sse.ready, sleep(15000).then(() => 0)]);
  record('SSE stream opened (headers received)', sseStatus === 200, `HTTP ${sseStatus || 'timeout'}`);
  const snapshot = await sse.waitFor((e) => e.name === 'snapshot', 10000);
  record('SSE snapshot on connect', !!snapshot && snapshot.data.includes('"type":"snapshot"') && snapshot.data.includes('"rider_id"'),
    snapshot ? `id=${snapshot.id}, bytes=${snapshot.data.length}` : 'no snapshot');

  await api('POST', `/api/riders/${rider.id}/location`, rider.token, { lat: LAT + 0.012, lng: LNG + 0.012 });
  const location = await sse.waitFor((e) => e.name === 'location', 10000);
  const eta = await sse.waitFor((e) => e.name === 'eta', 10000);
  record('SSE location event on rider ping', !!location && location.data.includes('"rider_id"'), location ? `id=${location.id}` : 'none');
  record('SSE ETA event with method label', !!eta && eta.data.includes('eta_seconds') && eta.data.includes('straight_line_distance/assumed_speed'),
    eta ? `id=${eta.id}` : 'none');

  // 14. pickup + delivery
  const pickedUp = await api('POST', `/api/orders/${order.id}/status`, rider.token, { status: 'PICKED_UP' });
  record('Rider marks PICKED_UP', pickedUp.status === 200 && pickedUp.json?.status === 'PICKED_UP', `HTTP ${pickedUp.status}`);
  const pickedUpEvent = await sse.waitFor((e) => e.data.includes('"status":"PICKED_UP"'), 8000);
  record('SSE status event for PICKED_UP', !!pickedUpEvent, pickedUpEvent ? `id=${pickedUpEvent.id}` : 'none');

  const delivered = await api('POST', `/api/orders/${order.id}/status`, rider.token, { status: 'DELIVERED' });
  record('Rider marks DELIVERED', delivered.status === 200 && delivered.json?.status === 'DELIVERED', `HTTP ${delivered.status}`);
  const deliveredEvent = await sse.waitFor((e) => e.data.includes('"status":"DELIVERED"'), 8000);
  record('SSE status event for DELIVERED', !!deliveredEvent, deliveredEvent ? `id=${deliveredEvent.id}` : 'none');
  await sleep(800);
  record('SSE stream closes after terminal state', sse.isClosed(), `closed=${sse.isClosed()}`);
  sse.close();

  // 15. support (grounded)
  const support = await api('POST', '/api/support/ask', customer.token, { order_id: order.id, question: 'Where is my order?' }, {}, 30000);
  record('POST /api/support/ask answers from tools', support.status === 200 && typeof support.json?.answer === 'string' && (support.json?.tools_used ?? []).length > 0,
    `HTTP ${support.status}, source=${support.json?.source}, tools=${(support.json?.tools_used ?? []).join(',')}`);

  // 16. final state
  const finalOrder = await api('GET', `/api/orders/${order.id}`, customer.token);
  record('Order ends DELIVERED (and delivered_at set)', finalOrder.json?.status === 'DELIVERED' && !!finalOrder.json?.delivered_at,
    `status=${finalOrder.json?.status}`);

  // 17. terminal transition rejected
  const afterTerminal = await api('POST', `/api/orders/${order.id}/status`, rider.token, { status: 'CANCELLED' });
  record('Terminal order rejects further transitions', afterTerminal.status === 409, `HTTP ${afterTerminal.status}`);

  finish();
}

function finish() {
  const failed = results.filter((r) => !r.ok);
  console.log(`\n${results.length - failed.length}/${results.length} checks passed`);
  if (failed.length) {
    console.log('Failed checks:');
    failed.forEach((f) => console.log(`  - ${f.name} (${f.detail})`));
    process.exitCode = 1;
  }
}

main().catch((err) => { console.error('Smoke test crashed:', err.message); process.exit(2); });
