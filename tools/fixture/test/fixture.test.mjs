// 픽스처 도구 자체의 단위 테스트 (기기 없이 돕니다): node --test tools/fixture/test/
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { decrypt, encrypt, genSalt } from '../lib/kakao-crypt.mjs';
import { BOT, ROOMS, SCHEMA, USERS, insertMessageSql, nextLogId, q, seedSql, vJson } from '../lib/schema.mjs';

const KNOWN_CIPHERTEXT = 'WK91j9UMj4jAHAk39C3Zg9upkljtkLKHpa0mk94UdQ4=';

test('암호화 결과가 데몬의 KakaoDecrypt 와 맞는다', () => {
  // 이 값은 redroid 14 에서 실제 데몬의 POST /decrypt 가 "복호화 왕복 확인" 으로 푼 암호문입니다 (2026-12-07).
  const known = encrypt(31, '복호화 왕복 확인', 9000000102n);
  assert.equal(known, KNOWN_CIPHERTEXT);
  assert.equal(decrypt(31, known, '9000000102'), '복호화 왕복 확인');
});

test('암호화는 사용자와 enc 종류마다 다르고, 풀면 원문이다', () => {
  const text = '여러 블록에 걸치는 긴 문장 — abcdefghijklmnopqrstuvwxyz 0123456789';
  for (const enc of [2, 9, 15, 31]) {
    const a = encrypt(enc, text, USERS[0].id);
    const b = encrypt(enc, text, USERS[1].id);
    assert.notEqual(a, b);
    assert.equal(decrypt(enc, a, USERS[0].id), text);
    assert.equal(decrypt(enc, b, USERS[1].id), text);
  }
  assert.throws(() => encrypt(99, text, USERS[0].id), /Unsupported encoding type/);
});

test('enc 0 은 암호화하지 않는다', () => {
  assert.equal(encrypt(0, '평문', BOT.id), '평문');
  assert.equal(decrypt(0, '평문', BOT.id), '평문');
});

test('salt 는 접두사 + 사용자 ID 를 16바이트로 자르고 0 으로 채운다', () => {
  assert.equal(genSalt(9000000102n, 31).toString('latin1'), 'veil9000000102\0\0');
  assert.equal(genSalt(123456789012345678n, 30).toString('latin1'), 'extr.ursra123456');
  assert.deepEqual(genSalt(0n, 31), Buffer.alloc(16));
});

test('SQL 문자열은 작은따옴표를 겹쳐 쓴다', () => {
  assert.equal(q("it's"), "'it''s'");
  assert.equal(q(null), 'NULL');
  assert.equal(q(undefined), 'NULL');
});

test('메시지 한 건은 한 트랜잭션에서 chat_logs 와 chat_rooms 를 함께 바꾼다', () => {
  const sql = insertMessageSql({ room: ROOMS.group.id, user: USERS[0].id, text: "따옴표 ' 포함", logId: 42n });
  assert.match(sql, /^BEGIN IMMEDIATE;INSERT INTO chat_logs .*UPDATE chat_rooms SET last_log_id = 42, .*COMMIT;$/);
  const stored = /VALUES \(42, 1, \d+, \d+, '([^']+)'/.exec(sql)[1];
  assert.equal(decrypt(31, stored, USERS[0].id), "따옴표 ' 포함");
  assert.ok(sql.includes('"isMine":false'));
  assert.ok(insertMessageSql({ room: ROOMS.group.id, user: BOT.id, text: 'x' }).includes('"isMine":true'));
  const bare = insertMessageSql({ room: ROOMS.group.id, user: USERS[0].id, text: 'x' }, { bare: true });
  assert.ok(!bare.includes('BEGIN') && !bare.includes('COMMIT'));
  const plain = insertMessageSql({ room: ROOMS.group.id, user: USERS[0].id, text: '그대로', enc: 0 });
  assert.ok(plain.includes("'그대로'") && plain.includes('"enc":0'));
});

test('메시지 ID 는 항상 커진다', () => {
  const ids = Array.from({ length: 10000 }, nextLogId);
  assert.ok(ids.every((id, i) => i === 0 || id > ids[i - 1]));
});

test('v 는 데몬이 읽는 enc, origin, isMine 을 담는다', () => {
  assert.deepEqual(
    (({ enc, origin, isMine }) => ({ enc, origin, isMine }))(JSON.parse(vJson({ enc: 31, mine: true }))),
    { enc: 31, origin: 'MSG', isMine: true }
  );
});

test('초기 내용: DB 세 개, 봇 자신의 메시지, 암호화된 닉네임', () => {
  const seed = seedSql();
  assert.deepEqual(Object.keys(seed), Object.keys(SCHEMA));
  assert.ok(seed['KakaoTalk.db'].includes('"isMine":true'));
  assert.ok(!seed['KakaoTalk2.db'].includes(USERS[0].name), '닉네임은 암호화되어 있어야 합니다');
  assert.ok(seed['KakaoTalk2.db'].includes(encrypt(31, USERS[0].name, BOT.id)));
  assert.ok((ROOMS.open.id & (1n << 54n)) !== 0n, '오픈채팅 방 ID 에는 2^54 비트가 서 있어야 합니다');
});
