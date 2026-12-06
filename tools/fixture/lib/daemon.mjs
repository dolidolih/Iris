// Iris-EX 데몬을 app_process 로 띄우고 내립니다 (init 서비스 없이, 시나리오마다 환경변수를 바꿔 가며).
import { readFileSync } from 'node:fs';
import { FIXTURE_DIR } from './android.mjs';
import { request } from './net.mjs';

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

export class Daemon {
  /**
   * @param {import('./android.mjs').Android} android
   * @param {string} host 이 컴퓨터에서 데몬에 닿는 주소 (컨테이너 IP)
   */
  constructor(android, host) {
    this.android = android;
    this.host = host;
    this.port = 3000;
    this.scheme = 'http';
  }

  /** APK 를 넣고 작업 폴더를 비웁니다. */
  prepare(apkPath) {
    this.stop();
    this.android.must(`rm -rf '${FIXTURE_DIR}' && mkdir -p '${FIXTURE_DIR}' && chmod 700 '${FIXTURE_DIR}'`);
    this.android.must(`cat > '${FIXTURE_DIR}/Iris.apk' && chmod 600 '${FIXTURE_DIR}/Iris.apk'`, { input: readFileSync(apkPath) });
    this.android.must(
      `cat > '${FIXTURE_DIR}/run.sh'`,
      {
        input: [
          '#!/system/bin/sh',
          `D=${FIXTURE_DIR}`,
          '. "$D/env.sh"',
          'echo $$ > "$D/pid"',
          'export CLASSPATH="$D/Iris.apk"',
          'exec app_process / party.qwer.iris.Main >> "$D/iris.log" 2>&1',
          '',
        ].join('\n'),
      }
    );
  }

  /**
   * 환경변수를 주고 데몬을 (다시) 띄웁니다. /healthz 가 답할 때까지 기다립니다.
   * @param {Record<string, string>} env IRIS_* 환경변수
   * @returns {Promise<number>} 기동에 걸린 시간(ms)
   */
  async start(env = {}) {
    this.stop();
    for (const [k, v] of Object.entries(env)) {
      if (!/^[A-Z][A-Z0-9_]*$/.test(k) || /['\n]/.test(v)) throw new Error(`bad env entry: ${k}`);
    }
    const all = { IRIS_WORK_DIR: `${FIXTURE_DIR}/work`, IRIS_CONFIG_PATH: `${FIXTURE_DIR}/config.json`, ...env };
    const lines = Object.entries(all).map(([k, v]) => `export ${k}='${v}'`);
    this.android.must(`cat > '${FIXTURE_DIR}/env.sh'`, { input: lines.join('\n') + '\n' });
    const began = Date.now();
    this.android.must(`: > '${FIXTURE_DIR}/iris.log'; cd '${FIXTURE_DIR}' && setsid sh run.sh < /dev/null > /dev/null 2>&1 &`);
    this.scheme = (env.IRIS_TLS || '').toLowerCase() === 'on' ? 'https' : 'http';
    for (;;) {
      try {
        const res = await request(`${this.base}/healthz`, { timeout: 1000 });
        if (res.status === 200) return Date.now() - began;
      } catch { /* 아직 안 떴음 */ }
      if (Date.now() - began > 60_000) throw new Error(`daemon did not come up:\n${this.log().split('\n').slice(-40).join('\n')}`);
      await sleep(200);
    }
  }

  stop() {
    this.android.sh(
      `p=$(cat '${FIXTURE_DIR}/pid' 2>/dev/null); [ -n "$p" ] && kill $p 2>/dev/null; ` +
        `i=0; while [ -n "$p" ] && [ -d /proc/$p ] && [ $i -lt 50 ]; do sleep 0.1; i=$((i+1)); done; ` +
        `[ -n "$p" ] && [ -d /proc/$p ] && kill -9 $p; rm -f '${FIXTURE_DIR}/pid'; true`
    );
  }

  alive() {
    return this.android.sh(`p=$(cat '${FIXTURE_DIR}/pid' 2>/dev/null) && [ -d /proc/$p ]`).ok;
  }

  get base() {
    return `${this.scheme}://${this.host}:${this.port}`;
  }

  get wsBase() {
    return `${this.scheme === 'https' ? 'wss' : 'ws'}://${this.host}:${this.port}`;
  }

  /** 데몬이 만든 토큰 (파일). 값은 어디에도 찍지 않습니다. */
  token() {
    return this.android.must(`cat '${FIXTURE_DIR}/work/token'`).trim();
  }

  log() {
    return this.android.sh(`cat '${FIXTURE_DIR}/iris.log'`).out;
  }

  /** 뒷정리: 데몬을 내리고 넣었던 파일을 지웁니다. */
  cleanup() {
    this.stop();
    this.android.sh(`rm -rf '${FIXTURE_DIR}'`);
  }
}
