#!/usr/bin/env node
// Tomato Live simulator.
//   node simulator/simulate.mjs
//   BASE_URL=https://your-app ORDERS=300 RIDERS=100 DURATION_SEC=120 node simulator/simulate.mjs
// Creates riders that ping, accept offers and deliver; creates, pays and readies orders;
// then checks for double assignment, capacity violations and undelivered orders.
import { createHmac, randomUUID } from 'node:crypto';

const cfg = {
  base: (process.env.BASE_URL || 'http://localhost:8080').replace(/\/$/, ''),
  orders: +(process.env.ORDERS || 200),
  riders: +(process.env.RIDERS || 100),
  restaurants: +(process.env.RESTAURANTS || 10),
  customers: +(process.env.CUSTOMERS || 50),
  capacity: +(process.env.CAPACITY || 2),
  durationMs: +(process.env.DURATION_SEC || 120) * 1000,
  pingMs: +(process.env.PING_MS || 5000),
  tripMs: +(process.env.TRIP_MS || 12000),
  secret: process.env.WEBHOOK_SECRET || 'whsec_aiopen_r2_test',
  admin: {
    email: process.env.ADMIN_EMAIL || 'admin@tomato.local',
    password: process.env.ADMIN_PASSWORD || 'admin12345',
  },
  center: { lat: 22.5726, lng: 88.3639 },
};

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const rand = (a, b) => a + Math.random() * (b - a);
const pct = (arr, p) => {
  if (!arr.length) return null;
  const s = [...arr].sort((a, b) => a - b);
  return s[Math.min(s.length - 1, Math.floor((p / 100) * s.length))];
};

const stats = {
  http: {}, created: 0, createFailed: 0, paid: 0, ready: 0, delivered: 0, failed: 0,
  idempotentOk: 0, idempotentBad: 0, replayRejected: 0, forgedRejected: 0,
};
const orders = new Map();       // orderId -> { readyAt, assignedAt, deliveredAt }
const acceptedBy = new Map();   // orderId -> Set(riderId) for every accept that returned 200
let running = true;


async function api(method, path, { token, body, raw, headers, timeoutMs = 30000 } = {}) {
  const h = { ...(headers || {}) };
  if (token) h.Authorization = `Bearer ${token}`;
  let payload;
  if (raw !== undefined) payload = raw;
  else if (body !== undefined) {
    payload = JSON.stringify(body);
    h['Content-Type'] = 'application/json';
  }

  const key = `${method} ${path.replace(/[0-9a-f]{8}-[0-9a-f-]{27}/g, ':id')}`;

  try {
    const res = await fetch(cfg.base + path, {
      method,
      headers: h,
      body: payload,
      signal: AbortSignal.timeout(timeoutMs),
    });

    const responseText = await res.text();
    let json = null;
    try {
      json = JSON.parse(responseText);
    } catch {
      // Not JSON
    }

    stats.http[`${key} ${res.status}`] =
      (stats.http[`${key} ${res.status}`] || 0) + 1;

    return { status: res.status, json };
  } catch (err) {
    console.error(`NETWORK ERROR ${method} ${path}:`, err?.name, err?.message);
    stats.http[`${key} NETWORK_ERROR`] =
      (stats.http[`${key} NETWORK_ERROR`] || 0) + 1;

    return { status: 0, json: null };
  }
}

function signedWebhook(orderId, amount, eventId, secret = cfg.secret) {
  const raw = JSON.stringify({ id: eventId, type: 'payment.succeeded', data: { order_id: orderId, amount } });
  const t = Math.floor(Date.now() / 1000);
  const v1 = createHmac('sha256', secret).update(`${t}.${raw}`).digest('hex');
  return api('POST', '/api/payments/webhook', {
    raw, headers: { 'Content-Type': 'application/json', 'X-Signature': `t=${t},v1=${v1}` },
  });
}

function jitter(c, km) {
  const d = km * Math.sqrt(Math.random());
  const a = Math.random() * 2 * Math.PI;
  return {
    lat: c.lat + (d * Math.cos(a)) / 111.32,
    lng: c.lng + (d * Math.sin(a)) / (111.32 * Math.cos((c.lat * Math.PI) / 180)),
  };
}
const lerp = (a, b, t) => ({ lat: a.lat + (b.lat - a.lat) * t, lng: a.lng + (b.lng - a.lng) * t });

class Rider {
  constructor(actor) {
    this.id = actor.id;
    this.token = actor.token;
    this.pos = jitter(cfg.center, 1.5);
    this.queue = [];
    this.load = 0;
    this.maxLoad = 0;
    this.tried = new Set();
  }

  start() {
    this.ping();
    this.pingTimer = setInterval(() => this.ping(), cfg.pingMs);
    this.pollTimer = setInterval(() => this.poll(), 1000);
    this.work();
  }

