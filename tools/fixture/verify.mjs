#!/usr/bin/env node
// 실제 안드로이드(redroid 컨테이너)에서 Iris-EX 를 띄워, 가짜 카카오톡 데이터로 동작을 확인합니다.
//
//   node tools/fixture/verify.mjs --apk output/Iris-EX.apk [--samples 200] [--only auth,realtime,…] [--json 결과.json]
//
// 미리 필요한 것: docker 컨테이너 `iris-fixture` (redroid 14, 포트는 열지 않음). 만드는 법은 docs/VERIFICATION.md.
// 이 스크립트는 컨테이너 안의 /data/data/com.kakao.talk 을 지우고 새로 만듭니다. 진짜 카카오톡이 깔린 곳에서는
// 실행을 거부합니다. 토큰 값은 어디에도 출력하지 않습니다.
import { spawnSync } from 'node:child_process';
import { createHash, randomInt } from 'node:crypto';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { Android, FIXTURE_DIR } from './lib/android.mjs';
import { Daemon } from './lib/daemon.mjs';
import { assertFixtureTarget, installEmptyFixture, installFixture, removeFixture } from './lib/fixture.mjs';
import { encrypt } from './lib/kakao-crypt.mjs';
import { openWebSocket, request } from './lib/net.mjs';
import { BOT, DATA_DIR, DB_DIR, ROOMS, USERS, insertMessageSql } from './lib/schema.mjs';

const SECTIONS = ['start', 'auth', 'realtime', 'burst', 'journal', 'polling', 'mirror', 'tls', 'api', 'dashboard', 'reply', 'missing'];

