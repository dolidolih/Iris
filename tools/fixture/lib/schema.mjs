// 가짜 카카오톡 데이터의 구조와 초기 내용.
//
// 카카오톡의 실제 스키마를 베낀 것이 아닙니다. Iris-EX 데몬이 기동할 때와 새 행을 읽을 때 실제로
// 건드리는 테이블·컬럼만 넣었습니다 (KakaoDB.kt, ObserverHelper.kt 를 읽고 정함):
//   KakaoTalk.db   chat_logs, chat_rooms
//   KakaoTalk2.db  open_link, open_chat_member, chat_log_meta
//   multi_profile_database.db  (ATTACH 만 함)
// 이름·ID 는 전부 한눈에 가짜인 값입니다.
import { encrypt } from './kakao-crypt.mjs';

export const PACKAGE = 'com.kakao.talk';
export const DATA_DIR = `/data/data/${PACKAGE}`;
export const DB_DIR = `${DATA_DIR}/databases`;

// 2^54 비트가 서 있으면 데몬이 오픈채팅으로 봅니다 (KakaoDB.queryUserName 의 isOpenLink).
const OPEN_CHAT_BIT = 1n << 54n;

export const BOT = { id: 9000000001n, name: '픽스처봇' };
export const USERS = [
  { id: 9000000101n, name: '가짜사용자1' },
  { id: 9000000102n, name: '가짜사용자2' },
  { id: 9000000103n, name: 'Fake User 3' },
];
export const ROOMS = {
  group: { id: 800000000000001n, name: '픽스처 그룹방', type: 'MultiChat' },
  direct: { id: 800000000000002n, name: null, type: 'DirectChat' },
  open: { id: OPEN_CHAT_BIT + 4242n, name: '픽스처 오픈채팅', type: 'OM', linkId: 700000001n },
};

/** SQL 문자열 리터럴. */
export const q = (value) => (value === null || value === undefined ? 'NULL' : `'${String(value).replace(/'/g, "''")}'`);

export const SCHEMA = {
  'KakaoTalk.db': `
CREATE TABLE IF NOT EXISTS chat_logs (
  _id INTEGER PRIMARY KEY AUTOINCREMENT,
  id INTEGER NOT NULL,
  type INTEGER,
  chat_id INTEGER NOT NULL,
  user_id INTEGER,
  message TEXT,
  attachment TEXT,
  created_at INTEGER,
  deleted_at INTEGER,
  client_message_id INTEGER,
  prev_id INTEGER,
  referer INTEGER,
  supplement TEXT,
  v TEXT,
  thread_id INTEGER
);
CREATE UNIQUE INDEX IF NOT EXISTS chat_logs_id ON chat_logs (id);
CREATE INDEX IF NOT EXISTS chat_logs_room ON chat_logs (chat_id, id);
CREATE TABLE IF NOT EXISTS chat_rooms (
  _id INTEGER PRIMARY KEY AUTOINCREMENT,
  id INTEGER NOT NULL UNIQUE,
  type TEXT,
  active_member_ids TEXT,
  private_meta TEXT,
  link_id INTEGER,
  last_log_id INTEGER,
  last_updated_at INTEGER
);`,
  'KakaoTalk2.db': `
CREATE TABLE IF NOT EXISTS open_link (
  id INTEGER PRIMARY KEY,
  name TEXT,
  url TEXT,
  image_url TEXT,
  member_limit INTEGER,
  searchable INTEGER,
  description TEXT
);
CREATE TABLE IF NOT EXISTS open_chat_member (
  _id INTEGER PRIMARY KEY AUTOINCREMENT,
  link_id INTEGER,
  user_id INTEGER,
  nickname TEXT,
  profile_image_url TEXT,
  privilege INTEGER,
  enc INTEGER
);
CREATE TABLE IF NOT EXISTS chat_log_meta (
  _id INTEGER PRIMARY KEY AUTOINCREMENT,
  log_id INTEGER,
  type INTEGER,
  content TEXT
);`,
  'multi_profile_database.db': `
CREATE TABLE IF NOT EXISTS fixture_placeholder (note TEXT);`,
};

/** chat_logs.v — 카카오톡이 행마다 붙이는 JSON. 데몬은 enc, origin, isMine 을 읽습니다. */
export function vJson({ enc, mine, origin = 'MSG' }) {
  return JSON.stringify({
    notDecoded: false,
    origin,
    c: '12-07 00:00:00',
    modifyRevision: 0,
    isSingleDefaultEmoticon: false,
    defaultEmoticonsCount: 0,
    isMine: mine,
    enc,
  });
}

let lastLogId = 0n;
/** 가짜 메시지 ID. 실행마다 겹치지 않고 항상 커집니다 (시각 ms × 4096 에서 시작). */
export function nextLogId() {
  const fromClock = BigInt(Date.now()) * 4096n;
  lastLogId = fromClock > lastLogId ? fromClock : lastLogId + 1n;
  return lastLogId;
}