  stop() {
    clearInterval(this.pingTimer);
    clearInterval(this.pollTimer);
  }

  ping() {
    return api('POST', `/api/riders/${this.id}/location`, {
      token: this.token, body: { lat: this.pos.lat, lng: this.pos.lng },
    });
  }

  async poll() {
    const r = await api('GET', `/api/riders/${this.id}/offers`, { token: this.token });
    for (const o of r.json?.offers ?? []) {
      if (this.tried.has(o.offer_id)) continue;
      this.tried.add(o.offer_id);
      this.accept(o);
    }
  }

  async accept(o) {
    await sleep(rand(0, 1500));   // a rider thinking about it
    if (!orders.has(o.order_id)) return;
    const r = await api('POST', `/api/riders/${this.id}/offers/${o.offer_id}/accept`, { token: this.token });
    if (r.status !== 200) return;   // 409 (full) and 410 (expired) are normal under load
    if (!acceptedBy.has(o.order_id)) acceptedBy.set(o.order_id, new Set());
    acceptedBy.get(o.order_id).add(this.id);
    const rec = orders.get(o.order_id);
    if (rec && !rec.assignedAt) rec.assignedAt = Date.now();
    this.load++;
    this.maxLoad = Math.max(this.maxLoad, this.load);
    this.queue.push(o.order_id);
  }

  async work() {
    while (running) {
      const orderId = this.queue.shift();
      if (!orderId) { await sleep(300); continue; }
      await this.deliver(orderId);
    }
  }

  async deliver(orderId) {
    await sleep(rand(1500, 3500));   // ride to the restaurant and wait for the food
    const info = await api('GET', `/api/orders/${orderId}`, { token: this.token });
    const dest = { lat: info.json?.delivery_lat, lng: info.json?.delivery_lng };
    const picked = await api('POST', `/api/orders/${orderId}/status`, { token: this.token, body: { status: 'PICKED_UP' } });
    if (picked.status !== 200 || dest.lat == null) { this.load--; stats.failed++; return; }

    const steps = Math.max(1, Math.round(cfg.tripMs / 1000));
    const from = { ...this.pos };
    for (let i = 1; i <= steps && running; i++) {
      this.pos = lerp(from, dest, i / steps);   // pings pick this up every PING_MS
      await sleep(1000);
    }
    const done = await api('POST', `/api/orders/${orderId}/status`, {
      token: this.token,
      body: { status: 'DELIVERED' }
    });

    this.load--;

    if (done.status === 200) {
      stats.delivered++;
      const rec = orders.get(orderId);
      if (rec) rec.deliveredAt = Date.now();
    } else {
      stats.failed++;
    }
  }
}

async function runOrder(i, actors) {
  const customer = actors.customers[i % actors.customers.length];
  const restaurant = actors.restaurants[i % actors.restaurants.length];
  const key = randomUUID();
  const req = {
    token: customer.token,
    headers: { 'Idempotency-Key': key },
    body: { restaurant_id: restaurant.id, items: [{ name: 'Biryani', quantity: 1 + (i % 3), price: 180 }] },
  };

  const res = await api('POST', '/api/orders', req);
  if (res.status !== 201) { stats.createFailed++; return; }
  const { id, total } = res.json;
  stats.created++;
  orders.set(id, {});

  if (i % 10 === 0) {   // idempotency probe: same key again must return the same order
    const again = await api('POST', '/api/orders', req);
    if (again.status === 201 && again.json?.id === id) stats.idempotentOk++; else stats.idempotentBad++;
  }

  const pay = await signedWebhook(id, total, `evt_${id}`);
  if (pay.status !== 200) { stats.failed++; return; }
  stats.paid++;
  if (i % 7 === 0) {    // replay probe
    const replay = await signedWebhook(id, total, `evt_${id}`);
    if (replay.json?.result === 'duplicate') stats.replayRejected++;
  }

  await sleep(rand(1000, 4000));   // the kitchen cooks
  const ready = await api('POST', `/api/orders/${id}/status`, { token: restaurant.token, body: { status: 'READY' } });
  if (ready.status === 200) { stats.ready++; orders.get(id).readyAt = Date.now(); }
  else stats.failed++;
}


