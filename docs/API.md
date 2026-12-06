# API 레퍼런스

Iris-EX 가 여는 HTTP·WebSocket 인터페이스 전체입니다. `[EX]` 표시가 없는 것은 upstream Iris 와 같습니다.
코드(`IrisServer.kt`, `ex/ExServer.kt`) 기준으로 적었고, 실행 중인 데몬의 `/swagger` 에서도 볼 수 있습니다.

- 기본 주소: `http://<기기>:3000` (`IRIS_TLS=on` 이면 `https://`, WebSocket 은 `wss://`)
- 모든 요청에 토큰이 필요합니다 `[EX]` — `Authorization: Bearer <토큰>`, `X-Iris-Token: <토큰>`,
  또는 `?token=<토큰>`. 없거나 틀리면 `401 {"status":false,"message":"unauthorized"}`.
- 요청 본문은 `Content-Type: application/json`.
- **ID 는 64비트 정수**입니다. JavaScript 에서는 `Number` 로 읽으면 값이 바뀌므로 문자열로 다루세요.
- 처리 중 예외는 `500 {"status":false,"message":"…"}` 로 나옵니다. 조회 계열은 대부분 200 과 함께
  `error` 필드로 알려 줍니다.

## 목차

| 분류 | 엔드포인트 |
|---|---|
| 이벤트 | [`WS /ws`](#ws-ws--새-메시지-받기), [webhook](#webhook) |
| 보내기 | [`POST /reply`](#post-reply--메시지-보내기) |
| 방·사람 | [`GET /rooms`](#get-rooms), [`GET /room/{id}`](#get-roomid), [`/room/{id}/members`](#get-roomidmembers), [`/room/{id}/links`](#get-roomidlinks), [`GET /user/{id}`](#get-userid) |
| 메시지 조회 | [`GET /chat/{room}/messages`](#get-chatroommessages), [`GET /chat/{id}`](#get-chatid), [`/chat/{id}/deleted`](#get-chatiddeleted), [`/chat/{id}/prev/{n}`](#get-chatidprevn--nextn), [`GET /reactions/{id}`](#get-reactionsid), [`POST /search`](#post-search) |
| DB | [`POST /query`](#post-query), [`POST /decrypt`](#post-decrypt), [`DELETE /chat/logs`](#delete-chatlogs) |
| 계정 | [`GET /aot`](#get-aot) |
| 설정 | [`GET /config`](#get-config), [`POST /config/{name}`](#post-configname) |
| 상태·제어 | [`GET /healthz`](#get-healthz-ex), [`GET /ex/info`](#get-exinfo-ex), [`GET /process-status`](#get-process-status), [`POST /process-command`](#post-process-command), [`/dashboard`](#대시보드), [`/swagger`](#swagger) |

---

## 이벤트

### `WS /ws` — 새 메시지 받기

연결하면 새 `chat_logs` 행이 생길 때마다 JSON 텍스트 프레임이 하나씩 옵니다. 클라이언트가 보내는 프레임은
읽지 않습니다. 서버는 30초마다 ping 을 보내고 90초 동안 응답이 없으면 끊습니다.

```jsonc
{
  "msg": "안녕하세요",            // 복호화된 본문
  "room": "우리 팀 채팅방",        // 방 이름 (1:1 이면 상대 이름)
  "sender": "홍길동",             // 보낸 사람 이름
  "json": {                       // chat_logs 행 그대로 (모든 값은 문자열 또는 null)
    "_id": "381204",
    "id": "3712345678901234567",  // 메시지 ID (스노우플레이크) — /chat/{id}, /reactions/{id} 에 쓰는 값
    "type": "1",
    "chat_id": "18400000000000001",
    "user_id": "400000001",
    "message": "안녕하세요",        // msg 와 같음
    "attachment": "{…}",          // 복호화된 첨부 JSON 문자열. src_logId / src_isThread 가 추가됨
    "created_at": "1796551234",   // 초 단위
    "v": "{\"enc\":31,\"origin\":\"MSG\",…}",
    "supplement": "{…}"
    // … 그 밖의 chat_logs 열
  },
  "extension": {                  // POST /config/extension 으로 켰을 때만
    "type_code": 16385,
    "type_base": 1,
    "is_openchat": true,
    "type_name": "text",          // 아래 "메시지 종류" 표
    "is_mine": true,              // 봇 자신이 보낸 것일 때만
    "is_deleted": true,           // 삭제 표시 행일 때만
    "deleted_by": "writer",       // writer | admin
    "log_id": "3712345678901234567",
    "reactions": [ { "id": 1, "emotion_id": "…", "count": 2, "label": "…" } ]  // 있을 때만
  }
}
```

**어떤 행이 오나.** 기본(필터 없음)은 `origin` 이 `SYNCMSG`·`MCHATLOGS` 가 아닌 모든 행입니다 — 일반 메시지,
봇 자신의 메시지, 입장·퇴장 같은 시스템 이벤트, 삭제 표시가 포함됩니다.
[`/config/types`](#post-configname) 로 종류를 고르고 `/config/systemevents` 로 시스템 이벤트를 끌 수 있습니다.

**메시지 종류 (`type_name`, 필터 값).**
`text` `photo` `video` `audio` `file` `contact` `photo_animation` `gif` `emoticon` `list` `app` `app_feed`
`feed` `feed_share` `talk_memo` `long_app` `current_user`(봇 자신) `mchatlog` `syncmsg` `system`(입장·퇴장 등)
`deleted`(삭제 표시) `unknown`.
오픈채팅 메시지는 `type` 에 16384 가 더해져 있습니다 (`16385` = 오픈채팅의 텍스트).

**지연 `[EX]`.** KakaoTalk 이 DB 에 쓰는 순간 파일 변경 알림을 받아 바로 읽습니다. 감시가 동작하지 않는
환경에서는 `db_polling_rate` 간격의 폴링으로 돌아갑니다. 현재 방식은 [`/ex/info`](#get-exinfo-ex) 의
`realtime.mode` 로 확인합니다.

**느린 클라이언트.** 연결마다 100개짜리 버퍼가 있습니다. 가득 차면 그 연결의 이벤트만 버려지고, 2000개를
잃은 연결은 서버가 끊습니다(다시 연결하세요).

### webhook

`web_server_endpoint` 가 설정되어 있으면 같은 JSON 을 그 주소로 `POST` 합니다. 응답 본문은 쓰지 않습니다.
재시도는 없습니다.

---

## 보내기

### `POST /reply` — 메시지 보내기

```jsonc
{ "type": "text", "room": "18400000000000001", "data": "보낼 내용", "threadId": "3712…" }
```

| `type` | `data` |
|---|---|
| `text` | 문자열. `threadId`(선택)를 주면 그 메시지의 스레드에 답합니다 |
| `image` | base64 문자열, 또는 `{"name":"a.png","b64":"…"}` |
| `image_multiple` | 위 항목의 배열 |
| `video` `audio` `file` `media` | `{"name":"파일명.확장자","b64":"…"}` 하나 |

응답: `{"success":true,"message":"Enqueued"}`.

**"Enqueued" 는 전송 완료가 아닙니다.** 요청은 큐에 들어가 `message_send_rate`(기본 50ms) 간격으로 하나씩
나갑니다. KakaoTalk 이 실제로 보냈는지는 `/ws` 로 돌아오는 봇 자신의 메시지(`current_user`)로 확인합니다.
`room` 이 숫자가 아니면 조용히 버려집니다.

---

## 방·사람

### `GET /rooms`

최근 대화가 있던 방. `?limit=` 1~100 (기본 30).

```json
{ "rooms": [ { "id": "18400000000000001", "name": "우리 팀 채팅방", "updated_at": "1796551234" } ] }
```

### `GET /room/{id}`

방 정보. `{"payload": { "name": "…", … }}` — `payload` 의 나머지 키는 방 종류에 따라 다릅니다.
이름만 필요하면 `GET /room/name/{id}` → `{"payload":{"name":"…"}}`.

### `GET /room/{id}/members`

```json
{ "payload": { "members": [ { "user_id": 400000001, "nickname": "홍길동", "profile_image_url": "https://…" } ] } }
```

### `GET /room/{id}/links`

오픈채팅방의 링크 정보. 오픈채팅이 아니면 `payload: null`.

```json
{ "payload": { "id": 1234, "name": "…", "url": "https://open.kakao.com/o/…", "image_url": "…",
               "member_limit": 300, "searchable": 1, "description": "…" } }
```

### `GET /user/{id}`

```json
{ "payload": { "id": 400000001, "name": "홍길동", "profile_image_url": "https://…" } }
```

이름만: `GET /user/name/{id}`. 찾지 못하면 `name: null`.

---

## 메시지 조회

조회 결과의 메시지는 모두 `/ws` 프레임과 같은 모양입니다.

### `GET /chat/{room}/messages`

방의 메시지를 페이지로 읽습니다. 기본은 최신부터.

| 쿼리 | 뜻 |
|---|---|
| `limit` | 1~100 (기본 50) |
| `before` / `after` / `around` | 기준 메시지 ID. 셋 중 하나만. `before` 는 그보다 이전(내림차순), `after` 는 이후(오름차순) |
| `user_id` | 이 사람이 보낸 것만 |
| `types` | 쉼표로 구분한 [메시지 종류](#ws-ws--새-메시지-받기) |
| `from_created_at` / `to_created_at` | 초 단위 시각 범위 |

```json
{ "payload": { "items": [ { "msg": "…", "room": "…", "sender": "…", "json": { … } } ],
               "next_cursor": "3712345678901234000", "has_more": true } }
```

다음 페이지: `?before=<next_cursor>` (오름차순으로 읽는 중이면 `?after=`).

### `GET /chat/{id}`

메시지 ID 하나. `{"payload": { …프레임… }}`. 없으면 `{"success":false,"message":"log not found"}`.

### `GET /chat/{id}/deleted`

삭제된 메시지의 원본을 찾습니다. 삭제 표시 행의 ID 와 원본 ID 어느 쪽을 넣어도 됩니다.
KakaoTalk 은 삭제할 때 원본 행을 지우지 않고 삭제 표시 행을 따로 남기기 때문에 가능합니다.

```json
{ "payload": { "deleted": true, "who": "writer", "log_id": "3712…", "marker_id": "3713…",
               "original_exists": true, "original": { …프레임… } } }
```

`who`: `writer`(작성자가 삭제) / `admin`(방장이 가림). 삭제된 메시지가 아니면
`{"success":false,"message":"not a deleted message"}`.

### `GET /chat/{id}/prev/{n}` · `/next/{n}`

같은 방에서 그 메시지의 n번째 앞/뒤 메시지. `before` 는 `prev`, `after` 는 `next` 의 다른 이름입니다.

### `GET /reactions/{id}`

```json
{ "payload": { "reactions": [ { "id": 1, "emotion_id": "…", "count": 2, "label": "…" } ] } }
```

### `POST /search`

본문 검색. KakaoTalk 의 암호화된 검색 색인(`crypto_database`)을 읽습니다.

```jsonc
{ "query": "회의", "limit": 50,
  // 아래는 선택. 하나라도 주면 결과에 방·보낸이·시각이 채워집니다
  "room": 18400000000000001, "user_id": 400000001, "types": ["text"],
  "from_created_at": 1796500000, "to_created_at": 1796600000 }
```

```json
{ "hits": [ { "id": 3712345678901234567, "preview": "…회의 자료…", "chat_id": "…", "user_id": "…",
              "created_at": "…", "type_name": "text", "room_name": "…", "sender_name": "…" } ] }
```

색인을 열 수 없으면 `hits: []` 입니다. [`/process-status`](#get-process-status) 의 `sqlcipher` 로 원인을 봅니다.

---

## DB

### `POST /query`

KakaoTalk DB 에 SQL 을 실행합니다. `KakaoTalk.db` 는 `db1`(기본), `KakaoTalk2.db` 는 `db2`,
`multi_profile_database.db` 는 `db3` 으로 붙어 있습니다.

```jsonc
{ "query": "SELECT _id, chat_id, user_id, message, v FROM chat_logs WHERE chat_id = ? ORDER BY _id DESC LIMIT 5",
  "bind": ["18400000000000001"] }
// 여러 개를 한 번에
{ "queries": [ { "query": "…", "bind": [] }, { "query": "…", "bind": [] } ] }
```

응답: `{"data":[ { "열": "값" } ]}` (여러 개면 `data` 가 배열의 배열). 모든 값은 문자열 또는 null.
실패하면 `{"data":[],"error":"…"}`.

**자동 복호화.** 결과 행에 `message`/`attachment` 와 함께 `user_id`·`v`(enc) 가 있으면 복호화해서 돌려줍니다.
`nickname`, `profile_image_url` 계열은 `enc` 열과 함께 조회하면 복호화됩니다.

**읽기 전용 `[EX]`.** `SELECT`, `WITH … SELECT`, `VALUES`, `EXPLAIN` 만 허용합니다. 그 밖의 문장은
`error: "write statements are disabled on /query …"` 로 거절됩니다. `IRIS_QUERY_WRITE=on` 으로 실행하면
upstream 처럼 모든 SQL 을 받습니다.

### `POST /decrypt`

```jsonc
{ "enc": 31, "b64_ciphertext": "…", "user_id": 400000001 }   // user_id 를 빼면 봇 계정 ID
```

`{"plain_text":"…"}`. 실패하면 `plain_text` 가 `"Error: …"` 로 시작합니다.

### `DELETE /chat/logs`

`?days=7` — 그보다 오래된 `chat_logs` 행을 KakaoTalk DB 에서 **실제로 지웁니다**. 소수 가능(`0.5` = 12시간).
`{"payload":{"deleted":1234,"cutoff_days":7.0}}`. 되돌릴 수 없습니다.

---

## 계정

### `GET /aot`

KakaoTalk 로그인 세션 토큰을 돌려줍니다. 카카오링크 전송 등에 씁니다.

```json
{ "success": true, "aot": { "access_token": "…", "refresh_token": "…", "token_type": "…", "d_id": "…" } }
```

**이 값은 계정 그 자체입니다.** 유출되면 다른 사람이 그 계정으로 행동할 수 있습니다. Iris-EX 가 모든 경로에
토큰을 요구하는 가장 큰 이유입니다.

---

## 설정

### `GET /config`

```json
{ "bot_name": "Iris", "bot_http_port": 3000, "web_server_endpoint": "", "db_polling_rate": 100,
  "message_send_rate": 50, "bot_id": 400000001 }
```

기본값과 같은 필드는 응답에서 빠집니다 — 빈 `web_server_endpoint`, `bot_id` 0,
`broadcast_types`(필터 없음), `include_system_events`(`true`), `enable_extension`(`false`).
없는 필드는 기본값으로 읽으세요.

### `POST /config/{name}`

| `name` | 본문 | 뜻 |
|---|---|---|
| `botname` | `{"botname":"…"}` | 봇 이름 |
| `endpoint` | `{"endpoint":"http://…"}` | webhook 주소. 빈 문자열이면 끔 |
| `dbrate` | `{"rate":100}` | 폴링 간격(ms). `[EX]` 파일 감시가 살아 있으면 이 값과 1000ms 중 큰 쪽이 안전망 간격이 됩니다 |
| `sendrate` | `{"rate":50}` | 메시지 전송 간격(ms) |
| `botport` | `{"port":3000}` | 서버 포트. **데몬을 다시 시작해야 적용**됩니다 |
| `types` | `{"types":["text","photo"]}` | 내보낼 메시지 종류. 빈 배열이면 필터 해제 |
| `systemevents` | `{"enable":false}` | 시스템 이벤트 포함 여부 |
| `extension` | `{"enable":true}` | 프레임에 `extension` 포함 여부. webhook 에도 적용됩니다 |

`rate`·`port` 는 숫자와 숫자 문자열 모두 받습니다. 응답: `{"success":true,"message":"success"}`.
설정은 기기의 `/data/local/tmp/config.json` 에 저장됩니다.

---

## 상태·제어

### `GET /healthz` `[EX]`

인증 없이 `ok` 만 돌려줍니다. 살아 있는지 확인하는 용도입니다.

### `GET /ex/info` `[EX]`

```jsonc
{ "name": "Iris-EX", "version": "0.1.0",
  "auth": { "enabled": true, "source": "file" },            // env | file | generated | none
  "tls": { "enabled": true, "source": "self-signed",        // files | self-signed
           "fingerprint_sha256": "AB:CD:…", "not_after_ms": 2111111111000 },
  "bot_id": "400000001",                                    // 문자열 (64비트)
  "realtime": { "mode": "inotify", "active": true,          // inotify | polling (…)
                "effective_poll_ms": 1000,                  // 지금 실제로 쓰는 폴링 간격
                "watched_dir": "/data/data/com.kakao.talk/databases",
                "events": 1820, "pokes": 904, "last_event_at_ms": 1796551234567 },
  "query_write_enabled": false }
```

`events` 는 받은 파일 변경 알림 수, `pokes` 는 그 때문에 실제로 DB 를 확인한 횟수입니다.

### `GET /process-status`

데몬 전체 상태. `server_running`, `db_observing`, `port`, `bot_id`, `bot_id_resolved`, `bot_name`,
`web_server_endpoint`, `db_polling_rate`, `message_send_rate`, `uptime_ms`, `ws_subscribers`,
`sqlcipher`(`loaded`/`path`/`source`/`foreign`/`crypto_database_readable`/`crypto_user_database_readable`),
`logs`(데몬 로그 최근 60줄 — `{timeMs, level, source, message}`),
`last_logs`(최근 받은 메시지 50개 — `_id, chat_id, user_id, message, created_at, room_name, user_name`).

`bot_id_resolved` 가 `false` 면 봇 계정 ID 를 아직 찾지 못한 것이고, 봇 자신의 메시지를 복호화하지
못합니다. ID 는 봇 계정이 보낸 메시지에서 찾으므로, 봇 계정으로 보낸 메시지가 DB 에 하나도 없을 때 생깁니다.

### `POST /process-command`

`{"command":"restart"}` — HTTP 서버를 다시 엽니다. `{"command":"stop"}` — 서버와 메시지 감지·전송을
모두 멈춥니다(프로세스는 남습니다). `stop` 뒤에는 밖에서 데몬을 다시 실행해야 합니다.

### 대시보드

`GET /dashboard` `[EX]` — 새 대시보드. 로그인하지 않았으면 토큰 입력 화면이 나옵니다.
`/dashboard?token=<토큰>` 으로 열면 쿠키를 심고 `/dashboard` 로 돌려보냅니다.
`GET /dashboard/classic` — upstream 의 설정 화면. `GET /dashboard/status` — upstream 화면이 쓰는 상태 JSON.

### Swagger

`GET /swagger` (Swagger UI — 브라우저가 CDN 에서 UI 를 받아옵니다), `GET /openapi.json` (OpenAPI 3.1).
upstream 이 만드는 명세라서 `[EX]` 엔드포인트는 들어 있지 않습니다.
