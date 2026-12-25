#!/usr/bin/env node
/**
 * Tomato Live load simulator (Good-to-have G2).
 *
 * Creates real actors through POST /api/eval/actors (so the target must run with EVAL_MODE=true),
 * moves riders every 5 seconds, places orders, pays them through signed webhooks, drives the
 * restaurant transitions and has riders accept offers, pick up and deliver.
 *
 * Usage:
 *   node scripts/simulate.mjs http://localhost:8080 --orders=200 --riders=100 --duration=120
 *
 * Env: PAYMENT_WEBHOOK_SECRET (default whsec_aiopen_r2_test)
 */
import crypto from 'node:crypto';

const args = process.argv.slice(2);
const baseUrl = (args.find((a) => a.startsWith('http')) || 'http://localhost:8080').replace(/\/$/, '');
const opt = (name, fallback) => {
  const found = args.find((a) => a.startsWith(`--${name}=`));
  return found ? Number(found.split('=')[1]) : fallback;
};
const ORDERS = opt('orders', 200);
const RIDERS = opt('riders', 100);
const RESTAURANTS = opt('restaurants', 5);
const CUSTOMERS = opt('customers', 20);
const CAPACITY = opt('capacity', 2);
const DURATION_S = opt('duration', 120);
const SECRET = process.env.PAYMENT_WEBHOOK_SECRET || 'whsec_aiopen_r2_test';
const NEAR = { lat: opt('lat', 13.0827), lng: opt('lng', 80.2707) };

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const rnd = (n) => (Math.random() * 2 - 1) * n;

async function api(method, path, token, body, extraHeaders = {}) {
  const headers = { 'Content-Type': 'application/json', ...extraHeaders };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(baseUrl + path, {
    method,
    headers,
    body: body === undefined ? undefined : typeof body === 'string' ? body : JSON.stringify(body),
  });
  const text = await res.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* not json */ }
  return { status: res.status, json, text };
}

function signedWebhook(orderId, amount, eventId) {
  const body = JSON.stringify({ id: eventId, type: 'payment.succeeded', data: { order_id: orderId, amount } });
  const t = Math.floor(Date.now() / 1000);
  const v1 = crypto.createHmac('sha256', SECRET).update(`${t}.${body}`).digest('hex');
  return { body, signature: `t=${t},v1=${v1}` };
}

