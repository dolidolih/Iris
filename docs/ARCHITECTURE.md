# 구조

Iris 가 무엇이고 어떻게 동작하는지, Iris-EX 가 어디를 고쳤는지 정리합니다.
upstream 코드를 읽고 쓴 분석이고, 기준은 upstream `e63ddd6`(v0.36 이후, 2026-12-04) 입니다.

## 한 문장으로

Iris 는 **카카오톡이 설치된 안드로이드 안에서 root 로 도는 프로세스**입니다. 카카오톡 앱의 SQLite DB 를
직접 읽어 새 메시지를 HTTP/WebSocket 으로 내보내고, 안드로이드의 "알림에서 바로 답장" 기능을 불러
메시지를 보냅니다. 카카오 서버에 직접 접속하지 않습니다 — 서버와 통신하는 것은 언제나 진짜 카카오톡 앱입니다.

```
        ┌────────────────────── 안드로이드 (실기기 또는 redroid 컨테이너) ───────────────────────┐
        │                                                                                      │
        │   카카오톡 앱 ──쓰기──▶ KakaoTalk.db (+ -wal)          ◀──읽기── Iris (root, app_process) │
        │       ▲                                                             │   ▲            │
        │       └──── 알림 답장 인텐트 (system_server binder) ◀───────────────┘   │            │
        └──────────────────────────────────────────────────────────────────── HTTP/WS :3000 ───┘
                                                                                  │
                                                              봇 (node-iris, irispy-client 등)
```

## 실행 방식

- APK 로 빌드하지만 **설치하지 않습니다**. `/data/local/tmp/Iris.apk` 에 올려 두고
  `CLASSPATH=/data/local/tmp/Iris.apk app_process / party.qwer.iris.Main` 으로 실행합니다.
  `app_process` 는 안드로이드 런타임에서 임의의 Java 클래스를 실행하는 시스템 도구입니다.
- 앱이 아니므로 `Context` 가 없습니다. 그래서 SharedPreferences·AssetManager·nativeLibraryDir 같은
  앱 전용 기능 대신 JSON 파일(`Configurable`), 클래스로더 리소스(`AssetManager`), 직접 추출한
  네이티브 라이브러리(`SqlCipherNative`)를 씁니다.
- root 여야 하는 이유: 다른 앱(카카오톡)의 데이터 폴더를 읽고, system_server 에 인텐트를 대신 보내야 합니다.

## 메시지를 읽는 길

1. **DB 붙이기** (`KakaoDB`). 메모리 DB 를 열고 카카오톡의 `KakaoTalk.db`(→`db1`), `KakaoTalk2.db`(→`db2`),
   `multi_profile_database.db`(→`db3`)를 `ATTACH` 합니다. 경로는 `PathUtils` 가 찾습니다 — 26.10 부터 생긴
   계정별 하위 폴더, `/data_mirror` 경로까지 처리합니다.
