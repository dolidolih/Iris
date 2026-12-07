# upstream 따라가기

Iris-EX 는 [dolidolih/Iris](https://github.com/dolidolih/Iris) 의 fork 입니다. 카카오톡이 바뀔 때마다 upstream 이
고치는 것(DB 구조, 암호화, 답장 방식)을 빨리 받아야 하므로, **합치기 쉬운 상태를 유지하는 것**이 이 저장소의
첫 번째 규칙입니다.

## 규칙

1. **새 코드는 `ex/` 에만 둡니다.** `app/src/main/java/party/qwer/iris/ex/`, `app/src/main/assets/ex/`,
   `app/src/test/java/party/qwer/iris/ex/`. upstream 에 없는 폴더라 충돌이 나지 않습니다.
2. **upstream 파일은 "연결 지점"만 고칩니다.** 한 줄짜리 호출을 넣고 `// [EX]` 주석을 붙입니다.
   로직을 upstream 파일 안에 쓰지 않습니다. 아래 표에 없는 upstream 파일 수정은 PR 에서 거절합니다.
3. **upstream 파일의 형식을 바꾸지 않습니다.** 들여쓰기 정리, import 정렬, 이름 변경 금지.
4. **upstream 에도 좋은 수정은 upstream 에 먼저 PR 로 보냅니다.** 받아들여지면 다음 동기화 때 우리 쪽
   수정이 사라집니다.
5. **README 는 우리 것을 유지합니다.** `.gitattributes` 의 `README.md merge=ours` 로 합칠 때 우리 쪽을
   남기고, upstream README 는 `docs/upstream/README.md` 에 사본으로 따라갑니다. 사본의 diff 를 보고
   `docs/API.md` 를 고칩니다.
6. **합칠 때는 merge 를 씁니다.** rebase·squash 로 upstream 이력을 다시 쓰지 않습니다.

## 연결 지점

upstream 파일에서 고친 곳 전부입니다. 충돌이 나면 이 표대로 다시 붙이면 됩니다.

| 파일 | 위치 | 넣은 것 |
|---|---|---|
| `Main.kt` | `dbObserver.startPolling()` 다음 | `ex.Realtime.start(kakaoDb.dbDirPath) { dbObserver.pokeNow() }` |
| `Main.kt` | `RuntimeLog.captureStdout("Iris")` 바로 앞 | `ex.ExLog.start()` — 로그 파일·`/ex/logs` 버퍼, 본문·referer 가리기 |
| `Main.kt` | `val kakaoDb = KakaoDB()` 다음 | `ex.ExDiagnostics.start({ KakaoDB.resolveBotUserId { sql -> kakaoDb.connection.rawQuery(sql, null) } })` — referer·recipient_id 다시 읽기, 카카오톡 상태 기록 |
| `DBObserver.kt` | 폴링 태스크의 `val desired = …` | 값을 `ex.Realtime.effectiveDelay(…)` 로 감쌈 |
| `DBObserver.kt` | `startPolling()` 위 | `poker`(`ex.Coalescer`) 필드와 `pokeNow()` |
| `IrisServer.kt` | `embeddedServer(Netty, …)` | `host`/`port` 인자 대신 `configure = { ex.ExServer.configureEngine(this, port) }`, 블록 첫 줄에 `ex.ExServer.install(this)` |
| `IrisServer.kt` | `routing {` 첫 줄 | `ex.ExServer.routes(this)` |
| `IrisServer.kt` | `/dashboard` 의 `get` | `ex.ExServer.dashboardHtml()` 을 응답, upstream 화면은 `get("classic")` 으로 |
| `IrisServer.kt` | `queryOne()` | `ex.QueryGuard.check(sql)` |
| `IrisServer.kt` | `post("/reply")` 의 `val roomId = req.room` 다음 | `val exReply = ex.Replies.begin(req.type, roomId, req.data)` |
| `IrisServer.kt` | `post("/reply")` 의 마지막 응답 | `ApiResponse(success = true, message = "Enqueued")` 대신 `ex.Replies.accepted(exReply)` (같은 본문 + `ex_request_id`) |
| `Replier.kt` | 전송 루프의 `request.send()` 앞 | `ex.Replies.beforeSend()` |
| `Replier.kt` | 전송 루프의 `catch` (stderr 출력 다음) | `ex.Replies.sendFailed(e)` |
| `Replier.kt` | `sendMessageInternal()` 첫 줄 | `ex.Replies.textAttempt(chatId, msg)` |
| `Replier.kt` | `sendMediaInternal()` 첫 줄 | `ex.Replies.mediaAttempt(room)` |
| `AndroidHiddenApi.kt` | `getStartServiceMethod()` 의 두 `method.invoke(…)` 의 닫는 괄호 | `).also { ex.Replies.serviceResult(it) }` — 버리던 `ComponentName` 으로 거절(null·`"!"`·`"!!"`·`"?"`)을 기록 |
| `ObserverHelper.kt` | `checkChange()` 의 브로드캐스트 필터(`val filter = …`) 앞 | `ex.Replies.observe(cursor, columnNames)` — 필터와 상관없이 봇 자신의 행을 확인 |
| `Replier.kt` | `sendMessageInternal()` 의 `putExtra("noti_referer", …)` | 값을 `ex.SenderState.referer(referer)` 로 감쌈 — 큐에서 꺼내 보내는 순간의 값 |
| `Replier.kt` | `sendMessageInternal()` 의 `val recipientId = …` | 값을 `ex.SenderState.botId(Configurable.botId)` 로 감쌈 |
| `iris_control` | `IRIS_START_COMMAND` | `> /dev/null` 대신 `/data/local/tmp/Iris.work/iris.out` 으로 (시작할 때 이전 것을 `iris.out.1` 로) |
| `iris_control.ps1` | `Iris-Start` 의 `adb shell` | 같은 리다이렉트 (`iris_control_termux` 는 원래 `iris.log` 에 남기므로 그대로) |
| `iris_control`, `iris_control_termux` | `IRIS_APK_URL` | upstream 릴리스 대신 Iris-EX 릴리스의 `Iris-EX.apk` (`ex-v…` 태그 고정). 환경변수 `IRIS_APK_URL` 이 있으면 그것. MD5 주소는 원래대로 `${IRIS_APK_URL}.MD5` |
| `iris_control.ps1` | `$IRIS_APK_URL` | 같은 기본 주소, `$env:IRIS_APK_URL` 이 있으면 그것 |
| `iris_control.ps1` | `Iris-Install` 의 `$expected_md5 = …` | 파일 전체 대신 첫 낱말만 — Iris-EX 의 `.MD5` 는 `md5sum` 형식(`해시  Iris-EX.apk`)이라 그대로 비교하면 늘 틀림 (upstream 의 해시만 있는 파일도 그대로 읽음) |
| `app/build.gradle.kts` | `plugins { }` 블록 다음 (기존 줄은 건드리지 않고 한 줄만 추가) | `apply(from = "../gradle/ex-coverage.gradle.kts")` — 테스트 전용 의존성(`ktor-server-test-host`), 단위 테스트 환경(android.jar 스텁 기본값, 테스트용 작업 폴더·`assets/`), ex/ JaCoCo 커버리지 작업. 내용은 전부 `gradle/ex-coverage.gradle.kts`(우리 파일)에 있고 `gradle/libs.versions.toml` 은 고치지 않음 |

확인: `git diff upstream/main -- app/src/main/java/party/qwer/iris ':!app/src/main/java/party/qwer/iris/ex' app/build.gradle.kts build.gradle.kts gradle/libs.versions.toml iris_control iris_control.ps1 iris_control_termux`
의 결과가 위 표와 같아야 합니다.

그 밖에 upstream 과 다른 파일: `README.md`(우리 것), `.gitattributes`, `.github/`, `scripts/`, `tools/`, `docs/`,
`gradle/ex-coverage.gradle.kts`, `codecov.yml`, 그리고 저장소 운영 문서(`SECURITY.md`, `CONTRIBUTING.md`,
`GOVERNANCE.md`, `CODE_OF_CONDUCT.md`). 모두 upstream 에 없는 파일이라 충돌하지 않습니다.

Gradle 의존성 버전(`gradle/libs.versions.toml`)은 upstream 이 올립니다. Dependabot 은 Gradle 에 대해 보안
업데이트만 엽니다(`.github/dependabot.yml`).

## 자동 동기화

`.github/workflows/upstream-sync.yml` 이 매일 06:17(KST)에 `scripts/upstream-sync.sh` 를 실행합니다.

- 새 커밋이 없으면 아무것도 하지 않습니다.
- 깨끗하게 합쳐지면 `sync/upstream-<커밋>` 브랜치를 올리고 PR 을 엽니다. `docs/upstream/README.md` 도
  같이 갱신합니다. 이어서 그 브랜치에 `build` 와 `codeql` 워크플로를 실행합니다.
- 충돌이 나면 충돌 파일 목록을 적은 이슈를 엽니다.

PR 은 사람이 확인하고 **merge 커밋으로** 합칩니다(자동 merge 하지 않습니다. squash 하면 upstream 이력이 사라져
다음 동기화가 전부 충돌합니다). 확인할 것:

1. `build` 와 CodeQL 통과 (단위 테스트 + ex/ 커버리지 하한 + APK 빌드). 동기화 PR 은 `GITHUB_TOKEN` 으로 열려
   `pull_request` 워크플로가 저절로 돌지 않으므로, 스크립트가 두 워크플로를 동기화 브랜치에 직접 실행합니다.
2. 위 연결 지점이 그대로인지.
3. upstream 이 새 엔드포인트·환경변수를 넣었으면 `docs/API.md`·README 에 반영.
4. upstream 이 서버 구성(`embeddedServer` 주변)이나 폴링 구조를 바꿨으면 실제 기기에서 확인.

직접 해 볼 때:

```bash
scripts/upstream-sync.sh --local    # PR/이슈 없이 합치기만 시도
```

## 버전

Iris-EX 버전은 `ex/ExServer.kt` 의 `ExVersion.VERSION` 입니다. 태그는 `ex-v0.1.0` 처럼 `ex-v` 로 시작해
upstream 태그(`v0.36`)와 섞이지 않게 합니다. 릴리스 노트에 기준 upstream 커밋을 적습니다.

새 릴리스를 내면 `iris_control`·`iris_control.ps1`·`iris_control_termux` 의 `IRIS_APK_URL` 기본값과 README 의
"빠르게 써 보기" 의 태그도 올립니다. `releases/latest/download/…` 를 쓰지 않는 까닭: 미리 보기(pre-release)는
`latest` 로 잡히지 않아 0.1.0 은 404 가 납니다. Iris-Box 도 같은 이유로 판을 고정합니다.