async function main() {
  console.log(`Simulating ${ORDERS} orders, ${RIDERS} moving riders over ${DURATION_S}s against ${baseUrl}`);
  const actors = await api('POST', '/api/eval/actors', null, {
    riders: RIDERS, restaurants: RESTAURANTS, customers: CUSTOMERS, near: NEAR, rider_capacity: CAPACITY,
  });
  if (actors.status !== 200) throw new Error(`eval actors failed: ${actors.status} ${actors.text}`);

  const riders = actors.json.riders.map((r, i) => ({
    ...r,
    lat: NEAR.lat + ((i % 10) - 4.5) * 0.004,
    lng: NEAR.lng + (Math.floor(i / 10) - 4.5) * 0.004,
  }));
  const restaurants = actors.json.restaurants;
  const customers = actors.json.customers;

  for (const r of riders) {
    await api('POST', `/api/riders/${r.id}/location`, r.token, { lat: r.lat, lng: r.lng });
  }

  let running = true;
  const stats = { offersSeen: 0, accepted: 0, lateRejects: 0, pings: 0 };
  const readyAt = new Map();
  const assignedAt = new Map();

  // --- riders: ping every 5 s, accept offers, finish quickly so capacity recycles ---
  const riderLoops = riders.map(async (rider) => {
    let lastPing = 0;
    while (running) {
      try {
        const now = Date.now();
        if (now - lastPing >= 5000) {
          rider.lat += rnd(0.0006);
          rider.lng += rnd(0.0006);
          await api('POST', `/api/riders/${rider.id}/location`, rider.token, { lat: rider.lat, lng: rider.lng });
          stats.pings++;
          lastPing = now;
        }
        const offers = await api('GET', `/api/riders/${rider.id}/offers`, rider.token);
        for (const offer of offers.json?.offers ?? []) {
          stats.offersSeen++;
          const res = await api('POST', `/api/riders/${rider.id}/offers/${offer.offer_id}/accept`, rider.token);
          if (res.status === 200) {
            stats.accepted++;
            if (!assignedAt.has(offer.order_id)) assignedAt.set(offer.order_id, Date.now());
            await api('POST', `/api/orders/${offer.order_id}/status`, rider.token, { status: 'PICKED_UP' });
            await api('POST', `/api/orders/${offer.order_id}/status`, rider.token, { status: 'DELIVERED' });
          } else {
            stats.lateRejects++;
          }
        }
      } catch (err) {
        // transient errors must not kill a simulated rider
      }
      await sleep(250 + Math.random() * 400);
    }
  });

  // --- order producer, paced across the window ---
  const produced = [];
  const ownerToken = new Map();
  // Detector: continuously polls still-unassigned orders (concurrently, each with its owner's token)
  // so measured latency is the dispatch latency plus at most one 250 ms sweep, not the drain time.
  let detecting = true;
  const detector = (async () => {
    while (detecting) {
      const pending = produced.filter((id) => !assignedAt.has(id));
      await Promise.all(pending.map(async (id) => {
        try {
          const res = await api('GET', `/api/orders/${id}`, ownerToken.get(id));
          if (res.json?.rider_id && !assignedAt.has(id)) assignedAt.set(id, Date.now());
        } catch { /* transient error: next sweep retries */ }
      }));
      await sleep(250);
    }
  })();
  const start = Date.now();
  for (let i = 0; i < ORDERS; i++) {
    const due = start + (i * DURATION_S * 1000) / ORDERS;
    if (due > Date.now()) await sleep(due - Date.now());
    const restaurant = restaurants[i % restaurants.length];
    const customer = customers[i % customers.length];
    const created = await api('POST', '/api/orders', customer.token, {
      restaurant_id: restaurant.id,
      delivery_lat: NEAR.lat + rnd(0.01),
      delivery_lng: NEAR.lng + rnd(0.01),
      items: [{ name: 'Tomato Dosa', quantity: 2, unit_price: 210 }],
    }, { 'Idempotency-Key': `sim-${i}-${Date.now()}` });
    if (created.status !== 201) continue;
    const order = created.json;
    const { body, signature } = signedWebhook(order.id, order.total, `sim-evt-${order.id}`);
    await api('POST', '/api/payments/webhook', null, body, { 'X-Signature': signature });
    await api('POST', `/api/orders/${order.id}/status`, restaurant.token, { status: 'ACCEPTED' });
    const ready = await api('POST', `/api/orders/${order.id}/status`, restaurant.token, { status: 'READY' });
    if (ready.status === 200) {
      readyAt.set(order.id, Date.now());
      ownerToken.set(order.id, customer.token);
      produced.push(order.id);
    }
  }

  // --- drain: wait until the detector has seen every produced order assigned (or 25 s) ---
  const drainDeadline = Date.now() + 25_000;
  while (Date.now() < drainDeadline && produced.some((id) => !assignedAt.has(id))) {
    await sleep(250);
  }
  detecting = false;
  await detector;
  running = false;
  await Promise.allSettled(riderLoops);

  const latencies = produced.filter((id) => assignedAt.has(id))
    .map((id) => assignedAt.get(id) - readyAt.get(id))
    .sort((a, b) => a - b);
  const pct = (p) => (latencies.length ? latencies[Math.min(latencies.length - 1, Math.ceil((p / 100) * latencies.length) - 1)] : 0);
  console.log(JSON.stringify({
    orders_created: produced.length,
    assigned: latencies.length,
    unassigned: produced.length - latencies.length,
    dispatch_latency_ms: { p50: pct(50), p95: pct(95), p99: pct(99) },
    rider_activity: stats,
  }, null, 2));
}

main().catch((err) => { console.error(err); process.exit(1); });