2. **새 행 찾기** (`DBObserver` → `ObserverHelper.checkChange`). 마지막으로 본 `_id` 보다 큰 `chat_logs`
   행을 순서대로 읽습니다.
   - upstream: 100ms 마다 반복합니다.
   - **Iris-EX**: `ex/Realtime` 이 DB 폴더를 inotify 로 지켜보다가 `KakaoTalk.db-wal` 이 수정되면
     `DBObserver.pokeNow()` 로 즉시 한 번 돌립니다. 카카오톡은 SQLite WAL 모드로 쓰기 때문에 커밋마다
     이 파일이 바뀝니다. 연속된 알림은 `Coalescer` 가 "대기 중인 확인 1개"로 합칩니다. 정기 폴링은
     1초 간격 안전망으로 남습니다. 알림은 쓰기가 끝난 순간에 오고 커밋은 그보다 조금 늦게(fsync 뒤)
     보이므로, `TrailingChecks` 가 마지막 알림 뒤 2~500ms 사이에 몇 번 더 확인합니다
     ([측정](VERIFICATION.md#실시간-감지--고친-것이-하나-있습니다)).
3. **복호화** (`KakaoDecrypt`). `message`·`attachment`·`supplement` 는 AES 로 암호화되어 있고, 키는
   보낸 사람의 `user_id` 와 `v.enc` 값에서 유도합니다(jiru/kakaodecrypt 방식). 봇 자신의 행은 봇 계정 ID
   (`Configurable.botId`)가 필요합니다.
4. **이름 붙이기** (`KakaoDB.getChatInfo`). 방 이름과 보낸 사람 이름을 찾습니다. 26.7.2 부터 친구 이름이
   SQLCipher 로 암호화된 `crypto_user_database` 로 옮겨져서, `CryptoUserDatabaseReader` 가 안드로이드
   Keystore 에서 키를 풀어 사본을 읽습니다(`KeystoreRawKey`, `CryptoDbSnapshot`).
5. **걸러내기** (`KakaoMessageType.shouldBroadcast`). `type` + `v.origin` + 오픈채팅 비트로 종류를 정하고
   설정된 필터를 적용합니다.
6. **내보내기**. `/ws` 구독자에게 `WsFanout` 으로 뿌리고(연결마다 100개 버퍼, 느린 연결이 다른 연결을
   막지 않음), webhook 주소가 있으면 `POST` 합니다.

## 메시지를 보내는 길

`POST /reply` → `Replier` 큐 → `message_send_rate` 간격으로 하나씩 전송.

- **텍스트**: 카카오톡의 `NotificationActionService` 로 "알림에서 답장" 인텐트를 보냅니다
  (`chat_id`, 본문, `noti_referer`, 26.10+ 는 `recipient_id`). 앱이 아니라서 `startService` 를 직접 부를 수
  없으므로 `AndroidHiddenApi` 가 system_server 의 `IActivityManager` 를 리플렉션으로 호출합니다.
- **사진·동영상·파일**: `/sdcard/Android/data/com.kakao.talk/files` 에 파일을 쓰고 공유 인텐트로 방에 보냅니다.
  `ImageDeleter` 가 1시간 지난 파일을 지웁니다.

전송 결과는 돌려받지 못합니다. 성공했는지는 DB 에 생기는 봇 자신의 행으로만 알 수 있습니다.
`startService` 의 거절도 예외가 아니라 돌려주는 `ComponentName`(null·`"!"`·`"!!"`·`"?"`)으로 오는데, upstream 은
이 값을 버립니다.

**Iris-EX**: `ex/Replies` 가 `/reply` 마다 ID(`ex_request_id`)를 주고, 큐에서 꺼내 보내기 시작한 때·예외·
`startService` 의 거절 값을 기록하고, DB 감시가 읽는 새 행에서 같은 방·같은 내용의 봇 행을 찾아 `delivered`,
제한 시간 안에 없으면 `timeout` 으로 적습니다. 텍스트·미디어 경로별로 연속 실패를 세어 `degraded` 를 알립니다
([API](API.md#get-exreplyid-ex--보낸-결과)).

### 답장에 쓰는 값 다시 읽기

텍스트 답장 인텐트의 `noti_referer` 는 카카오톡 설정 파일(26.10+ `files/datastore/Hardware.preferences_pb`,
그 이전 `shared_prefs/KakaoTalk.hw.perferences.xml`)에서, `recipient_id` 는 DB 에서 찾은 봇 계정 ID 에서 옵니다.
upstream 은 둘 다 **기동할 때 한 번** 읽습니다. 카카오톡이 업데이트되거나 프로세스가 다시 뜨면서 값이 바뀌면
Iris 는 낡은 값을 계속 보내고, 카카오톡의 `NotificationActionService` 는 그런 답장을 **로그 없이 버립니다**
(upstream 이슈 #134 분석). `/reply` 는 여전히 "Enqueued" 를 돌려주고, 사진 답장(공유 인텐트)과 수신은 계속
되기 때문에 텍스트만 조용히 사라집니다. 데몬을 다시 시작하면 고쳐집니다. 이것은 운영에서 본 증상과 코드로 세운
**가설**이고, 진짜 카카오톡이 referer 파일을 언제 다시 쓰는지는 확인하지 못했습니다
([VERIFICATION](VERIFICATION.md#답장-진단--기기-검증-안-됨)).

Iris-EX 는 이렇게 막습니다.

- **`ex/SenderState`** — 텍스트 답장을 큐에서 꺼내 **보내는 순간** 두 파일의 mtime·크기를 확인하고(stat), 바뀌었으면 다시 읽습니다.
  다시 읽다 실패하면(쓰는 도중, 형식 변화) 이전 값을 쓰고 5초 뒤 다시 시도합니다. 파일이 바뀌거나 강제로
  다시 읽을 때 봇 계정 ID 도 DB 에서 다시 찾습니다(찾지 못하면 이전 값을 쓰고 30초 간격으로 다시 찾음). 강제로 다시 읽기: `SenderState.refresh(reason)`,
  `POST /ex/sender/refresh`. 다른 캐시를 같은 때에 버려야 하면 `SenderState.addRefreshListener`.
- **`ex/KakaoState`** — 카카오톡 버전·마지막 업데이트 시각(`dumpsys package`), 주 프로세스의 시작 시각(`/proc`),
  referer 파일 mtime 을 30초마다 기록하고, 텍스트 답장 직전에는 프로세스 시작 시각만 다시 봅니다(`/proc/<pid>/stat` 과 `/proc/stat`).
  카카오톡이 떠 있지 않았으면 답장 직전에 5초에 한 번 `/proc` 을 훑어 새로 뜬 프로세스를 찾습니다.
  무엇이든 바뀌면 로그를 남기고 `SenderState.refresh("kakao:…")` 를 부릅니다.
- **`ex/SenderAutoRefresh`** — 보낸 텍스트 답장이 `timeout`·`failed` 로 끝나면(`ex/Replies` 의 판정)
  `SenderState.refresh("reply:timeout")`(또는 `reply:failed`)을 부릅니다. 파일·프로세스에 변화가 보이지 않아도
  Iris 를 다시 띄웠을 때처럼 값을 새로 읽게 하는 마지막 안전망입니다. 장애 중에는 답장마다 판정이 나므로
  **30초에 한 번**만 하고, 건너뛴 수를 셉니다. 판정은 `Replies` 의 잠금 안(전송 루프·DB 감시·타이머 스레드)에서
  나므로 다시 읽기(파일·DB)는 따로 띄운 스레드에서 합니다. 큐에서 나가지도 못한 `timeout`(보내지 않음), 미디어,
  숫자가 아닌 방은 부르지 않습니다. 마지막 시각·이유는 `/ex/info` 의 `sender_auto_refresh` 구역과 로그에 남습니다.
- `SenderState`·`KakaoState` 는 `/ex/info` 의 `sender`·`kakao` 구역과 로그(`ex/ExLog`)에 상태를 남기고, referer 는 **값 대신 해시**로만 남깁니다.

카카오톡이 referer 를 파일에 쓰지 않고 메모리에만 바꾸는 경우라면 파일을 다시 읽어도 고쳐지지 않습니다.
그 경우에도 `kakao.changes`·로그에 "무엇이 언제 바뀌었는지"가 남아 원인을 가릴 수 있습니다.

**다시 읽을 때 같이 버릴 캐시가 더 있는가** — 지금은 없다고 판단해 `addRefreshListener` 로 단 것이 없습니다.
Iris 를 다시 띄우면 바뀌는 것 가운데 텍스트 경로에만 있는 것은 referer·recipient_id(위 두 값)와
`AndroidHiddenApi` 가 처음 한 번 만든 `startService` 핸들(system_server 의 `IActivityManager` 프록시와 리플렉션
`Method`)입니다. 이 핸들은 카카오톡이 아니라 system_server 를 가리키므로 카카오톡이 다시 떠도 낡지 않고, 연결이
끊겼다면 `DeadObjectException` 이 나서 조용히 사라지지 않고 `failed` 로 잡힙니다. 버리려면 upstream 파일에
한 줄 호출이 아닌 로직을 넣어야 해서 연결 지점 규칙에도 맞지 않습니다. 텍스트만 조용히 사라지는 장애가
`reply:timeout` 다시 읽기 뒤에도 이어지면(`sender_auto_refresh.triggered` 가 늘고 `send.text` 가 계속 `degraded`)
이 판단을 다시 봅니다.

## 그 밖에 하는 일

| 기능 | 파일 | 설명 |
|---|---|---|
| 세션 토큰 | `AuthProvider` | 카카오톡의 `aot` 파일을 복호화해 `/aot` 로 내줍니다. 카카오링크 전송에 쓰입니다 |
| 본문 검색 | `CryptoDatabaseReader` | 카카오톡의 암호화된 검색 색인을 SQLCipher 로 읽습니다 |
| 삭제된 메시지 | `ObserverHelper.deletedRecoveryFor` | 삭제 표시 행에서 원본을 찾아 돌려줍니다 |
| 설정 | `Configurable` | `/data/local/tmp/config.json`. 원자적 저장 + `.bak` 복구 |
| 로그 | `RuntimeLog` | stdout/stderr 를 메모리에 200줄 보관해 `/process-status` 로 보여 줍니다. `[EX]` 그 아래에서 `ex/ExLog` 가 파일·`/ex/logs` 로 남깁니다 |
| API 명세 | `OpenApiSpec` | `/openapi.json`, `/swagger` |

## 파일 지도

```
app/src/main/java/party/qwer/iris/
├── Main.kt                  진입점. 구성 요소를 만들고 잇습니다    ← [EX] Realtime·ExLog·ExDiagnostics 시작
├── IrisServer.kt            Ktor(Netty) HTTP 서버와 모든 경로   ← [EX] 서버 구성·경로·/reply 추적·/query
├── DBObserver.kt            폴링 스케줄러                      ← [EX] pokeNow, 안전망 간격
├── ObserverHelper.kt        새 행 읽기·프레임 조립·조회 헬퍼      ← [EX] 봇 행 확인(Replies.observe)
├── KakaoDB.kt               DB 연결, 방·사람·반응 조회
├── KakaoDecrypt.kt          메시지 복호화
├── KakaoMessageType.kt      메시지 종류 분류·필터
├── Replier.kt / MediaReply.kt / AndroidHiddenApi.kt   메시지 보내기    ← [EX] 전송 추적, referer·recipient_id, startService 결과
├── Crypto*Reader.kt / CryptoDbSnapshot.kt / SqlCipherNative.kt / KeystoreRawKey.kt / UserDbSaltStore.kt
│                            SQLCipher 로 암호화된 카카오톡 DB 읽기
├── PathUtils.kt / KakaoHardwarePrefs.kt / WorkDirs.kt  경로·설정 파일 찾기
├── Configurable.kt / AppState.kt / RuntimeLog.kt       설정·상태·로그
├── WsFanout.kt              WebSocket 구독자별 버퍼
├── OpenApiSpec.kt / PageRenderer.kt / AssetManager.kt  명세·upstream 대시보드
├── model/                   요청·응답 모델
└── ex/                      ← Iris-EX 가 더한 것 전부
    ├── ExServer.kt          커넥터 구성(바인드·TLS), 인증 인터셉터, /healthz·/ex/info, 버전,
    │                        ExDeps(환경변수·자산·설정을 밖에서 받는 이음매 — 단위 테스트용)
    ├── IrisAuth.kt          토큰 인증 (TokenAuth: 토큰 출처 결정·비교)
    ├── QueryGuard.kt        /query 읽기 전용 판정
    ├── Realtime.kt          RealtimeWatch(감시 상태), InotifyWatcher(FileObserver), RealtimePolicy(간격·모드 판단), Coalescer, TrailingChecks(변경 뒤 다시 확인)
    ├── Replies.kt           보낸 결과 확인: ReplyTracker(요청 추적·경로별 상태), ObservedRow(봇 행 판정),
    │                        StartServiceCheck(startService 거절 값), ReplyApi(/ex/reply/{id}, /ex/ws)
    ├── IrisTls.kt           인증서 읽기·보관 (TlsSetup), PEM
    ├── ExInfoSections.kt    /ex/info 에 기능별 구역을 붙이는 등록부
    ├── ExDiagnostics.kt     답장 진단 연결(Main 에서 한 번), /ex/logs, /ex/sender/refresh
    ├── SenderState.kt       referer·recipient_id 다시 읽기 (SenderTracker)
    ├── SenderAutoRefresh.kt 확인되지 않은 텍스트 답장 뒤 저절로 다시 읽기, 30초에 한 번 (AutoRefresher)
    ├── KakaoState.kt        카카오톡 버전·프로세스·referer 파일 기록 (KakaoWatch, Dumpsys, ProcStat)
    ├── ExLog.kt             로그 파일·회전(LogFile), 버퍼(LogRing), 가리기(LogFilter), 요청 ID
    └── SelfSignedCert.kt    자체 서명 인증서 생성 (DER 직접 작성)

app/src/main/assets/
├── dashboard.html           upstream 대시보드 (/dashboard/classic)
└── ex/                      새 대시보드와 로그인 화면
```

## 알아 둘 한계

- **카카오톡 버전에 묶여 있습니다.** DB 구조, 암호화 방식, 답장 인텐트의 extra 는 카카오톡이 바꾸면 깨집니다.
  upstream 이 빠르게 따라가고 있고(26.7.2 친구 DB 암호화, 26.10 계정별 폴더·`recipient_id`), 그래서
  Iris-EX 는 upstream 을 매일 합칩니다 ([UPSTREAM](UPSTREAM.md)).
- **보낸 결과는 DB 로 짐작합니다.** `/reply` 는 큐에 넣었다는 것만 답하고, Iris-EX 는 봇 자신의 행이 생겼는지로
  결과를 판정합니다. 카카오톡이 행을 늦게 쓰거나 본문을 바꿔 저장하면 `timeout` 으로 보일 수 있습니다. 값이 낡아 버려지는 경우는
  [답장에 쓰는 값 다시 읽기](#답장에-쓰는-값-다시-읽기).
- **한 프로세스 = 한 계정.** 계정을 여러 개 쓰려면 안드로이드(컨테이너)를 여러 개 띄웁니다.
- **root 프로세스입니다.** 포트를 여는 root 프로세스이므로 노출 범위를 좁혀야 합니다 ([SECURITY](SECURITY.md)).
