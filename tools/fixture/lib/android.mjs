// 안드로이드 쪽 명령 실행. 기본은 `docker exec -i <컨테이너>` 이고, IRIS_FIXTURE_EXEC 로 바꿀 수 있습니다
// (예: 실제 기기라면 "adb shell").
//
// docker exec 로 만든 프로세스는 안드로이드 init 의 자식이 아니라 BOOTCLASSPATH, ANDROID_ROOT 같은
// 환경변수가 없습니다. 그대로는 app_process 도 sqlite3 도 죽으므로(ICU 초기화 실패), 모든 명령 앞에서
// zygote 의 환경을 빌려 옵니다 (ENV_PRELUDE).
import { spawn, spawnSync } from 'node:child_process';

export const FIXTURE_DIR = '/data/local/tmp/iris-fixture';

const ENV_PRELUDE = `
if [ -z "$BOOTCLASSPATH" ]; then
  for z in zygote64 zygote; do zp=$(pidof $z) && break; done
  if [ -n "$zp" ]; then
    eval "$(tr '\\0' '\\n' < /proc/$zp/environ | grep -E '^(PATH|BOOTCLASSPATH|DEX2OATBOOTCLASSPATH|SYSTEMSERVERCLASSPATH|STANDALONE_SYSTEMSERVER_JARS|ANDROID_(ROOT|DATA|ASSETS|STORAGE|ART_ROOT|I18N_ROOT|TZDATA_ROOT))=' | sed "s/^\\([A-Z0-9_]*\\)=\\(.*\\)$/export \\1='\\2'/")"
  fi
fi
`;

export function execPrefix(env = process.env) {
  if (env.IRIS_FIXTURE_EXEC) return env.IRIS_FIXTURE_EXEC.split(/\s+/).filter(Boolean);
  return ['docker', 'exec', '-i', env.IRIS_FIXTURE_CONTAINER || 'iris-fixture'];
}

export class Android {
  constructor(prefix = execPrefix()) {
    this.prefix = prefix;
  }

  /** 셸 명령을 실행하고 결과를 돌려줍니다. 실패해도 던지지 않습니다. */
  sh(script, { input, timeout = 60_000 } = {}) {
    const r = spawnSync(this.prefix[0], [...this.prefix.slice(1), 'sh', '-c', ENV_PRELUDE + script], {
      input,
      timeout,
      encoding: input instanceof Buffer ? undefined : 'utf8',
      maxBuffer: 64 * 1024 * 1024,
    });
    const text = (v) => (v == null ? '' : v.toString());
    return { ok: r.status === 0, code: r.status, out: text(r.stdout).trim(), err: text(r.stderr).trim() };
  }

  /** 실패하면 던집니다. */
  must(script, opts) {
    const r = this.sh(script, opts);
    if (!r.ok) throw new Error(`android command failed (${r.code}): ${script.split('\n')[0].slice(0, 120)}\n${r.err || r.out}`);
    return r.out;
  }

  /** SQL 을 sqlite3 셸에 흘려 넣습니다. */
  sql(dbPath, sql) {
    return this.must(`sqlite3 -batch '${dbPath}'`, { input: sql + '\n' });
  }

  /** 계속 열어 두는 sqlite3 셸. 한 연결로 여러 번 쓰는 앱처럼 동작합니다. */
  openWriter(dbPath) {
    return new SqlWriter(this.prefix, dbPath);
  }
}

/** sqlite3 셸 하나를 열어 두고, 문장마다 "끝났다"는 표시를 받아 커밋 시각을 잽니다. */
export class SqlWriter {
  constructor(prefix, dbPath) {
    this.child = spawn(prefix[0], [...prefix.slice(1), 'sh', '-c', ENV_PRELUDE + `exec sqlite3 -batch '${dbPath}'`], {
      stdio: ['pipe', 'pipe', 'pipe'],
    });
    this.waiting = new Map();
    this.seq = 0;
    this.stderr = '';
    let buffer = '';
    this.child.stdout.on('data', (chunk) => {
      const at = process.hrtime.bigint();
      buffer += chunk;
      let nl;
      while ((nl = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0, nl);
        buffer = buffer.slice(nl + 1);
        const m = /^ack:(\d+)$/.exec(line.trim());
        if (m && this.waiting.has(m[1])) {
          this.waiting.get(m[1])(at);
          this.waiting.delete(m[1]);
        }
      }
    });
    this.child.stderr.on('data', (chunk) => { this.stderr += chunk; });
    this.closed = new Promise((done) => this.child.on('close', done));
    // 안드로이드 앱의 SQLite 연결처럼, 다른 연결이 잠깐 잠그고 있으면 기다렸다가 다시 시도합니다 (프레임워크 기본 2.5초).
    this.child.stdin.write('.timeout 2500\n');
  }

  /**
   * SQL 을 실행합니다.
   * @returns {Promise<{ sentAt: bigint, ackAt: bigint }>} 보낸 시각과, sqlite3 가 끝났다고 답한 시각 (hrtime, ns)
   */
  run(sql) {
    const tag = String(++this.seq);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error(`sqlite3 did not answer: ${this.stderr.slice(-300)}`)), 30_000);
      const sentAt = process.hrtime.bigint();
      this.waiting.set(tag, (ackAt) => {
        clearTimeout(timer);
        resolve({ sentAt, ackAt });
      });
      this.child.stdin.write(`${sql}\nSELECT 'ack:${tag}';\n`);
    });
  }

  async close() {
    this.child.stdin.end('.quit\n');
    await this.closed;
    if (/error/i.test(this.stderr)) throw new Error(`sqlite3 reported: ${this.stderr.trim().slice(0, 500)}`);
  }
}
