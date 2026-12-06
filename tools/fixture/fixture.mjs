#!/usr/bin/env node
// 가짜 카카오톡 데이터를 만들거나, 메시지를 한 건 넣거나, 지웁니다.
//
//   node tools/fixture/fixture.mjs install [--journal wal|delete]
//   node tools/fixture/fixture.mjs insert "메시지 내용" [--plain]
//   node tools/fixture/fixture.mjs remove
//   node tools/fixture/fixture.mjs serve --apk Iris-EX.apk   픽스처를 만들고 데몬을 띄워 둠 (대시보드를 직접 볼 때)
//   node tools/fixture/fixture.mjs stop                      데몬을 내리고 픽스처와 넣었던 파일을 지움
//
// 대상은 docker 컨테이너 `iris-fixture` 입니다 (IRIS_FIXTURE_CONTAINER 또는 IRIS_FIXTURE_EXEC 로 바꿈).
import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { Android, FIXTURE_DIR } from './lib/android.mjs';
import { Daemon } from './lib/daemon.mjs';
import { assertFixtureTarget, installFixture, removeFixture } from './lib/fixture.mjs';
import { DB_DIR, ROOMS, USERS, insertMessageSql } from './lib/schema.mjs';

const [command, ...args] = process.argv.slice(2);
const option = (name) => {
  const i = args.indexOf(name);
  return i >= 0 ? args[i + 1] : undefined;
};
const android = new Android();

if (command === 'install') {
  const made = installFixture(android, { journal: option('--journal') || 'wal' });
  console.log(`픽스처를 만들었습니다: ${made.dbDir} (journal=${made.journal})`);
} else if (command === 'insert') {
  if (assertFixtureTarget(android) !== 'fixture') throw new Error('픽스처가 없습니다. 먼저 `fixture.mjs install` 을 실행하세요.');
  const text = args.find((a) => !a.startsWith('--')) || `픽스처 메시지 ${new Date().toISOString()}`;
  android.sql(`${DB_DIR}/KakaoTalk.db`, insertMessageSql({ room: ROOMS.group.id, user: USERS[0].id, text, enc: args.includes('--plain') ? 0 : 31 }));
  console.log(`넣었습니다: ${text}`);
} else if (command === 'remove') {
  removeFixture(android);
  console.log('픽스처를 지웠습니다.');
} else if (command === 'serve') {
  const apk = option('--apk');
  if (!apk || !existsSync(apk)) throw new Error('--apk <Iris-EX.apk> 를 지정하세요');
  assertFixtureTarget(android);
  const container = process.env.IRIS_FIXTURE_CONTAINER || 'iris-fixture';
  const address = process.env.IRIS_FIXTURE_HOST
    || spawnSync('docker', ['inspect', '-f', '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}', container], { encoding: 'utf8' }).stdout.trim();
  const daemon = new Daemon(android, address);
  daemon.prepare(apk);
  installFixture(android, { journal: option('--journal') || 'wal' });
  await daemon.start({});
  console.log(`데몬이 떴습니다: ${daemon.base}/dashboard`);
  console.log(`토큰 보기: docker exec ${container} cat ${FIXTURE_DIR}/work/token`);
  console.log('메시지 넣기: node tools/fixture/fixture.mjs insert "내용"   ·   끝내기: node tools/fixture/fixture.mjs stop');
} else if (command === 'stop') {
  new Daemon(android, '').cleanup();
  removeFixture(android);
  console.log('데몬을 내리고 픽스처를 지웠습니다.');
} else {
  console.error('사용법: fixture.mjs install [--journal wal|delete] | insert [내용] [--plain] | remove | serve --apk <apk> | stop');
  process.exitCode = 1;
}