/**
 * 메시지 한 건을 넣는 SQL — 앱이 하듯 한 트랜잭션에서 chat_logs 에 넣고 chat_rooms 를 갱신합니다.
 * @param {{ room: bigint, user: bigint, text: string, enc?: number, type?: number, attachment?: string|null, logId?: bigint }} m
 * @param {{ bare?: boolean }} [options] bare: BEGIN/COMMIT 없이 문장만 (호출자가 여러 건을 한 트랜잭션으로 묶을 때)
 */
export function insertMessageSql(m, { bare = false } = {}) {
  const enc = m.enc ?? 31;
  const logId = m.logId ?? nextLogId();
  const now = Math.floor(Date.now() / 1000);
  const attachment = m.attachment === undefined ? '{}' : m.attachment;
  const cols = [
    logId.toString(),
    String(m.type ?? 1),
    m.room.toString(),
    m.user.toString(),
    q(encrypt(enc, m.text, m.user)),
    attachment === null || attachment === '{}' ? q(attachment) : q(encrypt(enc, attachment, m.user)),
    String(now),
    '0',
    q(vJson({ enc, mine: m.user === BOT.id })),
  ];
  const statements =
    `INSERT INTO chat_logs (id, type, chat_id, user_id, message, attachment, created_at, deleted_at, v) VALUES (${cols.join(', ')});` +
    `UPDATE chat_rooms SET last_log_id = ${logId}, last_updated_at = ${now} WHERE id = ${m.room};`;
  return bare ? statements : `BEGIN IMMEDIATE;${statements}COMMIT;`;
}

/** 처음 넣어 두는 내용. @returns {Record<string, string>} DB 파일 이름 → SQL */
export function seedSql() {
  const members = (ids) => q(JSON.stringify(ids.map((id) => Number(id))));
  const everyone = [BOT.id, ...USERS.map((u) => u.id)];
  const rooms = [
    `INSERT INTO chat_rooms (id, type, active_member_ids, private_meta, link_id) VALUES (${ROOMS.group.id}, ${q(ROOMS.group.type)}, ${members(everyone)}, ${q(JSON.stringify({ name: ROOMS.group.name }))}, NULL);`,
    `INSERT INTO chat_rooms (id, type, active_member_ids, private_meta, link_id) VALUES (${ROOMS.direct.id}, ${q(ROOMS.direct.type)}, ${members([BOT.id, USERS[0].id])}, NULL, NULL);`,
    `INSERT INTO chat_rooms (id, type, active_member_ids, private_meta, link_id) VALUES (${ROOMS.open.id}, ${q(ROOMS.open.type)}, ${members(everyone)}, NULL, ${ROOMS.open.linkId});`,
  ];
  const messages = [
    // 봇 자신의 메시지 — 데몬은 v 의 "isMine":true 인 행에서 봇 ID 를 알아냅니다.
    { room: ROOMS.group.id, user: BOT.id, text: '픽스처 시작 (봇이 보낸 메시지)' },
    { room: ROOMS.group.id, user: USERS[0].id, text: '안녕하세요, 픽스처 메시지입니다.' },
    { room: ROOMS.group.id, user: USERS[1].id, text: '암호화하지 않은 행 (enc=0)', enc: 0 },
    { room: ROOMS.direct.id, user: USERS[0].id, text: '1:1 방의 메시지' },
    { room: ROOMS.open.id, user: USERS[2].id, text: 'open chat message' },
    { room: ROOMS.group.id, user: USERS[0].id, text: '사진', type: 2, attachment: JSON.stringify({ url: 'https://example.invalid/fixture.jpg', w: 10, h: 10 }) },
  ].map(insertMessageSql);

  // 이름은 계정 주인(봇)의 ID 를 씨앗으로 암호화되어 있습니다 (KakaoDB.queryUserName).
  const nick = (name) => q(encrypt(31, name, BOT.id));
  const people = [];
  for (const u of USERS) {
    people.push(
      `INSERT INTO open_chat_member (link_id, user_id, nickname, profile_image_url, privilege, enc) VALUES (${ROOMS.open.linkId}, ${u.id}, ${nick(u.name)}, ${q(encrypt(31, 'https://example.invalid/profile.jpg', BOT.id))}, 0, 31);`
    );
  }
  return {
    'KakaoTalk.db': [...rooms, ...messages].join('\n'),
    'KakaoTalk2.db': [
      `INSERT INTO open_link (id, name, url, image_url, member_limit, searchable, description) VALUES (${ROOMS.open.linkId}, ${q(ROOMS.open.name)}, 'https://example.invalid/o/fixture', NULL, 100, 0, '검증용 가짜 오픈채팅');`,
      ...people,
    ].join('\n'),
    'multi_profile_database.db': '',
  };
}
