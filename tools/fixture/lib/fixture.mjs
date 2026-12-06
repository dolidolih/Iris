// 가짜 카카오톡 데이터 폴더를 안드로이드 안에 만들고 지웁니다.
import { DATA_DIR, DB_DIR, SCHEMA, seedSql } from './schema.mjs';

// 실제 앱 데이터처럼 root 가 아닌 uid 가 가진 파일로 둡니다. 설치된 앱과 겹치지 않을 높은 번호입니다.
export const FAKE_APP_UID = 10999;

/** 이 폴더를 픽스처가 만들었다는 표시. 이 파일이 없는 데이터 폴더는 지우지도 쓰지도 않습니다. */
export const MARKER = `${DATA_DIR}/.iris-fixture`;

/**
 * @param {import('./android.mjs').Android} android
 * @param {{ journal?: 'wal' | 'delete' }} [options] SQLite 저널 방식. 카카오톡은 WAL 을 씁니다.
 */
export function installFixture(android, { journal = 'wal' } = {}) {
  if (journal !== 'wal' && journal !== 'delete') throw new Error(`unknown journal mode: ${journal}`);
  assertFixtureTarget(android);
  android.must(`rm -rf '${DATA_DIR}' && mkdir -p '${DB_DIR}' && : > '${MARKER}'`);
  const seed = seedSql();
  for (const [file, schema] of Object.entries(SCHEMA)) {
    const mode = android.sql(`${DB_DIR}/${file}`, `PRAGMA journal_mode=${journal.toUpperCase()};\n${schema}\n${seed[file]}`);
    if (!mode.toLowerCase().startsWith(journal)) throw new Error(`${file}: journal mode is "${mode}", wanted ${journal}`);
  }
  android.must(
    `chown -R ${FAKE_APP_UID}:${FAKE_APP_UID} '${DATA_DIR}' && chmod 700 '${DATA_DIR}' && chmod 771 '${DB_DIR}' && chmod 660 '${DB_DIR}'/*`
  );
  return { dataDir: DATA_DIR, dbDir: DB_DIR, journal };
}

export function removeFixture(android) {
  assertFixtureTarget(android);
  android.must(`rm -rf '${DATA_DIR}'`);
}

/** 데이터 폴더만 만들어 둡니다 (DB 없음) — "폴더는 있는데 DB 가 없는" 경우를 볼 때 씁니다. */
export function installEmptyFixture(android) {
  assertFixtureTarget(android);
  android.must(`rm -rf '${DATA_DIR}' && mkdir -p '${DB_DIR}' && : > '${MARKER}'`);
}

/**
 * 지우거나 써도 되는 곳인지 확인합니다. 확신할 수 없으면 거부합니다.
 *  - 패키지 목록을 읽지 못하면 거부
 *  - 카카오톡이 설치되어 있으면 거부
 *  - 데이터 폴더가 이미 있는데 우리가 만든 표시(.iris-fixture)가 없으면 거부
 * @returns {'absent' | 'fixture'} 데이터 폴더의 상태
 */
export function assertFixtureTarget(android) {
  const listed = android.sh('pm list packages com.kakao.talk');
  if (!listed.ok) throw new Error(`설치된 패키지를 확인하지 못해 멈춥니다: ${listed.err || listed.out}`);
  if (listed.out.split('\n').includes('package:com.kakao.talk')) {
    throw new Error('이 기기에는 카카오톡이 설치되어 있습니다. 픽스처는 /data/data/com.kakao.talk 을 지우고 새로 만들므로 여기서는 실행하지 않습니다.');
  }
  const state = android.sh(
    `if [ ! -e '${DATA_DIR}' ]; then echo absent; elif [ -f '${MARKER}' ]; then echo fixture; else echo foreign; fi`
  ).out;
  if (state !== 'absent' && state !== 'fixture') {
    throw new Error(`${DATA_DIR} 가 이미 있는데 픽스처가 만든 것이 아닙니다 (${MARKER} 없음). 건드리지 않습니다.`);
  }
  return state;
}