const argv = process.argv.slice(2);
const option = (name, fallback) => {
  const i = argv.indexOf(name);
  return i >= 0 ? argv[i + 1] : fallback;
};
const apk = option('--apk');
const samples = Number(option('--samples', '200'));
const only = option('--only')?.split(',') ?? SECTIONS;
const jsonOut = option('--json');
const container = process.env.IRIS_FIXTURE_CONTAINER || 'iris-fixture';
if (!apk || !existsSync(apk) || only.some((s) => !SECTIONS.includes(s))) {
  console.error(`사용법: verify.mjs --apk <Iris-EX.apk> [--samples N] [--only ${SECTIONS.join(',')}] [--json 파일]`);
  process.exit(2);
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const host = (cmd, args, input) => {
  const r = spawnSync(cmd, args, { encoding: 'utf8', input });
  return { ok: r.status === 0, code: r.status, out: (r.stdout || '').trim(), err: (r.stderr || '').trim(), missing: r.error?.code === 'ENOENT' };
};

const android = new Android();
const address = process.env.IRIS_FIXTURE_HOST
  || host('docker', ['inspect', '-f', '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}', container]).out;
if (!address) {
  console.error(`컨테이너 ${container} 의 주소를 알 수 없습니다. 컨테이너가 켜져 있는지 확인하거나 IRIS_FIXTURE_HOST 를 주세요.`);
  process.exit(2);
}
const daemon = new Daemon(android, address);
const DB = `${DB_DIR}/KakaoTalk.db`;
const runId = `fx${Date.now().toString(36)}`;

const report = { meta: {}, checks: [], measurements: {}, observations: {} };
let failures = 0;
let section = '';
function check(name, ok, detail = '') {
  report.checks.push({ section, name, ok: !!ok, detail: String(detail) });
  if (!ok) failures++;
  console.log(`  ${ok ? '[확인]' : '[실패]'} ${name}${detail ? ` — ${detail}` : ''}`);
}
function note(key, value) {
  report.observations[key] = value;
  console.log(`  [기록] ${key}: ${typeof value === 'string' ? value : JSON.stringify(value)}`);
}

const auth = () => ({ 'X-Iris-Token': daemon.token() });
// TLS 시나리오에서 인증서 지문을 확인한 뒤에는 그 지문으로 고정합니다 — 다른 인증서가 나오면 요청이 실패합니다.
let pinned;
const api = (path, init = {}) => request(daemon.base + path, { pin: pinned, ...init, headers: { ...auth(), ...(init.headers || {}) } });
const info = async () => (await api('/ex/info')).json;

function stats(values) {
  const sorted = [...values].sort((a, b) => a - b);
  const at = (p) => sorted[Math.min(sorted.length - 1, Math.ceil(p * sorted.length) - 1)];
  const round = (v) => Math.round(v * 100) / 100;
  return {
    n: sorted.length,
    min: round(sorted[0]),
    p50: round(at(0.5)),
    p95: round(at(0.95)),
    p99: round(at(0.99)),
    max: round(sorted[sorted.length - 1]),
    mean: round(sorted.reduce((a, b) => a + b, 0) / sorted.length),
  };
}

/** /ws 에 붙어 프레임을 모읍니다. */
async function subscribe() {
  const frames = [];
  const waiters = new Map();
  const ws = await openWebSocket(`${daemon.wsBase}/ws`, {
    headers: auth(),
    pin: pinned,
    onMessage(text, at) {
      const frame = JSON.parse(text);
      frames.push({ frame, at });
      waiters.get(frame.msg)?.(at);
    },
  });
  return {
    ws,
    frames,
    /** msg 가 text 인 프레임이 올 때까지 기다립니다. 안 오면 null. */
    waitFor(text, timeoutMs) {
      const seen = frames.find((f) => f.frame.msg === text);
      if (seen) return Promise.resolve(seen.at);
      return new Promise((resolve) => {
        const timer = setTimeout(() => { waiters.delete(text); resolve(null); }, timeoutMs);
        waiters.set(text, (at) => { clearTimeout(timer); waiters.delete(text); resolve(at); });
      });
    },
  };
}

/**
 * 한 건씩 넣으면서 "커밋이 끝난 시각 → /ws 프레임이 도착한 시각"을 잽니다.
 * 넣는 간격을 무작위로 해서 폴링 주기와 우연히 맞물리지 않게 합니다.
 */
async function measureLatency(label, count, { synchronous } = {}) {
  const sub = await subscribe();
  const writer = android.openWriter(DB);
  // 앱마다 커밋할 때 fsync 를 하는지가 다릅니다 (PRAGMA synchronous). 지정하지 않으면 sqlite3 기본값(FULL).
  if (synchronous) await writer.run(`PRAGMA synchronous=${synchronous};`);
  const fromAck = [];
  const fromSend = [];
  const commit = [];
  let lost = 0;
  let wrongText = 0;
  let frameBeforeAck = 0;
  for (let i = 0; i < count; i++) {
    const text = `${runId}-${label}-${i} 지연 측정`;
    const plain = i % 10 === 9; // 열 건에 한 건은 암호화하지 않은 행
    const { sentAt, ackAt } = await writer.run(
      insertMessageSql({ room: ROOMS.group.id, user: USERS[i % USERS.length].id, text, enc: plain ? 0 : 31 })
    );
    const at = await sub.waitFor(text, 5000);
    if (at === null) {
      lost++;
      if (sub.frames.length > i - lost) wrongText++;
    } else {
      // 두 시각 모두 이 프로세스의 같은 시계(hrtime)로 잽니다. sqlite3 의 "끝났다"는 답이 파이프를 건너오는 동안
      // 프레임이 먼저 도착하면 음수가 되는데, 그때는 0 으로 두고 몇 번이었는지 따로 셉니다.
      if (at < ackAt) frameBeforeAck++;
      fromAck.push(Math.max(0, Number(at - ackAt) / 1e6));
      fromSend.push(Number(at - sentAt) / 1e6);
    }
    commit.push(Number(ackAt - sentAt) / 1e6);
    await sleep(randomInt(120, 300));
  }
  await writer.close();
  sub.ws.close();
  const result = { samples: count, lost, frame_before_ack: frameBeforeAck, commit_to_frame_ms: stats(fromAck), insert_sent_to_frame_ms: stats(fromSend), writer_commit_ms: stats(commit) };
  report.measurements[label] = result;
  const s = result.commit_to_frame_ms;
  check(`${label}: ${count}건 모두 도착하고 내용이 원문과 같음`, lost === 0 && wrongText === 0, `유실 ${lost}`);
  console.log(`  [측정] ${label}: 커밋→프레임 p50 ${s.p50}ms · p95 ${s.p95}ms · max ${s.max}ms (n=${s.n}) · 쓰는 쪽 커밋 p50 ${result.writer_commit_ms.p50}ms`);
  return result;
}

/** 한꺼번에 여러 건을 넣고, 빠짐·순서·중복을 봅니다. */
async function burst(label, count, singleTransaction) {
  const sub = await subscribe();
  const writer = android.openWriter(DB);
  const texts = Array.from({ length: count }, (_, i) => `${runId}-${label}-${i}`);
  let sql = texts
    .map((text, i) => insertMessageSql({ room: ROOMS.open.id, user: USERS[i % USERS.length].id, text }, { bare: singleTransaction }))
    .join('\n');
  if (singleTransaction) sql = `BEGIN IMMEDIATE;\n${sql}\nCOMMIT;`;
  const began = Date.now();
  await writer.run(sql);
  const wrote = Date.now() - began;
  const deadline = Date.now() + 20_000;
  const mine = () => sub.frames.filter((f) => f.frame.msg.startsWith(`${runId}-${label}-`));
  while (mine().length < count && Date.now() < deadline) await sleep(50);
  await sleep(1500); // 뒤늦게 오는 중복이 있는지 조금 더 봅니다
  const got = mine().map((f) => f.frame);
  const ids = got.map((f) => Number(f.json._id));
  const inOrder = ids.every((id, i) => i === 0 || id > ids[i - 1]) && got.every((f, i) => f.msg === texts[i]);
  const unique = new Set(ids).size === ids.length;
  await writer.close();
  sub.ws.close();
  report.measurements[label] = { inserted: count, received: got.length, in_order: inOrder, unique, write_ms: wrote, single_transaction: singleTransaction };
  check(`${label}: ${count}건 중 ${got.length}건 도착`, got.length === count, `쓰는 데 ${wrote}ms`);
  check(`${label}: 순서 유지, 중복 없음`, inOrder && unique);
}

async function restart(env, journal) {
  daemon.stop();
  if (journal) installFixture(android, { journal });
  return daemon.start(env);
}

// ── 시나리오 ─────────────────────────────────────────────────────────────

const scenarios = {
  async start() {
    const ms = await restart({}, 'wal');
    const log = daemon.log();
    note('daemon_start_ms', ms);
    check('app_process 로 데몬이 뜸', daemon.alive());
    check('기동 로그에 예외 없음', !/Exception|Iris Error|FATAL/.test(log), log.split('\n').filter((l) => /Exception|Error/.test(l)).slice(0, 3).join(' | '));
    check('봇 ID 를 chat_logs 에서 알아냄', log.includes(`KakaoDB: bot user_id = ${BOT.id}`));
    const health = await request(`${daemon.base}/healthz`);
    check('/healthz 는 토큰 없이 200 "ok"', health.status === 200 && health.body === 'ok');
  },

  async auth() {
    daemon.stop();
    android.must(`rm -f '${FIXTURE_DIR}/work/token'`);
    await restart({}, 'wal');
    for (const path of ['/ex/info', '/config', '/rooms', '/process-status', '/dashboard/status', '/aot', '/openapi.json']) {
      const res = await request(daemon.base + path);
      check(`토큰 없이 GET ${path} → 401`, res.status === 401, `HTTP ${res.status}`);
    }
    const noTokenQuery = await request(`${daemon.base}/query`, { method: 'POST', body: { query: 'SELECT 1' } });
    check('토큰 없이 POST /query → 401', noTokenQuery.status === 401);
    const wrong = await request(`${daemon.base}/ex/info`, { headers: { 'X-Iris-Token': 'x'.repeat(64) } });
    check('틀린 토큰 → 401', wrong.status === 401);

    const token = daemon.token();
    const mode = android.must(`stat -c '%a %U' '${FIXTURE_DIR}/work/token'; stat -c '%a' '${FIXTURE_DIR}/work'`).split('\n');
    check('토큰 파일을 데몬이 만들고 owner 만 읽음', token.length === 64 && mode[0] === '600 root' && mode[1] === '700', `token ${mode[0]}, work dir ${mode[1]}`);
    const ways = {
      'X-Iris-Token 헤더': await request(`${daemon.base}/ex/info`, { headers: { 'X-Iris-Token': token } }),
      'Authorization: Bearer': await request(`${daemon.base}/ex/info`, { headers: { Authorization: `Bearer ${token}` } }),
      '?token= 쿼리': await request(`${daemon.base}/ex/info?token=${token}`),
      'iris_token_http 쿠키': await request(`${daemon.base}/ex/info`, { headers: { Cookie: `iris_token_http=${token}` } }),
    };
    for (const [name, res] of Object.entries(ways)) check(`${name} → 200`, res.status === 200);

    const body = ways['X-Iris-Token 헤더'].json;
    note('ex_info', body);
    check('/ex/info: 이름·버전', body.name === 'Iris-EX' && /^\d+\.\d+\.\d+/.test(body.version), `${body.name} ${body.version}`);
    check('/ex/info: auth.source = generated', body.auth.enabled === true && body.auth.source === 'generated');
    check('/ex/info: bot_id 가 픽스처의 봇', body.bot_id === BOT.id.toString());
    check('/ex/info: /query 쓰기는 꺼져 있음', body.query_write_enabled === false);
    check('/ex/info 에 토큰 값이 없음', !JSON.stringify(body).includes(token));
    check('데몬 로그에 토큰 값이 없음', !daemon.log().includes(token));

    const wsDenied = await openWebSocket(`${daemon.wsBase}/ws`).then((ws) => { ws.close(); return null; }, (e) => e);
    check('토큰 없는 /ws 연결 → 401', wsDenied?.status === 401, wsDenied ? `HTTP ${wsDenied.status}` : '연결됨');
    const wsQuery = await openWebSocket(`${daemon.wsBase}/ws?token=${token}`).then((ws) => { ws.close(); return true; }, () => false);
    check('?token= 으로 /ws 연결', wsQuery);

    await daemon.start({});
    const again = await info();
    check('다시 띄우면 같은 토큰 파일을 씀 (auth.source = file)', again.auth.source === 'file' && daemon.token() === token);

    await daemon.start({ IRIS_AUTH: 'off' });
    const open = await request(`${daemon.base}/ex/info`);
    check('IRIS_AUTH=off 면 토큰 없이 200 (이행용)', open.status === 200 && open.json.auth.enabled === false);
  },

  async realtime() {
    await restart({}, 'wal');
    const before = await info();
    check('realtime.mode = inotify, active', before.realtime.mode === 'inotify' && before.realtime.active === true);
    check('감시 폴더가 카카오톡 DB 폴더', before.realtime.watched_dir === DB_DIR, before.realtime.watched_dir);
    check('안전망 폴링 간격 1000ms', before.realtime.effective_poll_ms === 1000);
    await measureLatency('inotify_wal', samples);
    const after = await info();
    // WAL 에서 fsync 를 생략하는 앱 (안드로이드 프레임워크의 WAL 기본값)
    await measureLatency('inotify_wal_sync_normal', samples, { synchronous: 'NORMAL' });
    note('inotify_wal_counters', { events: after.realtime.events - before.realtime.events, pokes: after.realtime.pokes - before.realtime.pokes, inserts: samples });
    check('events 가 넣은 건수 이상 오름', after.realtime.events - before.realtime.events >= samples);
    check('pokes 가 넣은 건수 이상 오름', after.realtime.pokes - before.realtime.pokes >= samples);
    check('last_event_at_ms 가 최근 시각', Math.abs(Date.now() - after.realtime.last_event_at_ms) < 60_000);

    // 이름 해석: 방 이름은 private_meta / open_link, 보낸 사람은 open_chat_member (암호화된 닉네임)
    const sub = await subscribe();
    const text = `${runId}-names`;
    android.sql(DB, insertMessageSql({ room: ROOMS.open.id, user: USERS[1].id, text }));
    await sub.waitFor(text, 5000);
    const frame = sub.frames.find((f) => f.frame.msg === text)?.frame;
    sub.ws.close();
    check('프레임의 room·sender 가 복호화된 이름', frame?.room === ROOMS.open.name && frame?.sender === USERS[1].name, `${frame?.room} / ${frame?.sender}`);
    check('프레임의 json 에 chat_logs 컬럼이 그대로', frame?.json?.chat_id === ROOMS.open.id.toString() && frame?.json?.user_id === USERS[1].id.toString() && frame?.json?.message === text);
  },

  async burst() {
    await restart({}, 'wal');
    await burst('burst_wal_500_commits', 500, false);
    await burst('burst_wal_500_one_tx', 500, true);
    const dropped = daemon.log().split('\n').filter((l) => /WsFanout.*dropped|WS event dropped/.test(l));
    check('몰아 넣는 동안 /ws 버퍼가 넘치지 않음', dropped.length === 0, dropped[0] || '');
  },

  async journal() {
    await restart({}, 'delete');
    const mode = android.sql(DB, 'PRAGMA journal_mode;');
    check('픽스처가 롤백 저널(DELETE) 방식', mode === 'delete', mode);
    const before = await info();
    check('realtime.mode = inotify', before.realtime.mode === 'inotify');
    await measureLatency('inotify_rollback_journal', Math.min(samples, 100));
    await burst('burst_rollback_500_commits', 500, false);
    const after = await info();
    check('events 가 오름', after.realtime.events > before.realtime.events, `+${after.realtime.events - before.realtime.events}`);
    const errors = daemon.log().split('\n').filter((l) => /DB polling task failed|SQLiteDatabaseLockedException/.test(l));
    check('쓰는 중에 읽어도 폴링이 실패하지 않음 (database is locked 없음)', errors.length === 0, errors[0] || '');
  },

  async polling() {
    await restart({ IRIS_REALTIME: 'off' }, 'wal');
    const state = await info();
    check('IRIS_REALTIME=off → mode "polling (realtime off)", active=false', state.realtime.mode === 'polling (realtime off)' && state.realtime.active === false);
    check('폴링 간격은 설정값(100ms)', state.realtime.effective_poll_ms === 100, `${state.realtime.effective_poll_ms}ms`);
    await measureLatency('polling_100ms', samples);
    const after = await info();
    check('events·pokes 는 0', after.realtime.events === 0 && after.realtime.pokes === 0);
  },

  async mirror() {
    const mirror = `/data_mirror/data_ce/null/0/${DATA_DIR.split('/').pop()}`;
    installFixture(android, { journal: 'wal' });
    if (!android.sh(`[ -d '${mirror}/databases' ]`).ok) {
      note('mirror', `건너뜀 — ${mirror} 이 없음`);
      return;
    }
    await restart({ KAKAOTALK_APP_UID: '0' });
    const state = await info();
    check('KAKAOTALK_APP_UID=0 → /data_mirror 경로를 감시', state.realtime.watched_dir === `${mirror}/databases` && state.realtime.active, state.realtime.watched_dir);
    // 쓰는 쪽은 /data/data 경로로 씁니다 — 다른 마운트로 본 같은 파일입니다.
    await measureLatency('inotify_data_mirror', Math.min(samples, 50));
    const after = await info();
    check('다른 마운트로 쓴 변경에도 events 가 오름', after.realtime.events > state.realtime.events, `+${after.realtime.events - state.realtime.events}`);
  },

  async tls() {
    daemon.stop();
    installFixture(android, { journal: 'wal' });
    android.must(`rm -rf '${FIXTURE_DIR}/work/tls'`);
    await daemon.start({ IRIS_TLS: 'on', IRIS_TLS_NAMES: `${address},iris-fixture.test` });
    const log = daemon.log();
    check('자체 서명 인증서를 기기에서 만듦', log.includes('IrisTls: generated a self-signed certificate'));
    const health = await request(`${daemon.base}/healthz`);
    check('https://…/healthz → 200', health.status === 200 && health.body === 'ok');
    const state = await info();
    const fingerprint = state.tls.fingerprint_sha256;
    note('tls_info', { ...state.tls, fingerprint_sha256: fingerprint });
    check('/ex/info: tls.enabled, source = self-signed', state.tls.enabled && state.tls.source === 'self-signed');
    check('TLS 연결에서 본 인증서 지문 = /ex/info 의 지문', health.fingerprint === fingerprint, fingerprint);
    const years = (state.tls.not_after_ms - Date.now()) / (365 * 24 * 3600 * 1000);
    check('유효기간이 약 10년', years > 9.9 && years < 10.1, `${years.toFixed(2)}년`);

    const s = host('sh', ['-c', `openssl s_client -connect ${address}:${daemon.port} </dev/null 2>/dev/null | openssl x509 -noout -fingerprint -sha256 -ext subjectAltName -subject`]);
    if (s.missing || !s.ok) {
      note('openssl', `건너뜀 — openssl 을 실행하지 못함 (${s.err.slice(0, 80)})`);
    } else {
      check('openssl s_client 로 얻은 지문 = /ex/info 의 지문', s.out.includes(`Fingerprint=${fingerprint}`), s.out.split('\n')[0]);
      check('인증서 SAN 에 localhost·127.0.0.1·IRIS_TLS_NAMES 가 들어 있음',
        ['DNS:localhost', 'IP Address:127.0.0.1', `IP Address:${address}`, 'DNS:iris-fixture.test'].every((n) => s.out.includes(n)), s.out.split('\n').slice(2).join(' ').trim());
      const proto = host('sh', ['-c', `openssl s_client -connect ${address}:${daemon.port} </dev/null 2>/dev/null | grep -E "^(New|    Protocol|    Cipher)" | head -3`]);
      note('tls_protocol', proto.out.replace(/\s+/g, ' '));
    }
    const curlInsecure = host('curl', ['-sk', '-o', '/dev/null', '-w', '%{http_code}', `${daemon.base}/healthz`]);
    if (curlInsecure.missing) {
      note('curl', '건너뜀 — curl 이 없음');
    } else {
      check('curl -k https://…/healthz → 200', curlInsecure.out === '200', curlInsecure.out);
      const strict = host('curl', ['-s', '-o', '/dev/null', `${daemon.base}/healthz`]);
      check('curl 이 -k 없이는 자체 서명 인증서를 거절', strict.code === 60, `exit ${strict.code}`);
      // 인증서를 받아 두고 그것만 믿게 하면(고정) 검증까지 통과해야 합니다.
      const pem = android.must(`cat '${FIXTURE_DIR}/work/tls/cert.pem'`);
      const pemFile = join(mkdtempSync(join(tmpdir(), 'iris-fixture-')), 'cert.pem');
      writeFileSync(pemFile, pem + '\n');
      const withCa = host('curl', ['-s', '-o', '/dev/null', '-w', '%{http_code}', '--cacert', pemFile, `${daemon.base}/healthz`]);
      rmSync(dirname(pemFile), { recursive: true });
      check('curl --cacert <그 인증서> 로는 검증 통과 (IP 가 SAN 에 있음)', withCa.out === '200', `exit ${withCa.code} ${withCa.out}`);
    }
    pinned = health.fingerprint;
    const perms = android.must(`stat -c '%a' '${FIXTURE_DIR}/work/tls' '${FIXTURE_DIR}/work/tls/key.pem' '${FIXTURE_DIR}/work/tls/cert.pem'`).split('\n').join(' ');
    check('개인키 파일은 owner 만 읽음', perms === '700 600 600', perms);

    const plain = await request(`http://${address}:${daemon.port}/healthz`, { timeout: 3000 }).then((r) => `HTTP ${r.status}`, (e) => `연결 실패 (${e.code || e.message})`);
    check('TLS 를 켜면 같은 포트에 평문 HTTP 는 통하지 않음', !plain.startsWith('HTTP 200'), plain);

    const sub = await subscribe();
    check('wss:// 연결, 인증서 지문 같음', sub.ws.fingerprint === fingerprint);
    const text = `${runId}-wss`;
    android.sql(DB, insertMessageSql({ room: ROOMS.group.id, user: USERS[0].id, text }));
    check('wss:// 로 프레임 도착', (await sub.waitFor(text, 5000)) !== null);
    sub.ws.close();

    const dash = await request(`${daemon.base}/dashboard?token=${daemon.token()}`);
    const cookie = String(dash.headers['set-cookie'] || '');
    check('HTTPS 로그인 쿠키는 iris_token + Secure', dash.status === 302 && /^iris_token=/.test(cookie) && /Secure/i.test(cookie) && /HttpOnly/i.test(cookie));

    await daemon.start({ IRIS_TLS: 'on' });
    const again = await info();
    check('다시 띄워도 같은 인증서를 씀', again.tls.fingerprint_sha256 === fingerprint && !daemon.log().includes('generated a self-signed certificate'));

    await daemon.start({ IRIS_TLS: 'on', IRIS_TLS_PLAIN_PORT: '3001' });
    const both = await info();
    const plainPort = await request(`http://${address}:3001/healthz`).then((r) => r.status, () => 0);
    const plainInfo = await request(`http://${address}:3001/ex/info`, { headers: auth() }).then((r) => r.status, () => 0);
    check('IRIS_TLS_PLAIN_PORT=3001 → 3000 은 HTTPS, 3001 은 평문', both.tls.plain_port === 3001 && plainPort === 200 && plainInfo === 200);
    const plainDash = await request(`http://${address}:3001/dashboard?token=${daemon.token()}`);
    const plainCookie = String(plainDash.headers['set-cookie'] || '');
    check('평문 포트 로그인 쿠키는 iris_token_http, Secure 없음', /^iris_token_http=/.test(plainCookie) && !/Secure/i.test(plainCookie));
    const mismatch = await request(`${daemon.base}/healthz`, { pin: 'AA:BB' }).then(() => '응답을 받음', (e) => e.message);
    check('고정한 지문과 다른 인증서는 거절 (검증 도구 자체 확인)', mismatch.startsWith('certificate fingerprint mismatch'), mismatch.slice(0, 60));
    pinned = undefined;
  },

  async api() {
    await restart({}, 'wal');
    const query = (body) => api('/query', { method: 'POST', body }).then((r) => r.json);
    const count = async () => Number((await query({ query: 'SELECT count(*) AS n FROM chat_logs' })).data[0].n);
    const tables = async () => (await query({ query: "SELECT group_concat(name) AS t FROM (SELECT name FROM db1.sqlite_master WHERE type = 'table' ORDER BY name)" })).data[0].t;

    const rows = (await query({ query: 'SELECT _id, user_id, message, v FROM chat_logs ORDER BY _id LIMIT 3' })).data;
    check('/query SELECT: 암호화된 message 를 풀어서 줌', rows?.[1]?.message === '안녕하세요, 픽스처 메시지입니다.' && rows?.[2]?.message === '암호화하지 않은 행 (enc=0)', rows?.[1]?.message);
    const bound = await query({ query: 'SELECT count(*) AS n FROM chat_logs WHERE chat_id = ?', bind: [Number(ROOMS.group.id)] });
    check('/query bind (숫자)', Number(bound.data?.[0]?.n) >= 4, JSON.stringify(bound.data));
    const bulk = await query({ queries: [{ query: 'SELECT 1 AS a' }, { query: 'SELECT name FROM db2.open_link' }] });
    check('/query 여러 건(queries) + 다른 DB(db2) 이름 복호화 없이 조회', bulk.data?.[0]?.[0]?.a === '1' && bulk.data?.[1]?.[0]?.name === ROOMS.open.name);
    const members = await query({ query: 'SELECT nickname, enc FROM db2.open_chat_member ORDER BY _id LIMIT 1' });
    check('/query: enc 컬럼이 있는 행의 nickname 복호화', members.data?.[0]?.nickname === USERS[0].name, members.data?.[0]?.nickname);

    const before = await count();
    const schemaBefore = await tables();
    const writes = [
      `INSERT INTO chat_logs (id, chat_id) VALUES (1, 1)`,
      `UPDATE chat_logs SET message = 'x'`,
      `DELETE FROM chat_logs`,
      `DROP TABLE chat_logs`,
      `CREATE TABLE db1.injected (x)`,
      `ALTER TABLE chat_logs ADD COLUMN injected TEXT`,
      `REPLACE INTO chat_rooms (id) VALUES (1)`,
      `ATTACH DATABASE '/data/local/tmp/iris-fixture/attached.db' AS evil`,
      `PRAGMA db1.journal_mode = DELETE`,
      `PRAGMA db1.user_version = 7`,
      `VACUUM`,
      `WITH gone AS (SELECT 1) DELETE FROM chat_logs`,
      `/* SELECT */ DELETE FROM chat_logs`,
      `-- SELECT\nDELETE FROM chat_logs`,
      `EXPLAIN DELETE FROM chat_logs`,
      `  delete from chat_logs`,
    ];
    let rejected = 0;
    for (const sql of writes) {
      const res = await query({ query: sql });
      if (res.error?.includes('write statements are disabled')) rejected++;
      else console.log(`    거절되지 않음: ${sql.replace(/\n/g, ' ')} → ${JSON.stringify(res).slice(0, 120)}`);
    }
    check(`/query 쓰기 문장 ${writes.length}종 모두 거절`, rejected === writes.length, `${rejected}/${writes.length}`);
    // SELECT 로 시작하지만 뒤에 다른 문장을 붙인 경우 — 엔진은 첫 문장만 실행합니다.
    const stacked = await query({ query: 'SELECT 1 AS a; DELETE FROM chat_logs' });
    note('query_stacked_statement', JSON.stringify(stacked).slice(0, 160));
    const uv = android.sql(DB, 'PRAGMA user_version; PRAGMA journal_mode;').split('\n').join(' ');
    check('거절 뒤에도 행 수·테이블·저널 방식이 그대로', (await count()) === before && (await tables()) === schemaBefore && uv === '0 wal' && !android.sh(`[ -e '${FIXTURE_DIR}/attached.db' ]`).ok, `rows ${before}, ${uv}`);

    const rooms = (await api('/rooms')).json.rooms;
    const byId = Object.fromEntries(rooms.map((r) => [r.id, r.name]));
    check('/rooms: 방 3개와 이름 (그룹=private_meta, 1:1=상대 이름, 오픈채팅=open_link)',
      byId[ROOMS.group.id] === ROOMS.group.name && byId[ROOMS.direct.id] === USERS[0].name && byId[ROOMS.open.id] === ROOMS.open.name, JSON.stringify(byId));

    const page1 = (await api(`/chat/${ROOMS.group.id}/messages?limit=2`)).json.payload;
    check('/chat/{room}/messages: 최신 2건, has_more, next_cursor', page1.items.length === 2 && page1.has_more === true && /^\d+$/.test(page1.next_cursor), `next_cursor ${page1.next_cursor}`);
    const page2 = (await api(`/chat/${ROOMS.group.id}/messages?limit=2&before=${page1.next_cursor}`)).json.payload;
    const ids = [...page1.items, ...page2.items].map((f) => BigInt(f.json.id));
    check('before= 로 다음 쪽: 겹치지 않고 내림차순', ids.length === 4 && ids.every((id, i) => i === 0 || id < ids[i - 1]));
    const photo = page1.items[0];
    check('사진 행(type 2): attachment 를 풀어서 줌', photo.json.type === '2' && JSON.parse(photo.json.attachment).url === 'https://example.invalid/fixture.jpg', photo.json.attachment);
    const typed = (await api(`/chat/${ROOMS.group.id}/messages?types=photo`)).json.payload;
    check('types=photo 필터', typed.items.length === 1 && typed.items[0].json.type === '2');
    const one = (await api(`/chat/${photo.json.id}`)).json.payload;
    check('/chat/{id}: 한 건을 /ws 프레임 모양으로', one?.msg === '사진' && one?.room === ROOMS.group.name && one?.sender === USERS[0].name);
    const prev = (await api(`/chat/${photo.json.id}/prev/1`)).json.payload;
    check('/chat/{id}/prev/1: 같은 방의 바로 앞 메시지', prev?.msg === '암호화하지 않은 행 (enc=0)', prev?.msg);
    const bad = (await api('/chat/abc/messages')).json;
    check('잘못된 방 ID → success=false', bad.success === false);

    const room = (await api(`/room/${ROOMS.open.id}`)).json.payload;
    check('/room/{id}: 오픈채팅 이름·link_id', room?.name === ROOMS.open.name && String(room?.link_id) === ROOMS.open.linkId.toString());
    const roomMembers = (await api(`/room/${ROOMS.open.id}/members`)).json.payload.members;
    check('/room/{id}/members: 닉네임 복호화', roomMembers.length === USERS.length && roomMembers.some((m) => m.nickname === USERS[2].name));
    const user = (await api(`/user/${USERS[0].id}`)).json.payload;
    check('/user/{id}: 이름·프로필 주소 복호화', user?.name === USERS[0].name && user?.profile_image_url === 'https://example.invalid/profile.jpg');

    const cipher = encrypt(31, '복호화 왕복 확인', USERS[1].id);
    const plain = (await api('/decrypt', { method: 'POST', body: { enc: 31, b64_ciphertext: cipher, user_id: Number(USERS[1].id) } })).json;
    check('/decrypt: 픽스처가 암호화한 값을 데몬이 풂', plain.plain_text === '복호화 왕복 확인', plain.plain_text);

    const status = (await api('/process-status')).json;
    check('/process-status: 관찰 중, 봇 ID 확인됨', status.db_observing === true && status.bot_id_resolved === true && status.server_running === true);
    note('sqlcipher_status', status.sqlcipher);
    const aot = (await api('/aot')).json;
    check('/aot: 카카오톡이 없으면 success=false (죽지 않음)', aot.success === false);
    const spec = await api('/openapi.json');
    check('/openapi.json, /swagger → 200', spec.status === 200 && spec.json?.openapi && (await api('/swagger')).status === 200);

    // 서버는 기본값과 같은 항목을 응답에서 뺍니다 (include_system_events 의 기본은 true). 대시보드는 없는 항목을 기본값으로 읽어야 합니다.
    const defaults = (await api('/config')).json;
    note('config_defaults_response', defaults);
    check('GET /config: 기본 상태에서 include_system_events 는 true 이거나 빠져 있음', defaults.include_system_events === undefined || defaults.include_system_events === true);
    const page = (await api('/dashboard')).body;
    check('대시보드는 빠진 include_system_events 를 켜짐으로 읽음', /key: 'include_system_events', absent: true/.test(page));

    // 설정 저장 — 대시보드가 보내는 것처럼 숫자를 문자열로 보냅니다.
    const post = (name, body) => api(`/config/${name}`, { method: 'POST', body }).then((r) => ({ status: r.status, ...r.json }));
    const saved = [
      await post('dbrate', { rate: '250' }),
      await post('sendrate', { rate: '75' }),
      await post('botname', { botname: '픽스처봇' }),
      await post('endpoint', { endpoint: '' }),
      await post('botport', { port: '3000' }),
      await post('extension', { enable: true }),
      await post('systemevents', { enable: true }),
      await post('types', { types: ['text', 'photo'] }),
    ];
    check('/config/* 저장 8종 (문자열로 보낸 숫자 포함) → success', saved.every((r) => r.status === 200 && r.success === true), saved.map((r) => r.message).join(' | '));
    const config = (await api('/config')).json;
    check('GET /config 에 반영', config.db_polling_rate === 250 && config.message_send_rate === 75 && config.bot_name === '픽스처봇' && config.enable_extension === true && config.broadcast_types?.length === 2, JSON.stringify(config));
    const onDisk = JSON.parse(android.must(`cat '${FIXTURE_DIR}/config.json'`));
    check('config.json 파일에 저장', onDisk.dbPollingRate === 250 && onDisk.messageSendRate === 75);
    const invalid = [await post('dbrate', { rate: 'abc' }), await post('botport', { port: '70000' }), await post('types', { types: ['nonsense'] }), await post('nope', {})];
    check('잘못된 값은 거절하고 그대로 둠', invalid.every((r) => r.status === 500) && (await api('/config')).json.db_polling_rate === 250, invalid.map((r) => r.status).join(','));

    // extension 을 켠 프레임
    const sub = await subscribe();
    const text = `${runId}-extension`;
    android.sql(DB, insertMessageSql({ room: ROOMS.group.id, user: BOT.id, text }));
    await sub.waitFor(text, 5000);
    const extended = sub.frames.find((f) => f.frame.msg === text)?.frame;
    sub.ws.close();
    check('extension 을 켜면 프레임에 extension (type_name, is_mine, log_id)', extended?.extension?.type_name === 'text' && extended?.extension?.is_mine === true && /^\d+$/.test(extended?.extension?.log_id || ''), JSON.stringify(extended?.extension));
    await post('extension', { enable: false });
    await post('types', { types: [] });
    await post('dbrate', { rate: '100' });
    await post('sendrate', { rate: '50' });
  },

  async dashboard() {
    await restart({}, 'wal');
    const token = daemon.token();
    const anonymous = await request(`${daemon.base}/dashboard`);
    check('쿠키 없이 /dashboard → 401 과 토큰 입력 화면', anonymous.status === 401 && /<html/i.test(anonymous.body) && /type="password"|token/i.test(anonymous.body), `HTTP ${anonymous.status}, ${anonymous.body.length}B`);
    const login = await request(`${daemon.base}/dashboard?token=${token}`);
    const cookie = String(login.headers['set-cookie'] || '');
    check('/dashboard?token= → 302 /dashboard + 쿠키', login.status === 302 && login.headers.location === '/dashboard' && /^iris_token_http=/.test(cookie) && /HttpOnly/i.test(cookie) && /SameSite=Strict/i.test(cookie), cookie.split(token).join('(토큰)'));
    const wrong = await request(`${daemon.base}/dashboard?token=${'0'.repeat(64)}`);
    check('틀린 토큰으로는 쿠키를 주지 않음', wrong.status === 401 && !wrong.headers['set-cookie']);
    const page = await request(`${daemon.base}/dashboard`, { headers: { Cookie: cookie.split(';')[0] } });
    check('쿠키로 /dashboard → 200, 새 대시보드', page.status === 200 && page.body.includes('Iris-EX') && !page.body.includes(token), `${page.body.length}B`);
    const classic = await request(`${daemon.base}/dashboard/classic`, { headers: { Cookie: cookie.split(';')[0] } });
    check('/dashboard/classic → 200 (upstream 화면)', classic.status === 200 && /<html/i.test(classic.body));
    const status = await request(`${daemon.base}/dashboard/status`, { headers: { Cookie: cookie.split(';')[0] } });
    check('쿠키만으로 /dashboard/status → 200', status.status === 200 && status.json?.isObserving === true);
  },

  async reply() {
    await restart({}, 'wal');
    const marker = daemon.log().length;
    const text = await api('/reply', { method: 'POST', body: { type: 'text', room: ROOMS.group.id.toString(), data: `${runId} 보내기 시험` } });
    check('POST /reply (text) → success "Enqueued"', text.status === 200 && text.json?.success === true && text.json?.message === 'Enqueued', text.body);
    const unknown = await api('/reply', { method: 'POST', body: { type: 'sticker', room: '1', data: 'x' } });
    check('모르는 type → success=false', unknown.json?.success === false, unknown.body);
    const malformed = await api('/reply', { method: 'POST', body: { type: 'text' } });
    check('room 이 없는 요청 → 500 (죽지 않음)', malformed.status === 500, `HTTP ${malformed.status}`);
    await sleep(3000);
    const lines = daemon.log().slice(marker).split('\n').filter((l) => l.trim());
    note('reply_log_without_kakaotalk', lines.slice(0, 12));
    check('카카오톡이 없어도 /reply 뒤에 데몬이 살아 있음', daemon.alive() && (await request(`${daemon.base}/healthz`)).status === 200);
    const status = (await api('/process-status')).json;
    check('그 뒤에도 DB 관찰 중', status.db_observing === true);
  },

  // 카카오톡 데이터가 없을 때 — Iris-Box 의 run-iris.sh 가 이 경우를 기다리는 이유입니다.
  async missing() {
    daemon.stop();
    const launch = async () => {
      android.must(`: > '${FIXTURE_DIR}/iris.log'; printf "export IRIS_WORK_DIR='${FIXTURE_DIR}/work'\\nexport IRIS_CONFIG_PATH='${FIXTURE_DIR}/config.json'\\n" > '${FIXTURE_DIR}/env.sh'; cd '${FIXTURE_DIR}' && setsid sh run.sh < /dev/null > /dev/null 2>&1 &`);
      await sleep(4000);
      const alive = daemon.alive();
      const health = await request(`${daemon.base}/healthz`, { timeout: 1500 }).then((r) => r.status, () => 0);
      const log = daemon.log();
      daemon.stop();
      return { alive, health, log };
    };

    removeFixture(android);
    const none = await launch();
    note('no_kakaotalk_dir', { process_alive: none.alive, healthz: none.health, log_tail: none.log.split('\n').filter((l) => l.trim()).slice(-3) });
    check('데이터 폴더가 없으면 이유를 로그에 남김', /KakaoTalk data path not found/.test(none.log));

    installEmptyFixture(android);
    const empty = await launch();
    const created = android.sh(`ls -A '${DB_DIR}'`).out;
    note('empty_databases_dir', { process_alive: empty.alive, healthz: empty.health, log_tail: empty.log.split('\n').filter((l) => l.trim()).slice(-3) });
    check('databases 폴더만 있고 DB 가 없으면 ATTACH 실패를 로그에 남김', /cannot attach KakaoTalk databases|Cannot attach/.test(empty.log));
    check('그때 빈 DB 파일을 만들어 놓지 않음', created === '', created);
    removeFixture(android);
  },
};

// ── 실행 ─────────────────────────────────────────────────────────────────

assertFixtureTarget(android);
const prop = (name) => android.sh(`getprop ${name}`).out;
report.meta = {
  date: new Date().toISOString(),
  host_kernel: host('uname', ['-r']).out,
  host_arch: host('uname', ['-m']).out,
  container,
  image: host('docker', ['inspect', '-f', '{{.Config.Image}}', container]).out,
  image_digest: host('sh', ['-c', `docker image inspect -f '{{join .RepoDigests ","}}' "$(docker inspect -f '{{.Image}}' ${container})"`]).out,
  android_release: prop('ro.build.version.release'),
  android_sdk: prop('ro.build.version.sdk'),
  android_abis: prop('ro.product.cpu.abilist'),
  android_fingerprint: prop('ro.build.fingerprint'),
  sqlite: android.sh('sqlite3 -version').out.split(' ')[0],
  filesystem: android.sh(`grep ' /data ' /proc/mounts | head -1 | cut -d' ' -f3`).out,
  apk_sha256: createHash('sha256').update(readFileSync(apk)).digest('hex'),
  samples,
  node: process.version,
};
console.log('환경:', JSON.stringify(report.meta, null, 2));

daemon.prepare(apk);
try {
  for (const name of SECTIONS) {
    if (!only.includes(name)) continue;
    section = name;
    pinned = undefined;
    console.log(`\n== ${name} ==`);
    try {
      await scenarios[name]();
    } catch (e) {
      check(`${name}: 예외 없이 끝남`, false, e.stack || e.message);
      console.log(daemon.log().split('\n').slice(-25).join('\n'));
    }
  }
} finally {
  daemon.cleanup();
  removeFixture(android);
}

report.summary = { checks: report.checks.length, failed: failures };
if (jsonOut) writeFileSync(jsonOut, JSON.stringify(report, null, 2) + '\n');
console.log(`\n확인 ${report.checks.length}개 중 실패 ${failures}개`);
process.exitCode = failures ? 1 : 0;
