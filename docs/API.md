# API 레퍼런스

Iris-EX 가 여는 HTTP·WebSocket 인터페이스 전체입니다. `[EX]` 표시가 없는 것은 upstream Iris 와 같습니다.
코드(`IrisServer.kt`, `ex/ExServer.kt`) 기준으로 적었고, 실행 중인 데몬의 `/swagger` 에서도 볼 수 있습니다.

- 기본 주소: `http://<기기>:3000` (`IRIS_TLS=on` 이면 `https://`, WebSocket 은 `wss://`)
- 모든 요청에 토큰이 필요합니다 `[EX]` — `Authorization: Bearer <토큰>`, `X-Iris-Token: <토큰>`,
  또는 `?token=<토큰>`. 없거나 틀리면 `401 {"status":false,"message":"unauthorized"}`.
- 요청 본문은 `Content-Type: application/json`.
- **ID 는 64비트 정수**입니다. JavaScript 에서는 `Number` 로 읽으면 값이 바뀌므로 문자열로 다루세요.
- 모든 응답에 `X-Request-Id` 헤더가 붙습니다 `[EX]`. 요청에 `X-Request-Id`(영문·숫자·`._-`, 64자까지)를 넣으면
  그 값을 그대로 쓰고, 아니면 새로 만듭니다. 그 요청을 처리하는 동안 찍힌 로그 줄에 같은 ID 가 붙습니다
  ([`/ex/logs`](#get-exlogs-ex) 의 `request_id`).
- 처리 중 예외는 `500 {"status":false,"message":"…"}` 로 나옵니다. 조회 계열은 대부분 200 과 함께
  `error` 필드로 알려 줍니다.

## 목차

| 분류 | 엔드포인트 |
|---|---|
| 이벤트 | [`WS /ws`](#ws-ws--새-메시지-받기), [webhook](#webhook) |
| 보내기 | [`POST /reply`](#post-reply--메시지-보내기), [`GET /ex/reply/{id}`](#get-exreplyid-ex--보낸-결과), [`WS /ex/ws`](#ws-exws-ex--보낸-결과-이벤트) |
| 방·사람 | [`GET /rooms`](#get-rooms), [`GET /room/{id}`](#get-roomid), [`/room/{id}/members`](#get-roomidmembers), [`/room/{id}/links`](#get-roomidlinks), [`GET /user/{id}`](#get-userid) |
| 메시지 조회 | [`GET /chat/{room}/messages`](#get-chatroommessages), [`GET /chat/{id}`](#get-chatid), [`/chat/{id}/deleted`](#get-chatiddeleted), [`/chat/{id}/prev/{n}`](#get-chatidprevn--nextn), [`GET /reactions/{id}`](#get-reactionsid), [`POST /search`](#post-search) |
| DB | [`POST /query`](#post-query), [`POST /decrypt`](#post-decrypt), [`DELETE /chat/logs`](#delete-chatlogs) |
| 계정 | [`GET /aot`](#get-aot) |
| 설정 | [`GET /config`](#get-config), [`POST /config/{name}`](#post-configname) |
| 상태·제어 | [`GET /healthz`](#get-healthz-ex), [`GET /ex/info`](#get-exinfo-ex), [`GET /ex/logs`](#get-exlogs-ex), [`POST /ex/sender/refresh`](#post-exsenderrefresh-ex), [로그 파일](#로그), [`GET /process-status`](#get-process-status), [`POST /process-command`](#post-process-command), [`/dashboard`](#대시보드), [`/swagger`](#swagger) |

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

응답: `{"success":true,"message":"Enqueued","ex_request_id":"5f0c…"}`. `ex_request_id` `[EX]` 는 Iris-EX 가
더한 필드이고, 나머지는 upstream 과 같습니다 (필드를 하나 더 받아도 기존 클라이언트는 그대로 동작합니다).

**"Enqueued" 는 전송 완료가 아닙니다.** 요청은 큐에 들어가 `message_send_rate`(기본 50ms) 간격으로 하나씩
나갑니다. 실제로 방에 나갔는지는 `ex_request_id` 로 [`GET /ex/reply/{id}`](#get-exreplyid-ex--보낸-결과) 를
조회하거나 [`WS /ex/ws`](#ws-exws-ex--보낸-결과-이벤트) 로 받습니다.
`room` 이 숫자가 아니면 upstream 은 조용히 버립니다 — Iris-EX 는 그 요청을 바로 `failed` 로 적습니다.

### `GET /ex/reply/{id}` `[EX]` — 보낸 결과

```jsonc
{ "id": "5f0c…", "type": "text", "room": "18400000000000001",
  "state": "delivered",                 // pending | delivered | timeout | failed
  "requested_at_ms": 1796551234000,
  "attempted_at_ms": 1796551234050,     // 큐에서 꺼내 보내기 시작한 시각 (아직이면 없음)
  "resolved_at_ms": 1796551234400,      // 결과가 난 시각
  "log_id": "3712345678901234567",      // delivered: 확인된 봇 메시지의 ID (/chat/{id} 에 쓰는 값)
  "late": true,                         // timeout 뒤에 도착해 delivered 가 됨 (그때만)
  "error": "…" }                        // timeout·failed 의 이유
```

값이 없는 필드는 빠집니다. 모르는 ID 는 `404 {"status":false,"message":"unknown or expired request id"}` —
잘못된 ID, 결과가 난 지 10분이 지나 잊은 ID, 데몬이 다시 뜨기 전의 ID 가 모두 여기에 해당합니다.

**판정.** KakaoTalk 은 보낸 메시지를 자기 DB 에 봇 자신의 행으로 남깁니다. DB 감시가 읽는 새 행 가운데
아래를 모두 만족하는 것이 있으면 `delivered` 입니다 (`/config/types` 필터와 상관없이 봅니다).

- 봇 자신의 행: `v.isMine` 이 `true` 이거나 `user_id` 가 봇 계정 ID
- 같은 `chat_id`, `created_at` 이 큐에서 꺼내 보내기 시작한 시각(1초 단위) 이후. 아직 보내지 않은 요청은
  같은 내용의 행이 생겨도(예: 봇 계정으로 직접 보낸 같은 말) 확인하지 않습니다
- 텍스트: 복호화한 본문이 보낸 본문과 같음 (줄바꿈 `\r\n`→`\n`, 앞뒤 공백 무시). 긴 메시지는 앞부분만 저장되므로,
  저장된 본문이 100자 이상이고 보낸 본문의 앞부분이면 같은 것으로 봅니다
- 사진(`image`·`image_multiple`): 사진 종류의 행 (type 2·11·18·27, 오픈채팅 비트 무시).
  `video`·`audio`·`file`·`media`: 텍스트가 아닌 행

큐는 차례대로 나가므로, 같은 방에 같은 내용을 여러 번 보내면 오래된 요청부터 짝을 짓습니다. 큐에서 오래 기다려
`timeout` 이 된 요청도 나중에 나가면 그 요청에 묶입니다. 전송 루프를 멈추거나 다시 세울 때의 취소는 실패로 세지 않습니다.

| 상태 | 언제 |
|---|---|
| `pending` | 기다리는 중 |
| `delivered` | 위 조건의 행이 생김 |
| `timeout` | 전송을 시작하고 `IRIS_REPLY_CONFIRM_S`(기본 10초) 안에 행이 생기지 않음, 또는 큐에서 `IRIS_REPLY_QUEUE_TIMEOUT_S`(기본 60초) 안에 전송이 시작되지 않음. 그 뒤에라도 행이 생기면 `delivered` + `late` 로 바뀝니다 |
| `failed` | 보내다 예외가 남, 안드로이드가 알림 답장 서비스를 거절함(`startService` 가 `null`·`"!"`·`"!!"`·`"?"` 를 돌려줌 — 예외가 나지 않는 거절), 또는 `room` 이 숫자가 아님 |

본문은 메모리에서 비교에만 쓰고 응답·이벤트·로그에 내보내지 않습니다. 요청은 최대 1000개, 결과가 난 뒤 10분까지 기억합니다.

### `WS /ex/ws` `[EX]` — 보낸 결과 이벤트

결과가 날 때마다(`delivered`·`timeout`·`failed`) 프레임이 하나씩 옵니다. upstream `/ws` 의 형식
(`{msg, room, sender, json}`)을 깨지 않으려고 따로 연 경로입니다. 토큰은 다른 경로와 같습니다.

```json
{ "ex_event": "reply", "reply": { "id": "5f0c…", "type": "text", "room": "…", "state": "timeout", "…": "위와 같음" } }
```

`ex_event` 로 종류를 나눕니다(지금은 `reply` 하나). 연결이 끊긴 동안의 결과는 다시 보내지 않으므로
필요하면 `GET /ex/reply/{id}` 로 확인합니다.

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

`?deep=1` 을 붙이면 보내는 길도 봅니다: 텍스트·미디어 중 하나라도 `degraded`([`/ex/info`](#get-exinfo-ex) 의
`send`)이면 `503` 과 `degraded`, 아니면 `200 ok`. 붙이지 않은 기본 응답은 그대로입니다. 감시 도구가
"프로세스는 살아 있는데 메시지가 안 나가는" 상태를 잡게 하려는 것입니다. `/healthz` 는 인증 없이 열려 있으므로
`?deep=1` 도 토큰 없이 답합니다 — 드러나는 것은 `ok`/`degraded` 한 단어뿐이고, 이유·수치·방 정보는
토큰이 필요한 `/ex/info` 에만 있습니다. 값은 정확히 `1` 이어야 합니다(`deep=true` 는 기본 응답).
`degraded` 일 때 무엇을 볼지는 [README 의 "답장이 안 나갈 때"](../README.md#답장이-안-나갈-때).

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
  "query_write_enabled": false,
  "send": { "confirm_timeout_ms": 10000, "queue_timeout_ms": 60000, "degraded_after": 3,
            "queue_length": 0,                              // Replier 큐에 남은 요청 (텍스트·미디어 공용)
            "text":  { "status": "ok",                      // ok | degraded
                       "pending": 0,                        // 결과를 기다리는 요청
                       "last_delivered_at_ms": 1796551234400,
                       "consecutive_timeouts": 0, "consecutive_failures": 0,
                       "delivered": 812, "timeouts": 1, "failures": 0,
                       "last_error": "…", "last_error_at_ms": 1796550000000 },
            "media": { "status": "ok", "pending": 0, "consecutive_timeouts": 0, "consecutive_failures": 0,
                       "delivered": 12, "timeouts": 0, "failures": 0 },
            "unattributed_failures": 0 },                   // 어느 전송인지 모르는 실패 (전송 시작 전의 예외)
  // 아래는 기능별 구역입니다. 데몬이 해당 기능을 켰을 때만 있습니다.
  "sender": { … },   // 답장에 쓰는 값 — 아래 표
  "kakao": { … },    // 카카오톡 상태 — 아래 표
  "sender_auto_refresh": { … },   // 확인되지 않은 텍스트 답장 뒤 저절로 다시 읽기 — 아래 표
  "logs": { … } }    // 로그 파일·버퍼 — 아래 표
```

`events` 는 받은 파일 변경 알림 수, `pokes` 는 그 때문에 실제로 DB 를 확인한 횟수입니다.

`send` `[EX]` 는 [`/reply`](#post-reply--메시지-보내기) 의 보내는 길(텍스트는 알림 답장, 미디어는 공유 인텐트)별
상태입니다. 확인된 전송(`delivered`) 없이 `timeout`·`failed` 가 `degraded_after`(`IRIS_REPLY_DEGRADED_AFTER`)번
이어지면 `degraded` 가 되고, 확인된 전송이 하나 생기면(`late` 포함) `ok` 로 돌아갑니다. 큐에서 나가지 못한 `timeout` 도
셉니다. 보내는 것이 없으면 바뀌지 않으므로 `last_delivered_at_ms` 를 같이 보세요. 데몬이 시작된 뒤의 값입니다.

기능별 구역은 각 기능이 따로 등록합니다(`ex/ExInfoSections.kt`). 구역 하나를 만들다 실패하면 그 구역만
`{"error":"…"}` 가 됩니다.

**`sender`** — 텍스트 답장의 `noti_referer` 와 `recipient_id`. upstream 은 둘을 기동할 때 한 번 읽지만,
Iris-EX 는 텍스트 답장마다 referer 파일의 mtime·크기를 확인해 바뀌었으면 다시 읽습니다
([구조](ARCHITECTURE.md#답장에-쓰는-값-다시-읽기)). **referer 값 자체는 어디에도 내보내지 않습니다** — 해시만 나옵니다.

| 필드 | 뜻 |
|---|---|
| `referer_known` | referer 를 읽은 적이 있는가. `false` 면 upstream 이 기동 때 읽은 값(없으면 `"Iris"`)을 씁니다 |
| `referer_hash` | `sha256:` + 앞 12자리. 바뀌었는지만 볼 수 있습니다 |
| `referer_changes`, `referer_changed_at_ms` | 데몬이 뜬 뒤 값이 바뀐 횟수와 마지막 시각 |
| `referer_sources` | 보는 파일(`files/datastore/Hardware.preferences_pb` — 26.10+, `shared_prefs/KakaoTalk.hw.perferences.xml` — 그 이전) 마다 `path`, `exists`, `mtime_ms`, `size` |
| `last_check_at_ms` | 마지막으로 파일을 확인한 시각 (= 마지막 텍스트 답장) |
| `read_failures`, `last_error` | 다시 읽기에 실패한 횟수와 마지막 이유. 실패하면 이전 값을 계속 쓰고 5초 뒤 다시 시도합니다 |
| `recipient_id`, `recipient_id_changes`, `recipient_id_changed_at_ms` | DB 에서 다시 찾은 봇 계정 ID. `null` 이면 저장된 `bot_id` 를 씁니다. 찾지 못하면 30초 간격으로 다시 찾습니다 |
| `refreshes`, `last_refresh_reason`, `last_refresh_at_ms` | 강제로 다시 읽은 횟수와 이유 (`start`, `api`, `kakao:process`, `reply:timeout`, `reply:failed` …) |

**`sender_auto_refresh`** — 보낸 텍스트 답장이 [`timeout`·`failed`](#get-exreplyid-ex--보낸-결과) 로 끝나면
`sender` 를 저절로 다시 읽습니다(이유 `reply:timeout`·`reply:failed`). 장애 중 답장마다 다시 읽지 않도록
30초에 한 번만 합니다. 큐에서 나가지도 못한 `timeout`, 미디어, 숫자가 아닌 방은 해당하지 않습니다.
로그에는 `SenderAutoRefresh: text reply timeout — refreshing sender state (…)` 가 남습니다.

| 필드 | 뜻 |
|---|---|
| `min_interval_ms` | 최소 간격 (30000) |
| `triggered`, `last_at_ms`, `last_reason` | 저절로 다시 읽은 횟수, 마지막 시각과 이유 |
| `skipped`, `last_skipped_at_ms` | 30초 안이라 건너뛴 횟수와 마지막 시각 |
| `failures`, `last_error` | 다시 읽다 예외가 난 횟수와 마지막 예외. referer 를 읽지 못한 것은 예외가 아니라 `sender.read_failures` 에 셉니다 |

**`kakao`** — 카카오톡 쪽 상태. 30초마다(`IRIS_EX_KAKAO_POLL_MS`) 확인하고, 텍스트 답장 직전에도 카카오톡
프로세스의 시작 시각이 그대로인지 봅니다. 무엇이든 바뀌면 로그에 `KakaoState: changed [...]` 를 남기고
`sender` 를 다시 읽게 합니다.

| 필드 | 뜻 |
|---|---|
| `version_name`, `version_code`, `last_update_time` | `dumpsys package com.kakao.talk` 의 값 (`last_update_time` 은 기기 시간대 그대로) |
| `pid`, `process_start_ms` | 카카오톡 주 프로세스(`com.kakao.talk`)와 시작 시각 (`/proc`) |
| `referer_source_mtime_ms` | referer 파일 중 가장 최근 mtime |
| `changes`, `last_change`, `last_change_at_ms` | 바뀐 횟수, 마지막으로 바뀐 항목(`version`, `last_update_time`, `process`, `referer_mtime`), 시각 |
| `polls`, `last_poll_at_ms`, `last_error` | 확인 횟수, 마지막 확인 시각, 읽지 못한 항목 (읽지 못한 값은 이전 값을 유지) |

**`logs`** — `file`(로그 파일 경로, 꺼져 있으면 `null`), `bytes_written`, `rotations`, `write_errors`, `last_error`,
`ring_size`/`ring_capacity`/`last_seq`(`/ex/logs` 버퍼), `stdout_capped`(아래 [로그](#로그)).

### `GET /ex/logs` `[EX]`

최근 데몬 로그(최대 1000줄)를 읽습니다. 읽기 전용이고 토큰이 필요합니다.
`?since=<seq>` 보다 뒤의 줄을 오래된 것부터 `?limit=` 줄(기본 200, 최대 500)까지 돌려줍니다.

```jsonc
{ "entries": [ { "seq": 812, "time_ms": 1796551234567, "level": "INFO",   // INFO = stdout, ERROR = stderr
                 "message": "SenderState: referer changed sha256:… -> sha256:…",
                 "request_id": "9f1c…" } ],                               // HTTP 요청 처리 중에 찍힌 줄만
  "next": 812,      // 다음 요청의 since
  "more": false,    // limit 때문에 남은 줄이 있다
  "gap": false }    // since 이후의 줄 일부가 이미 버퍼에서 밀려났다
```

줄은 [로그 파일](#로그)과 같은 규칙으로 걸러져 있습니다. upstream 의 `/process-status` 의 `logs` 는 upstream 메모리 로그로,
`[EX]` 비밀 값(upstream 이 기동 때 찍는 referer — `NotificationReferer extracted: …`, `referer=…`)만 응답할 때
`<redacted sha256:…>` 로 바꿉니다. 메시지 본문(webhook 로그)은 빼지 않습니다.

### `POST /ex/sender/refresh` `[EX]`

referer 와 recipient_id 를 지금 다시 읽고, 위 `sender` 구역과 같은 JSON 을 돌려줍니다. 파일이 바뀌지 않았어도
읽습니다. 텍스트 답장이 확인되지 않으면 데몬이 저절로 부르므로([`sender_auto_refresh`](#get-exinfo-ex)) 봇이 따로
부를 일은 드뭅니다. 30초 제한이 없으니 확인하고 싶을 때 바로 쓸 수 있습니다(코드에서는 `SenderState.refresh(reason)`,
다른 캐시를 같이 버리려면 `SenderState.addRefreshListener { … }`).

### 로그

`[EX]` upstream 은 데몬 출력을 메모리에 200줄만 두고, 기동 스크립트가 출력을 `/dev/null` 로 버려서 다시 시작하면
아무것도 남지 않았습니다. Iris-EX 는 출력 전체를 아래 두 곳에 남깁니다.

| 위치 | 내용 | 크기 |
|---|---|---|
| `<작업 폴더>/logs/iris.log` (기본 `/data/local/tmp/Iris.work/logs/`) | 데몬이 찍는 모든 줄 + 시각·수준·요청 ID | 1 MiB 에서 `iris.log.1` … `.3` 으로 회전 |
| `<작업 폴더>/iris.out` | `iris_control start`(·`.ps1`)가 넘긴 stdout/stderr — 데몬이 Java 로그를 쓰기 전 오류까지 | 시작할 때 이전 것을 `iris.out.1` 로. 한 번 실행에 8 MiB 까지, 그 뒤는 `iris.log` 에만 |

두 곳과 `/ex/logs` 모두 같은 규칙으로 거릅니다.

- **referer 같은 비밀 값은 언제나** `<redacted sha256:…>` 로 바뀝니다.
- **메시지 본문은 기본으로 뺍니다.** webhook 로그(`JSON Data being sent:`, `HTTP Response Body:`)는 줄 전체를
  (본문이 여러 줄이면 이어지는 줄도 `<omitted body line>` 으로),
  다른 줄의 JSON `msg`·`message`·`attachment`·`supplement`·`reply_message`·`data` 값은 `<omitted>` 로 바꿉니다.
  `IRIS_EX_LOG_BODIES=on` 일 때만 남깁니다.

파일과 폴더는 소유자(root)만 읽을 수 있습니다(0600·0700). 설정: `IRIS_EX_LOG=off`(파일을 쓰지 않음),
`IRIS_EX_LOG_MAX_BYTES`(기본 1048576, 최소 4096), `IRIS_EX_LOG_FILES`(회전 파일 수, 기본 3, 1~20),
`IRIS_EX_STDOUT_MAX_BYTES`(stdout 상한, 기본 8388608, `0` 은 무제한).

```bash
adb shell su root tail -n 100 /data/local/tmp/Iris.work/logs/iris.log
```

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
