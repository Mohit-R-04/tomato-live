#!/usr/bin/env node
// Keeps a free Render instance warm from any always-on machine (laptop, Raspberry Pi, cron).
// The GitHub Actions workflow (.github/workflows/keep-alive.yml) already does this in the
// cloud; this script is the local fallback / alternative.
//
//   node scripts/keep-alive.mjs                                  # ping every 10 min forever
//   node scripts/keep-alive.mjs --once                           # one ping (for cron / Task Scheduler)
//   node scripts/keep-alive.mjs --url=https://x.onrender.com --interval=600
//
// Exit code is 0 when /health returned 200, 1 otherwise (so cron can alert).

const args = Object.fromEntries(
  process.argv.slice(2).filter((a) => a.startsWith('--')).map((a) => {
    const [k, v] = a.replace(/^--/, '').split('=');
    return [k, v === undefined ? true : v];
  }),
);

const url = (args.url || process.env.APP_URL || 'https://tomato-live-6udm.onrender.com').replace(/\/$/, '');
const intervalSeconds = Number(args.interval || 600);
const once = Boolean(args.once);

async function ping() {
  const started = Date.now();
  try {
    const res = await fetch(`${url}/health`, { signal: AbortSignal.timeout(90_000) });
    const ms = Date.now() - started;
    let body = '';
    try { body = (await res.text()).slice(0, 80); } catch { /* ignore */ }
    console.log(`${new Date().toISOString()}  HTTP ${res.status}  ${ms} ms  ${body}`);
    return res.status === 200;
  } catch (err) {
    console.log(`${new Date().toISOString()}  ERROR ${err.name}: ${err.message}`);
    return false;
  }
}

if (once) {
  process.exit((await ping()) ? 0 : 1);
}

console.log(`keep-alive: pinging ${url}/health every ${intervalSeconds}s (Ctrl+C to stop)`);
let stopping = false;
process.on('SIGINT', () => { stopping = true; process.exit(0); });
while (!stopping) {
  await ping();
  await new Promise((r) => setTimeout(r, intervalSeconds * 1000));
}
