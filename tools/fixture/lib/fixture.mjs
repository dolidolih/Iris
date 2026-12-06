// 가짜 카카오톡 데이터 폴더를 안드로이드 안에 만들고 지웁니다.
import { DATA_DIR, DB_DIR, SCHEMA, seedSql } from './schema.mjs';

// 실제 앱 데이터처럼 root 가 아닌 uid 가 가진 파일로 둡니다. 설치된 앱과 겹치지 않을 높은 번호입니다.
export const FAKE_APP_UID = 10999;

/**
 * @param {import('./android.mjs').Android} android
 * @param {{ journal?: 'wal' | 'delete' }} [options] SQLite 저널 방식. 카카오톡은 WAL 을 씁니다.
 */
export function installFixture(android, { journal = 'wal' } = {}) {
  if (journal !== 'wal' && journal !== 'delete') throw new Error(`unknown journal mode: ${journal}`);
  android.must(`rm -rf '${DATA_DIR}' && mkdir -p '${DB_DIR}'`);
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
  android.must(`rm -rf '${DATA_DIR}'`);
}

/** 진짜 카카오톡이 설치된 기기에서 실수로 데이터를 지우지 않게 막습니다. */
export function assertNoRealKakaoTalk(android) {
  const listed = android.sh('pm list packages com.kakao.talk');
  if (/package:com\.kakao\.talk\b/.test(listed.out)) {
    throw new Error('이 기기에는 카카오톡이 설치되어 있습니다. 픽스처는 /data/data/com.kakao.talk 을 지우고 새로 만들므로 여기서는 실행하지 않습니다.');
  }
}
