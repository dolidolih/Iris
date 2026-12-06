#!/usr/bin/env node
// 가짜 카카오톡 데이터를 만들거나, 메시지를 한 건 넣거나, 지웁니다.
//
//   node tools/fixture/fixture.mjs install [--journal wal|delete]
//   node tools/fixture/fixture.mjs insert "메시지 내용" [--plain]
//   node tools/fixture/fixture.mjs remove
//
// 대상은 docker 컨테이너 `iris-fixture` 입니다 (IRIS_FIXTURE_CONTAINER 또는 IRIS_FIXTURE_EXEC 로 바꿈).
import { Android } from './lib/android.mjs';
import { assertNoRealKakaoTalk, installFixture, removeFixture } from './lib/fixture.mjs';
import { DB_DIR, ROOMS, USERS, insertMessageSql } from './lib/schema.mjs';

const [command, ...args] = process.argv.slice(2);
const option = (name) => {
  const i = args.indexOf(name);
  return i >= 0 ? args[i + 1] : undefined;
};
const android = new Android();

if (command === 'install') {
  assertNoRealKakaoTalk(android);
  const made = installFixture(android, { journal: option('--journal') || 'wal' });
  console.log(`픽스처를 만들었습니다: ${made.dbDir} (journal=${made.journal})`);
} else if (command === 'insert') {
  const text = args.find((a) => !a.startsWith('--')) || `픽스처 메시지 ${new Date().toISOString()}`;
  android.sql(`${DB_DIR}/KakaoTalk.db`, insertMessageSql({ room: ROOMS.group.id, user: USERS[0].id, text, enc: args.includes('--plain') ? 0 : 31 }));
  console.log(`넣었습니다: ${text}`);
} else if (command === 'remove') {
  assertNoRealKakaoTalk(android);
  removeFixture(android);
  console.log('픽스처를 지웠습니다.');
} else {
  console.error('사용법: fixture.mjs install [--journal wal|delete] | insert [내용] [--plain] | remove');
  process.exitCode = 1;
}