async function main() {
  console.log(`Simulating ${cfg.orders} orders and ${cfg.riders} riders over ${cfg.durationMs / 1000}s against ${cfg.base}`);

  // Wait for the server to become healthy (up to approximately 90 seconds)
  let healthy = false;

  for (let i = 0; i < 18 && !healthy; i++) {
    const health = await api('GET', '/actuator/health', {
      timeoutMs: 10000,
    });

    healthy = health.status === 200;

    if (!healthy) {
      console.log(`Waiting for server health... ${i + 1}/18`);
      await sleep(5000);
    }
  }

  if (!healthy) {
    console.error('Server did not become healthy');
    process.exit(2);
  }

  // Create test actors
  const a = await api('POST', '/api/eval/actors', {
    timeoutMs: 90000,
    body: {
      riders: cfg.riders,
      restaurants: cfg.restaurants,
      customers: cfg.customers,
      near: cfg.center,
      rider_capacity: cfg.capacity,
    },
  });

  if (a.status !== 200) {
    console.error('Eval hook failed (is EVAL_ENABLED=true?):', a.status, a.json);
    process.exit(2);
  }

  const actors = a.json;


  const login = await api('POST', '/api/auth/login', { body: cfg.admin });
  const adminToken = login.json?.token;
  if (!adminToken) console.warn('Admin login failed: final verification will be skipped');

  // A forged webhook must be rejected
  const forged = await signedWebhook(randomUUID(), 100, 'evt_forged', 'definitely-not-the-secret');
  if (forged.status === 401) stats.forgedRejected++;

  const riders = actors.riders.map((r) => new Rider(r));
  riders.forEach((r) => r.start());
  await sleep(1500);   // let the first pings land

  const t0 = Date.now();
  const progress = setInterval(() => {
    console.log(`[${Math.round((Date.now() - t0) / 1000)}s] created=${stats.created} paid=${stats.paid} ready=${stats.ready} delivered=${stats.delivered} failed=${stats.failed}`);
  }, 10000);

  const jobs = [];
  for (let i = 0; i < cfg.orders; i++) {
    jobs.push(sleep((i * cfg.durationMs) / cfg.orders + rand(0, 200)).then(() => runOrder(i, actors)));
  }
  await Promise.all(jobs);

  const deadline = Date.now() + 240000;
  while (Date.now() < deadline && stats.delivered + stats.failed + stats.createFailed < cfg.orders) await sleep(1000);

  running = false;
  riders.forEach((r) => r.stop());
  clearInterval(progress);
  await sleep(1500);

  // ---- verification
  let finalDelivered = 0;
  const notDelivered = [];
  if (adminToken) {
    const ids = [...orders.keys()];
    for (let i = 0; i < ids.length; i += 20) {
      const batch = await Promise.all(ids.slice(i, i + 20).map((id) =>
        api('GET', `/api/orders/${id}`, { token: adminToken })));
      batch.forEach((r, k) => {
        if (r.json?.status === 'DELIVERED') finalDelivered++;
        else notDelivered.push(`${ids[i + k]}:${r.json?.status ?? r.status}`);
      });
    }
  }
  const doubleAssigned = [...acceptedBy.entries()].filter(([, s]) => s.size > 1);
  const maxLoad = Math.max(0, ...riders.map((r) => r.maxLoad));
  const assignMs = [...orders.values()].filter((o) => o.readyAt && o.assignedAt).map((o) => o.assignedAt - o.readyAt);

  console.log('\n================ RESULT ================');
  console.log(`orders created        ${stats.created}/${cfg.orders}`);
  console.log(`payments processed    ${stats.paid}`);
  console.log(`orders delivered      ${stats.delivered}${adminToken ? ` (server confirms ${finalDelivered})` : ''}`);
  console.log(`failed                ${stats.failed + stats.createFailed}`);
  console.log(`time to assign        p50=${pct(assignMs, 50)}ms  p95=${pct(assignMs, 95)}ms  max=${pct(assignMs, 100)}ms`);
  console.log(`double assignments    ${doubleAssigned.length}`);
  console.log(`max rider load seen   ${maxLoad} (capacity ${cfg.capacity})`);
  console.log(`idempotent retries    ok=${stats.idempotentOk} bad=${stats.idempotentBad}`);
  console.log(`webhook replays/forgery rejected  ${stats.replayRejected} / ${stats.forgedRejected}`);
  const odd = Object.entries(stats.http).filter(([k]) => !/ (200|201)$/.test(k));
  if (odd.length) {
    console.log('non-2xx responses:');
    odd.sort().forEach(([k, n]) => console.log(`   ${String(n).padStart(5)}  ${k}`));
  }
  if (notDelivered.length) console.log('not delivered (first 5):', notDelivered.slice(0, 5));

  const ok = doubleAssigned.length === 0
    && maxLoad <= cfg.capacity
    && stats.idempotentBad === 0
    && stats.delivered === cfg.orders
    && (!adminToken || finalDelivered === cfg.orders);
  console.log(ok ? '\nPASS' : '\nFAIL');
  process.exit(ok ? 0 : 1);
}

main().catch((e) => { console.error(e); process.exit(2); });