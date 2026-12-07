# 기기 검증

단위 테스트로는 알 수 없는 것 — 실제 안드로이드에서 데몬이 뜨는지, 파일 감시가 정말 빠른지, TLS 가 되는지 — 를
확인한 기록과, 같은 확인을 다시 돌리는 방법입니다.

카카오톡에 로그인할 수 있는 환경이 아니어서, 카카오톡 대신 **가짜 데이터(픽스처)** 를 씁니다. 그래서 여기서 확인한
것은 "Iris-EX 가 안드로이드에서 제대로 도는가"까지이고, "진짜 카카오톡과 맞는가"는 아닙니다.
확인하지 못한 것은 [맨 아래](#확인하지-못한-것)에 따로 적었습니다.

## 픽스처

[`tools/fixture/`](../tools/fixture) 는 안드로이드 컨테이너 안에 가짜 `/data/data/com.kakao.talk` 를 만듭니다.

- 카카오톡의 스키마를 베낀 것이 아니라, 데몬이 기동할 때와 새 행을 읽을 때 실제로 건드리는 테이블·컬럼만 넣었습니다
  (`KakaoDB.kt`, `ObserverHelper.kt` 를 읽고 정함): `KakaoTalk.db` 의 `chat_logs`·`chat_rooms`, `KakaoTalk2.db` 의
  `open_link`·`open_chat_member`·`chat_log_meta`, 그리고 ATTACH 만 하는 `multi_profile_database.db`.
- 메시지와 닉네임은 `KakaoDecrypt.kt` 와 같은 알고리즘으로 암호화해서 넣습니다
  ([`lib/kakao-crypt.mjs`](../tools/fixture/lib/kakao-crypt.mjs)). 데몬이 그것을 풀어 원문이 나오는지가 확인 항목입니다.
  열 건에 한 건은 암호화하지 않은 행(`enc` 0)입니다.
- DB 는 컨테이너 안의 `sqlite3` 로 만들고, 쓰는 쪽은 `sqlite3` 셸 하나를 열어 둔 채 메시지마다
  `BEGIN IMMEDIATE … INSERT chat_logs … UPDATE chat_rooms … COMMIT` 을 실행합니다.
- 이름·ID 는 전부 가짜입니다 (`픽스처 그룹방`, `가짜사용자1`, 봇 ID `9000000001`).
- 진짜 카카오톡이 설치된 기기에서는 실행을 거부합니다 (데이터 폴더를 지우고 새로 만들기 때문). 패키지 목록을 읽지 못해도,
  데이터 폴더가 이미 있는데 픽스처가 만든 표시(`.iris-fixture`)가 없어도 거부합니다.

알아 둘 점: 설치되지 않은 패키지의 데이터 폴더는 안드로이드가 **부팅할 때 지웁니다**
(`PackageManager: Destroying /data/user/0/com.kakao.talk … Package com.kakao.talk is unknown`). 컨테이너를 다시 켜면
픽스처를 다시 만들어야 합니다. 검증 스크립트는 매번 새로 만듭니다.

## 다시 돌리는 법

필요한 것: Docker, 커널의 binder, Node.js 22 이상. 포트는 하나도 열지 않습니다 — 스크립트가 컨테이너의 IP 로 직접 접속합니다.

```bash
# 1. 안드로이드 컨테이너 (확인한 이미지를 digest 로 고정)
docker run -d --name iris-fixture --privileged --memory 4g -v iris-fixture-data:/data \
  redroid/redroid@sha256:a3e654caad74faed03cd5ead057a989e06f507778cda678e5d3b9772e0092f1c \
  androidboot.redroid_width=1200 androidboot.redroid_height=1920 androidboot.redroid_dpi=240 \
  androidboot.redroid_gpu_mode=guest androidboot.use_memfd=1
until [ "$(docker exec iris-fixture getprop sys.boot_completed)" = 1 ]; do sleep 1; done

# 2. 전체 확인 (약 8분). 실패가 있으면 종료 코드 1
node tools/fixture/verify.mjs --apk output/Iris-EX.apk --json result.json

# 일부만:  --only start,auth,realtime,burst,journal,polling,mirror,tls,api,dashboard,reply,missing
# 표본 수: --samples 200 (기본)

# 3. 대시보드를 직접 보고 싶을 때
node tools/fixture/fixture.mjs serve --apk output/Iris-EX.apk     # 주소와 토큰 보는 법을 알려 줍니다
node tools/fixture/fixture.mjs insert "아무 메시지"
node tools/fixture/fixture.mjs stop

# 픽스처 도구 자체의 단위 테스트 (기기 없이)
node --test "tools/fixture/test/*.test.mjs"
```

`docker exec` 로 만든 프로세스는 안드로이드 init 의 자식이 아니라 `BOOTCLASSPATH`·`ANDROID_ROOT` 같은 환경변수가
없습니다. 그대로는 `app_process` 도 `sqlite3` 도 죽습니다(ICU 초기화에서 abort). 스크립트는 zygote 의 환경을 빌려
씁니다 ([`lib/android.mjs`](../tools/fixture/lib/android.mjs)). 실제 운영에서는 데몬을 init 서비스로 띄우는 것이 맞고,
그 방식은 [Iris-Box](https://github.com/delivery-junior/Iris-Box) 에서 따로 확인했습니다.

주의: redroid 는 특권 컨테이너이고, 안드로이드의 init 이 호스트의 커널 설정 일부를 바꿉니다
(예: `kernel.modprobe` 를 비워 모듈 자동 적재를 끔). 전용 VM 에서 돌리세요.

## 결과 (2026-12-07)

| | |
|---|---|
| 호스트 | Ubuntu 26.04, 커널 7.0.0-44-generic, x86_64, Hyper-V 게스트 (KVM 없음), ext4 |
| 안드로이드 | redroid 14 (`redroid/redroid@sha256:a3e654ca…0092f1c`, 2024-05-27 빌드), API 34, x86_64, SQLite 3.42.0 |
| Iris-EX | 이 문서를 넣은 PR 의 CI 빌드 (0.1.0 개발판) |
| 확인 | `verify.mjs` 의 항목 모두 통과 (전체 실행 117개), 대시보드는 headless Chromium 으로 따로 확인 (16개) |

### 실시간 감지 — 고친 것이 하나 있습니다

측정한 것은 **쓰는 쪽의 커밋이 끝난 시각 → `/ws` 클라이언트에 프레임이 도착한 시각**입니다 (같은 컴퓨터, 같은 시계).
메시지마다 120~300ms 의 무작위 간격을 두었습니다. "고치기 전"은 같은 날 `main` 의 CI 빌드로 잰 값입니다
(프레임이 온 뒤에 다음 메시지를 넣기 때문에 1초 폴링 주기에 맞물려 0.8초 근처에 몰립니다. 주기와 무관하게 넣으면 0~1초에 고르게 퍼집니다).

| 조건 | 표본 | 중앙값 | p95 | 최대 | 유실 |
|---|---|---|---|---|---|
| inotify, WAL, 커밋마다 fsync (`synchronous=FULL`) — **고치기 전** | 200 | 794 ms | 872 ms | 878 ms | 0 |
| inotify, WAL, 커밋마다 fsync — 고친 뒤 | 200 | 4.2 ms | 5.2 ms | 10.9 ms | 0 |
| inotify, WAL, fsync 없음 (`synchronous=NORMAL`) | 200 | 2.8 ms | 3.9 ms | 11.7 ms | 0 |
| inotify, 롤백 저널 (`journal_mode=DELETE`) | 100 | 4.1 ms | 7.0 ms | 13.2 ms | 0 |
| inotify, `/data_mirror` 경로 감시 (`KAKAOTALK_APP_UID=0`), 쓰기는 `/data/data` 로 | 50 | 3.5 ms | 4.7 ms | 10.4 ms | 0 |
| `IRIS_REALTIME=off` — upstream 과 같은 100ms 폴링 | 200 | 49.0 ms | 88.3 ms | 102.6 ms | 0 |

**찾은 문제.** inotify 이벤트는 `write()` 가 끝난 순간에 옵니다. 그런데 SQLite 의 커밋이 다른 연결에 보이는 것은 그보다
늦습니다 — WAL 은 프레임을 쓰고, `synchronous=FULL` 이면 fsync 까지 한 다음, 공유 메모리의 인덱스를 고쳐야 보입니다.
이벤트를 받자마자 한 번 읽으면 "아직 없음"이 나오고, 그 뒤로는 파일 이벤트가 더 오지 않습니다. 그래서 fsync 하는
쓰기의 메시지는 1초 간격 안전망 폴링 때에야 나갔고, 실시간 감지가 upstream 의 100ms 폴링보다 오히려 느렸습니다.
fsync 를 하지 않는 쓰기(`synchronous=NORMAL`)에서는 이 틈이 아주 짧아 드러나지 않았습니다.

**고친 방법.** 파일 이벤트가 올 때마다 바로 한 번 확인하고, 2·5·12·30·80·200·500ms 뒤에도 확인하도록 예약합니다
(`ex/Realtime.kt` 의 `TrailingChecks`, 새 이벤트가 오면 앞의 예약은 취소). 확인 한 번은 색인을 타는 `count(*)` 하나입니다.
시점은 `IRIS_REALTIME_RECHECK_MS` 로 바꿀 수 있습니다. 진짜 카카오톡이 커밋마다 fsync 를 하는지는 확인하지 못했으므로
두 경우 모두에서 빠르게 만들었습니다.

그 밖에 확인한 것:

- `realtime.mode` 가 `inotify`, `active` 가 `true`, 감시 폴더가 카카오톡 DB 폴더. `app_process` 에서 `FileObserver` 가 동작합니다.
- 메시지 200건에 `events` +541, `pokes` +1528 (다시 확인하는 횟수 포함).
- 다른 마운트(`/data/data`)로 쓴 변경도 `/data_mirror` 쪽 감시에 이벤트로 옵니다.
- 한꺼번에 500건: 커밋 500번(0.45초), 한 트랜잭션에 500건(0.09초), 롤백 저널에서 커밋 500번(0.95초) —
  모두 500건 도착, 순서 그대로, 중복 없음. `/ws` 연결별 버퍼(100건)는 넘치지 않았습니다.
- 롤백 저널에서는 읽는 쪽과 쓰는 쪽이 서로를 잠깐 막습니다. 쓰는 쪽에 대기 시간(안드로이드 기본 2.5초)이 있으면
  문제없이 지나갔고, 대기 시간이 0 인 쓰기는 `database is locked` 로 실패했습니다. 이것은 upstream 의 폴링에도 있는
  성질이지만, 파일 변경 직후에 읽는 방식에서는 더 자주 겹칩니다.

### 기동과 인증

- `CLASSPATH=…/Iris.apk app_process / party.qwer.iris.Main` 으로 뜨고, `/healthz` 가 답할 때까지 약 2.1초.
- `v` 에 `"isMine":true` 가 있는 행에서 봇 ID 를 알아냅니다.
- 토큰 없이는 `/ex/info`, `/config`, `/rooms`, `/process-status`, `/dashboard/status`, `/aot`, `/openapi.json`,
  `POST /query`, `/ws` 가 모두 401. `/healthz` 만 열려 있습니다.
- 데몬이 만든 토큰 파일은 `600 root`, 작업 폴더는 `700`. 토큰 값은 `/ex/info` 에도 로그에도 나오지 않습니다.
- `X-Iris-Token` 헤더, `Authorization: Bearer`, `?token=`, 쿠키 — 네 가지 모두 200. 다시 띄우면 같은 파일을 씁니다
  (`auth.source` 가 `generated` → `file`).

### TLS

- `IRIS_TLS=on` 이면 기기에서 자체 서명 인증서(ECDSA P-256, 10년)를 만들고 TLS 1.3 으로 엽니다.
- `openssl s_client` 로 얻은 SHA-256 지문, Node 의 TLS 연결에서 본 지문, `/ex/info` 의 `fingerprint_sha256` 이 같습니다.
- SAN 에 `localhost`, `127.0.0.1`, `IRIS_TLS_NAMES` 로 준 이름·IP 가 들어갑니다. 그 인증서 하나만 믿게 하면
  (`curl --cacert`) 검증까지 통과하고, 아무것도 주지 않으면 거절됩니다.
- `wss://` 로 프레임이 옵니다. 같은 포트의 평문 HTTP 는 통하지 않습니다. 다시 띄워도 같은 인증서입니다.
- `IRIS_TLS_PLAIN_PORT=3001` 이면 3000 은 HTTPS, 3001 은 평문. 로그인 쿠키는 HTTPS 에서 `iris_token`(Secure),
  평문에서 `iris_token_http` 입니다.

### API 와 대시보드

- `/query`: 조회는 복호화해서 돌려주고, 쓰기 문장 16종(`INSERT`, `UPDATE`, `DELETE`, `DROP`, `CREATE`, `ALTER`,
  `REPLACE`, `ATTACH`, `PRAGMA`, `VACUUM`, `WITH … DELETE`, 주석 뒤에 숨긴 `DELETE`, `EXPLAIN DELETE` 등)은 모두 거절.
  거절 뒤에 행 수·테이블·저널 방식이 그대로입니다. `SELECT 1; DELETE …` 처럼 뒤에 붙인 문장은 엔진이 실행하지 않습니다.
- `/rooms`, `/chat/{room}/messages`(쪽 넘기기, `types` 필터), `/chat/{id}`, `/chat/{id}/prev/1`, `/room/{id}`,
  `/room/{id}/members`, `/user/{id}`, `/decrypt`, `/process-status`, `/openapi.json`, `/swagger` 가 픽스처 내용대로 답합니다.
- `/config/*` 저장 8종 — 대시보드가 보내는 것처럼 숫자를 문자열(`{"rate":"250"}`)로 보내도 저장되고 `config.json` 에 남습니다.
  잘못된 값은 500 으로 거절하고 그대로 둡니다.
- 대시보드 (ssh 터널 너머의 headless Chromium): 쿠키 없이 열면 401 과 토큰 입력 화면, 토큰을 넣으면 쿠키를 받고
  주소창에서 토큰이 사라짐, 화면의 요청(`/ex/info`, `/config`, `/rooms`, `/process-status`)이 모두 200, 콘솔 오류 없음,
  설정 저장과 보내기 확인까지 동작. 밝은·어두운 화면, 데스크톱·휴대폰 폭에서 확인했습니다.
- **찾아서 고친 것**: 서버는 기본값과 같은 항목을 `/config` 응답에서 빼는데 `include_system_events` 는 기본이 켜짐이라,
  대시보드가 "시스템 이벤트 전달"을 꺼짐으로 보여 주었습니다. 없는 항목은 기본값으로 읽게 고쳤습니다.

### 카카오톡이 없을 때

- `/reply` 는 큐에 넣고 `{"success":true,"message":"Enqueued"}` 로 답하며, 데몬은 죽지 않고 계속 DB 를 봅니다.
  이때 로그에는 `IrisServer: text reply sent room=… len=…` 이 남습니다 — 실제로는 아무것도 보내지지 않았는데
  "sent" 라고 적힙니다 (upstream 코드, 고치지 않음. 결과는 `GET /ex/reply/{id}` 로 확인합니다 — 아래
  [전송 결과 확인](#전송-결과-확인--기기-검증-안-됨)).
- `/aot` 는 `success=false`, `/process-status` 의 `sqlcipher` 는 라이브러리는 올라오지만 암호화 DB 는 읽을 수 없음으로 나옵니다.
- 데이터 폴더가 없거나 `databases` 폴더만 있고 DB 가 없으면, 데몬은 이유를 로그에 남기고 **끝납니다**
  (`KakaoTalk data path not found`, `cannot attach KakaoTalk databases`). 빈 DB 파일을 만들어 놓지는 않습니다.
  그래서 데몬을 띄우는 쪽이 DB 가 생길 때까지 기다리거나 다시 띄워야 합니다.

## 전송 결과 확인 — 기기 검증 안 됨

`/reply` 의 결과 확인(`ex_request_id`, `GET /ex/reply/{id}`, `WS /ex/ws`, `/ex/info` 의 `send`, `/healthz?deep=1`,
`startService` 거절 값 기록)은 **JVM 단위 테스트로만** 확인했습니다. 로그인한 카카오톡이 있는 테스트 기기가 없고,
실제 방에 메시지를 보내서는 안 되기 때문입니다. 픽스처(`tools/fixture`)로도 확인하지 않았습니다 — 픽스처에는
알림 답장을 받아 DB 에 봇 행을 쓰는 카카오톡이 없습니다.

계기가 된 운영 사례: `/reply` 가 몇 시간 동안 `Enqueued` 로 답했지만 텍스트는 방에 나가지 않았고(사진과 수신은 정상),
데몬을 다시 띄우자 나았습니다. 그동안 아무 신호가 없었습니다.

단위 테스트(`ReplyTrackerTest`, `ReplyApiTest`, `DefaultWiringTest`)가 확인한 것:

- **받았는데 나가지 않음**: 가짜 전송(서비스는 받아들이고 예외 없음) + 봇 행이 없는 가짜 DB → 10초 뒤 `timeout`,
  3번 이어지면 텍스트 경로 `degraded`, `/healthz?deep=1` 이 503. 미디어 경로는 `ok` 그대로. 확인된 전송 하나로 `ok` 복귀.
- **나감**: 같은 방·같은 본문(줄바꿈·앞뒤 공백 차이 무시)의 봇 행 → `delivered`, `log_id`. 다른 방, 요청보다 이른 행,
  다른 본문, 다른 사람의 행은 짝이 되지 않음. 긴 메시지의 앞부분 일치. `timeout` 뒤에 온 행은 `delivered` + `late`.
- **서비스 거절**: `startService` 가 돌려준 `null`·`"!"`·`"!!"`·`"?"` → `failed` 와 경로 실패. 받아들인 `ComponentName` 은 실패가 아님.
- **예외**: 전송 중 예외는 그 요청의 `failed`, 전송 시작 전 예외는 `unattributed_failures`.
- 큐에서 나가지 못한 요청의 `timeout`(60초), 숫자가 아닌 방, 모르는 `type`, 메모리 상한(개수·시간), DB 감시 쪽 예외를 삼킴,
  `Cursor` 에서 열 읽기, 토큰 없는 조회 401, 모르는 ID 404, `/ex/ws` 로 결과 이벤트.

android.jar 스텁 위의 테스트라 `ComponentName` 의 실제 값, `Cursor` 의 실제 동작, 카카오톡이 봇 행을 쓰는 방식은
확인되지 않았습니다. 진짜 카카오톡에서 확인할 것은 [로드맵](ROADMAP.md#02--운영-관측과-안정성) 에 적었습니다.

## 설치 스크립트 (`install`) — 기기 검증 안 됨

2026-12-07 에 `iris_control`·`iris_control_termux`·`iris_control.ps1` 의 `install` 이 upstream APK 대신 Iris-EX 릴리스
(`ex-v0.1.0` 의 `Iris-EX.apk`)를 받게 고쳤습니다. **기기 검증 안 됨** 입니다. 운영 기기에는 손대지 않습니다.

실제로 확인한 것 (리눅스, 기기 없음):

- `iris_control`·`iris_control_termux` 의 `iris_install` 함수만 떼어 `adb`·`su` 를 흉내 내고 실행: 릴리스에서 APK 와
  `.MD5` 를 실제로 내려받아 MD5 확인 통과, 올리는 명령이 `/data/local/tmp/Iris.apk` 로 펼쳐짐
- `IRIS_APK_URL` 을 주면 APK·MD5 주소가 둘 다 그쪽으로 바뀜, 안 주면 Iris-EX 릴리스
- `releases/latest/download/…` 는 0.1.0 이 미리 보기라 404 — 그래서 태그를 고정함

확인하지 못한 것:

- 실제 기기에 올리고 띄우기까지 (`adb push`, Termux 의 `su` 로 옮기기)
- `iris_control.ps1` — PowerShell 이 없어 실행하지 못함. 바꾼 것은 주소 한 줄과 MD5 파일의 첫 낱말만 읽는 한 줄
  (Iris-EX 의 `.MD5` 는 `해시  Iris-EX.apk` 형식이라 upstream 코드대로면 늘 틀렸음)

## 답장 진단 — 기기 검증 안 됨

2026-12-07 에 넣은 `SenderState`(referer·recipient_id 다시 읽기), `KakaoState`(카카오톡 상태 기록), `ExLog`(남는 로그)는
**기기 검증 안 됨** 입니다. 로그인한 카카오톡이 있는 시험 기기가 없고, 운영 기기에서 메시지를 보내 볼 수 없었습니다.
redroid 픽스처로도 돌리지 않았습니다.

실제로 확인한 것 (JVM 단위 테스트, 기기 없음 — `SenderStateTest`, `KakaoStateTest`, `ExLogTest`, `ExDiagnosticsTest`,
`DiagnosticsWiringTest`, ex/ 줄·분기 100%):

- XML(26.10 이전)과 DataStore(26.10+) 설정 파일을 임시 폴더에 흉내 내고 다시 쓰면 다음 답장에서 새 referer 를 씀.
  같은 크기로 다시 써도 mtime 으로 알아챔. 파일이 깨지거나(쓰다 만 XML·protobuf) 지워지면 이전 값을 쓰고 5초 뒤 다시 읽음
- 봇 계정 ID 는 파일이 바뀌거나 강제로 다시 읽을 때만 DB 에서 다시 찾음. 0·null·예외면 저장된 값
- 가짜 `/proc` 트리에서 주 프로세스(`com.kakao.talk`, `:push` 등 제외)를 찾고 시작 시각 계산. PID·시작 시각이 바뀌면
  `SenderState.refresh("kakao:process")`, 답장 직전 확인으로도 잡힘. 가짜 `dumpsys package` 출력 해석
- 로그 회전(크기·파일 수·가장 오래된 것 삭제·0600), 버퍼 상한과 `?since=` 페이지, `/ex/logs`·`/ex/sender/refresh` 는 토큰
  없이 401, referer 가 로그·`/ex/info`·`/process-status` 의 `logs` 어디에도 그대로 나오지 않음, 응답마다 `X-Request-Id`
- `SenderState`·`KakaoState` 싱글턴을 어느 순서로 초기화해도 서로를 찾음 (새 클래스로더로 확인). 여러 줄 webhook 본문이
  둘째 줄부터도 빠짐 (JDK·Android 의 출력 방식 둘 다)
- `iris_control` 의 기동 명령이 펼쳐지는 모양(셸에서 `adb` 를 흉내 냄)과 리다이렉트·회전 명령을 리눅스 `sh` 로 실행
- APK 빌드 (`assembleDebug`)

확인하지 못한 것:

- 진짜 카카오톡이 업데이트·재시작 때 referer 파일을 다시 쓰는지, 다시 읽은 값으로 답장이 실제로 가는지
- 안드로이드의 `dumpsys package` 실제 출력, `app_process`(root)에서 다른 앱의 `/proc/<pid>/stat` 읽기, `su` 마다 다른
  `sh -c "…; …"` 해석(`iris_control` 의 리다이렉트), 기기의 USER_HZ(100 으로 계산)
- 오래 켜 두었을 때 로그 회전·`iris.out` 상한

### 확인되지 않은 텍스트 답장 뒤 저절로 다시 읽기 — 기기 검증 안 됨

`SenderAutoRefresh`(보낸 텍스트가 `timeout`·`failed` 면 `SenderState.refresh("reply:…")`, 30초에 한 번)도
**기기 검증 안 됨** 입니다. 같은 이유로 진짜 카카오톡에서 답장을 보내 보지 않았습니다.

실제로 확인한 것 (JVM 단위 테스트, 기기 없음 — `SenderAutoRefreshTest`, `ExDiagnosticsTest`, ex/ 줄·분기 100%):

- 보내기 시작한 텍스트가 10초 안에 확인되지 않으면 `TIMEOUT`, 서비스 거절·전송 예외면 `FAILED` 로 한 번씩 알림.
  확인된 텍스트, 큐에서 나가지 못한 `timeout`, 미디어 실패·timeout, 숫자가 아닌 방은 알리지 않음
- 30초 안의 두 번째부터는 건너뛰고 셈, 30초가 지나면 다시 함, 시계가 뒤로 가도 막히지 않음.
  다시 읽다 난 예외는 기록하고 로그에 남김, 알림 함수가 예외를 던져도 전송 추적은 계속됨
- 기본 연결: `Replies` 싱글턴의 텍스트 거절 → `SenderAutoRefresh` → 데몬 스레드에서 `SenderState.refresh("reply:failed")`,
  `/ex/info` 의 `sender_auto_refresh` 구역

확인하지 못한 것: 진짜 장애(카카오톡이 다시 뜬 뒤 텍스트만 사라짐)에서 이 다시 읽기만으로 답장이 다시 나가는지.
나가지 않는다면 원인은 파일에 없는 값(메모리에만 있는 referer 등)이므로 [구조](ARCHITECTURE.md#답장에-쓰는-값-다시-읽기)의
판단을 다시 봅니다.

운영 기기에서 읽기만으로 원인을 좁히는 법:

```bash
adb shell dumpsys package com.kakao.talk | grep -E "versionName|lastUpdateTime"
adb shell ps -A -o PID,STIME,ELAPSED,NAME | grep com.kakao.talk        # 카카오톡 프로세스 시작 시각
adb shell "su -c 'stat -c \"%y %n\" /data/data/com.kakao.talk/shared_prefs/KakaoTalk.hw.perferences.xml /data/data/com.kakao.talk/files/datastore/Hardware.preferences_pb'"
```

`su` 의 인자 형식은 기기마다 다릅니다(`su -c '…'`, `su root sh -c '…'`, `su 0 …`). 한 가지가 안 되면 다른 것을 쓰세요.

설정 파일 mtime 이나 카카오톡 프로세스 시작 시각이 "텍스트가 끊긴 시각" 근처면 이 문서의 가설과 맞습니다.

## 확인하지 못한 것

- **진짜 카카오톡과의 동작 전부.** 실제 행의 복호화, 실제 스키마와의 차이, 카카오톡이 쓰는 저널 방식과 fsync 여부,
  SQLCipher 로 암호화된 DB(검색·사용자 이름), `/aot`.
- **메시지 전송**(`/reply` 가 실제 방에 표시되는지)과 그 결과 확인(`delivered`/`timeout`/`failed` 판정). 알림 답장 경로는 카카오톡이 있어야 합니다.
- **답장 진단**(referer 다시 읽기, 확인되지 않은 답장 뒤 저절로 다시 읽기, 카카오톡 상태 기록, 로그 파일) — [위](#답장-진단--기기-검증-안-됨).
- **ARM64 기기와 실제 휴대폰.** 이번 환경은 x86_64 redroid 하나입니다.
- 오래 켜 두었을 때(며칠)의 메모리·감시 유지, 감시 한도를 넘겼을 때의 동작.
- PEM 인증서를 직접 주는 경우(`IRIS_TLS_CERT`/`IRIS_TLS_KEY`)는 단위 테스트로만 확인했습니다.
