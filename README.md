<p align="center">
  <img src="./.github/assets/og-iris-ex.png" alt="Iris-EX — 운영에 쓸 수 있게 다듬은 카카오톡 봇 데몬" width="100%">
</p>

<h1 align="center">Iris-EX</h1>

<p align="center"><strong>운영에 쓸 수 있게 다듬은 카카오톡 봇 데몬</strong> — upstream Iris 의 API 는 그대로, 실시간 감지·인증·TLS·새 대시보드를 더해</p>

<p align="center">
  <a href="https://github.com/delivery-junior/Iris-EX/actions/workflows/build.yml"><img src="https://github.com/delivery-junior/Iris-EX/actions/workflows/build.yml/badge.svg" alt="build"></a>
  <a href="https://github.com/delivery-junior/Iris-EX/actions/workflows/codeql.yml"><img src="https://github.com/delivery-junior/Iris-EX/actions/workflows/codeql.yml/badge.svg" alt="CodeQL"></a>
  <a href="https://codecov.io/gh/delivery-junior/Iris-EX"><img src="https://codecov.io/gh/delivery-junior/Iris-EX/graph/badge.svg" alt="coverage (ex/)" title="coverage (ex/) — Iris-EX 가 더한 코드만 잰 수치"></a>
  <a href="https://app.codacy.com/gh/delivery-junior/Iris-EX/dashboard"><img src="https://app.codacy.com/project/badge/Grade/e413d1b5c78e4f30b2e18c7f2417eb3c" alt="Codacy Badge"></a>
  <a href="https://scorecard.dev/viewer/?uri=github.com/delivery-junior/Iris-EX"><img src="https://api.scorecard.dev/projects/github.com/delivery-junior/Iris-EX/badge" alt="OpenSSF Scorecard"></a>
  <a href="https://www.bestpractices.dev/projects/17563"><img src="https://www.bestpractices.dev/projects/17563/badge" alt="OpenSSF Best Practices"></a>
  <a href="./LICENSE-MIT"><img src="https://img.shields.io/badge/license-MIT-blue" alt="license: MIT"></a>
</p>

카카오톡 안드로이드 앱의 DB 를 읽어 봇을 만들 수 있게 해 주는 데몬 [Iris](https://github.com/dolidolih/Iris) 를,
**운영 서비스에 올릴 수 있게** 다듬은 fork 입니다. upstream 의 API 와 이벤트 형식은 그대로 두고
그 위에 실시간 감지·인증·TLS·새 대시보드를 더했습니다.

> **English** — Iris-EX is a fork of [dolidolih/Iris](https://github.com/dolidolih/Iris), an Android daemon
> that exposes KakaoTalk's local database over HTTP/WebSocket for building chat bots. It keeps upstream's wire
> format and adds event-driven message detection (inotify instead of 100 ms polling), token authentication on
> every route, a read-only `/query` by default, optional HTTPS/WSS, and a rewritten dashboard. It also reports
> whether each `/reply` actually reached the chat (`ex_request_id`, `GET /ex/reply/{id}`, `/healthz?deep=1`), re-reads
> the values text replies depend on when they may have gone stale, and keeps size-limited log files. Upstream changes
> are merged daily by an automated pull request. Documentation is in Korean; issues in English are welcome.

**상태: 0.1.0 미리 보기(pre-release, 2026-12-07).** [Releases](https://github.com/delivery-junior/Iris-EX/releases/tag/ex-v0.1.0)
에서 `Iris-EX.apk` 를 받을 수 있습니다. 단위 테스트와 APK 빌드는 CI 에서 확인합니다. 실시간 감지·인증·TLS·대시보드는
redroid 14 (x86_64) 에서 가짜 카카오톡 데이터로 확인했습니다 ([기기 검증](docs/VERIFICATION.md)). 보낸 결과 확인과
답장 진단(referer·recipient_id 다시 읽기, 카카오톡 상태 기록, 로그 파일)은 **단위 테스트로만** 확인했고 기기에서는
돌려 보지 않았습니다. 로그인한 진짜 카카오톡, ARM64, 실제 기기에서의 확인은 아직 남아 있습니다 — 진행 상황은
[ROADMAP](docs/ROADMAP.md) 에 적습니다.

커버리지 배지는 **Iris-EX 가 더한 코드(`party/qwer/iris/ex/`)만** 잰 수치입니다. upstream 코드(약 7천 줄)는
upstream 에서 관리하고 대부분 실제 기기가 있어야 돌아서 넣지 않았습니다. 저장소 전체 커버리지가 아닙니다
([codecov.yml](codecov.yml)).

## upstream Iris 와 다른 점

| | upstream Iris | Iris-EX |
|---|---|---|
| 새 메시지 감지 | 100ms 마다 DB 를 확인 (평균 50ms 지연, 메시지가 없어도 초당 10번 질의) | DB 파일이 바뀌는 순간 확인 (inotify). 폴링은 1초 간격 안전망으로만 남김 |
| 접속 인증 | 없음 — 포트에 닿으면 누구나 `/aot`·`/query`·`/reply` 사용 | 모든 경로에 토큰 필요 (`/healthz` 제외) |
| `/query` | 임의 SQL (쓰기 포함) | 기본 읽기 전용. `IRIS_QUERY_WRITE=on` 일 때만 쓰기 |
| 전송 구간 | 평문 HTTP/WS | `IRIS_TLS=on` 으로 HTTPS/WSS. 인증서가 없으면 자체 서명 인증서를 만들고 지문을 알려 줌 |
| 바인드 주소 | `0.0.0.0` 고정 | `IRIS_BIND_HOST` 로 지정 |
| 보낸 결과 | `/reply` 는 큐에 넣었다는 것만 답함. 전송 실패·서비스 거절은 stderr 에만 남음 | 요청마다 `ex_request_id`. DB 에 봇 자신의 행이 생겼는지로 `delivered`/`timeout`/`failed` 를 확인(`GET /ex/reply/{id}`), 경로별 상태를 `/ex/info` 와 `/healthz?deep=1` 로 |
| 대시보드 | 설정 폼 | 상태·최근 메시지·설정·테스트 전송·로그·제어를 한 화면에 (외부 리소스 없음, 라이트/다크) |
| 답장 referer·recipient_id | 기동할 때 한 번 읽고 계속 씀 | 설정 파일이 바뀌거나 카카오톡이 다시 뜨거나 보낸 텍스트가 확인되지 않으면(30초에 한 번) 다시 읽음 |
| 로그 | 메모리 200줄, 기동 스크립트는 `/dev/null` | 크기 제한·회전 파일 + `/ex/logs`, 본문·referer 는 기본으로 가림 |
| 빌드 | 수동 릴리스 | PR·push 마다 테스트 + APK 빌드 + CodeQL, 태그로 릴리스 |

이벤트 형식(`{msg, room, sender, json}`)과 기존 엔드포인트는 바꾸지 않았습니다. 기존 클라이언트는
**토큰만 보내면** 그대로 동작합니다.

## 빠르게 써 보기

Iris 를 이미 쓰고 있다면 APK 만 바꾸면 됩니다.

```bash
# 1. APK 를 받아 확인하고 기기에 올립니다
#    체크섬이 맞을 때만 올립니다 (출처 증명 확인법은 SECURITY.md 의 "배포본 검증")
curl -fLO https://github.com/delivery-junior/Iris-EX/releases/download/ex-v0.1.0/Iris-EX.apk
curl -fLO https://github.com/delivery-junior/Iris-EX/releases/download/ex-v0.1.0/Iris-EX.apk.SHA256
sha256sum -c Iris-EX.apk.SHA256 && adb push Iris-EX.apk /data/local/tmp/Iris.apk

# 2. 실행합니다 (root 필요). 출력은 버려도 로그는 <작업 폴더>/logs/iris.log 에 남습니다.
#    데몬이 로그 파일을 열기 전의 오류까지 남기려면 iris_control start 로 띄우세요 (iris.out — docs/API.md 의 "로그")
adb shell "su root sh -c 'CLASSPATH=/data/local/tmp/Iris.apk app_process / party.qwer.iris.Main > /dev/null 2>&1 &'"

# 3. 자동으로 만들어진 토큰을 확인합니다
adb shell su root cat /data/local/tmp/Iris.work/token

# 4. 확인
curl http://<기기 IP>:3000/healthz                                    # ok
curl -H "Authorization: Bearer <토큰>" http://<기기 IP>:3000/ex/info   # 감지 방식·TLS·인증·전송 상태
curl "http://<기기 IP>:3000/healthz?deep=1"                           # 보내는 길까지: ok, 아니면 503 degraded
```

브라우저에서 `http://<기기 IP>:3000/dashboard` 를 열고 토큰을 넣으면 대시보드가 열립니다.

`iris_control install`(·`iris_control.ps1 install`, 기기 안 Termux 에서는 `iris_control_termux install`)도 위와 같은
Iris-EX 릴리스 APK 를 받아 MD5 를 맞춰 보고 `/data/local/tmp/Iris.apk` 로 올립니다. 다른 판이나 직접 빌드한 APK 를
올리려면 주소를 바꿉니다: `IRIS_APK_URL=<APK 주소> ./iris_control install` (같은 자리에 `<APK 주소>.MD5` 가 있어야
확인합니다. 없으면 확인 없이 올립니다 — upstream 과 같은 동작).

redroid 설치, 카카오톡 설치, 봇 프로젝트 생성까지 한 번에 묶은 설치 도구는 별도 저장소에서 만들고 있습니다
([ROADMAP](docs/ROADMAP.md#통합-패키지)).

## 토큰 보내는 법

하나만 쓰면 됩니다.

| 방법 | 예 |
|---|---|
| 헤더 | `Authorization: Bearer <토큰>` |
| 헤더 | `X-Iris-Token: <토큰>` |
| 쿼리 | `ws://host:3000/ws?token=<토큰>` (헤더를 못 붙이는 WebSocket 클라이언트용) |
| 쿠키 | 대시보드에 로그인하면 자동으로 심깁니다 |

토큰이 정해지는 순서: ① 환경변수 `IRIS_TOKEN`(16자 이상) → ② 토큰 파일(`IRIS_TOKEN_FILE`, 기본
`/data/local/tmp/Iris.work/token`) → ③ 둘 다 없으면 무작위 토큰을 만들어 토큰 파일에 저장.
토큰을 확보하지 못하면 모든 요청을 거절합니다. 인증 없이 열리는 일은 없습니다.

## 환경변수

| 이름 | 기본값 | 뜻 |
|---|---|---|
| `IRIS_TOKEN` | (없음) | 접속 토큰. 16자 이상 |
| `IRIS_TOKEN_FILE` | `<작업 폴더>/token` | 토큰 파일 위치 |
| `IRIS_AUTH` | `on` | `off` 면 인증을 끕니다. 옮기는 동안에만 쓰세요 |
| `IRIS_BIND_HOST` | `0.0.0.0` | 서버가 듣는 주소 |
| `IRIS_QUERY_WRITE` | `off` | `on` 이면 `/query` 에서 쓰기 SQL 허용 |
| `IRIS_REALTIME` | `on` | `off` 면 upstream 처럼 폴링만 사용 |
| `IRIS_REALTIME_FALLBACK_MS` | `1000` | 파일 감시가 살아 있을 때의 안전망 폴링 간격 |
| `IRIS_REALTIME_RECHECK_MS` | `2,5,12,30,80,200,500` | 파일이 바뀐 뒤 다시 확인하는 시점(ms). 커밋은 쓰기보다 조금 늦게 보이기 때문입니다. `off` 면 한 번만 확인 |
| `IRIS_REPLY_CONFIRM_S` | `10` | 전송을 시작한 뒤 방에 봇의 메시지가 생기기를 기다리는 시간(초). 넘으면 `timeout` |
| `IRIS_REPLY_QUEUE_TIMEOUT_S` | `60` | 큐에서 전송이 시작되기를 기다리는 시간(초) |
| `IRIS_REPLY_DEGRADED_AFTER` | `3` | 확인된 전송 없이 `timeout`·`failed` 가 이만큼 이어지면 그 경로를 `degraded` 로 |
| `IRIS_TLS` | `off` | `on` 이면 HTTPS/WSS 로 엽니다 (평문 포트는 닫힘) |
| `IRIS_TLS_CERT`, `IRIS_TLS_KEY` | (없음) | PEM 인증서·키(PKCS#8) 경로. 없으면 자체 서명 인증서 생성 |
| `IRIS_TLS_NAMES` | (없음) | 자체 서명 인증서에 넣을 호스트 이름/IP (쉼표 구분) |
| `IRIS_TLS_PLAIN_PORT` | (없음) | TLS 와 함께 평문도 열 포트 |
| `IRIS_EX_LOG` | `on` | `off`(또는 `0`·`false`·`no`)면 로그 파일(`<작업 폴더>/logs/iris.log`)을 쓰지 않음 ([로그](docs/API.md#로그)) |
| `IRIS_EX_LOG_BODIES` | `off` | `on`(또는 `1`·`true`·`yes`)이면 로그에 메시지 본문을 남김 |
| `IRIS_EX_LOG_MAX_BYTES`, `IRIS_EX_LOG_FILES` | `1048576`, `3` | 로그 파일 회전 크기(최소 4096)와 회전해 남길 이전 파일 수(`iris.log.1`…, 1~20) |
| `IRIS_EX_STDOUT_MAX_BYTES` | `8388608` | 한 번 실행에 stdout(`iris.out`)으로 넘기는 상한. `0` 은 무제한 |
| `IRIS_EX_KAKAO_POLL_MS` | `30000` | 카카오톡 상태(버전·프로세스·referer 파일) 확인 간격(최소 1000). `off`·`0` 이면 기동 때 한 번 |

`IRIS_REPLY_*` 세 값은 1~86400 의 정수만 받고, 그 밖의 값이면 기본값을 씁니다.
upstream 의 환경변수(`IRIS_CONFIG_PATH`, `IRIS_WORK_DIR`, `KAKAOTALK_APP_UID`, `KAKAOTALK_ACCOUNT_DIR` 등)도 그대로 씁니다.

## 답장이 안 나갈 때

`/reply` 의 `"Enqueued"` 는 큐에 넣었다는 뜻일 뿐입니다. 카카오톡은 텍스트 답장(알림 답장 인텐트)을 오류 없이
버릴 수 있어서, 데몬도 살아 있고 메시지도 받는데 봇의 답만 방에 나가지 않는 일이 생길 수 있습니다. 아래 기능은
**단위 테스트로만 확인했고 진짜 카카오톡에서는 확인하지 않았습니다** ([기기 검증](docs/VERIFICATION.md#전송-결과-확인--기기-검증-안-됨)).

**알아채는 법**

| 어디서 | 무엇을 |
|---|---|
| `GET /healthz?deep=1` (토큰 없음) | 텍스트·미디어 중 하나라도 `degraded` 면 `503 degraded`, 아니면 `200 ok`. 감시 도구에 거는 용도 (`deep=1` 그대로 써야 합니다) |
| `GET /ex/info` 의 `send` | 경로별 `status`, `last_delivered_at_ms`(마지막으로 확인된 전송), `consecutive_timeouts`·`consecutive_failures`, `last_error`, 그리고 `queue_length` |
| `GET /ex/reply/{id}`, `WS /ex/ws` | 요청 하나의 결과(`delivered`·`timeout`·`failed`)와 `error` |
| `GET /ex/logs?since=` | 최근 로그. `Replies:`, `SenderState:`, `KakaoState:`, `SenderAutoRefresh:` 로 시작하는 줄 |

`degraded` 는 확인된 전송 없이 `timeout`·`failed` 가 `IRIS_REPLY_DEGRADED_AFTER`(기본 3)번 이어졌다는 뜻이고, 확인된
전송이 하나 생기면 `ok` 로 돌아옵니다. 보내는 것이 없으면 상태도 바뀌지 않으므로 조용한 시간의 `ok` 는 "잘 나간다"는
뜻이 아닙니다 — `last_delivered_at_ms` 를 같이 보세요.

**Iris-EX 가 저절로 하는 일** — 텍스트 답장에 쓰는 referer·recipient_id 를 다시 읽습니다
([구조](docs/ARCHITECTURE.md#답장에-쓰는-값-다시-읽기)).

- 텍스트 답장마다 referer 가 든 설정 파일의 mtime·크기를 보고, 바뀌었으면 다시 읽습니다
- 텍스트 답장 직전에 카카오톡 프로세스의 시작 시각을 보고, 다시 떴으면 다시 읽습니다
- `IRIS_EX_KAKAO_POLL_MS`(기본 30초)마다 카카오톡 버전·업데이트 시각·프로세스·설정 파일 mtime 을 기록하고, 바뀌면 다시 읽습니다
- 큐에서 꺼내 보내기 시작한 텍스트가 `timeout`·`failed` 로 끝나면 다시 읽습니다 (30초에 한 번까지). 큐에서 나가지도 못한
  `timeout`, 숫자가 아닌 방, 미디어는 해당하지 않습니다
- 이 모든 일을 `<작업 폴더>/logs/iris.log` 와 `/ex/logs` 에 남깁니다

하지 않는 일: 실패한 답장을 다시 보내지 않고, 카카오톡이나 데몬을 다시 시작하지 않습니다. 다시 읽기만으로 텍스트가
다시 나가는지는 아직 확인되지 않았습니다.

**조용히 멈췄을 때 볼 것**

1. `send.text.status` 와 `send.media.status` 를 비교합니다. 텍스트만 `degraded` 이고 사진·수신은 괜찮으면 알림 답장
   경로의 문제입니다. `error` 가 `not sent within …s (send queue stuck?)` 이면 보내기 전에 큐에서 막힌 것입니다(`queue_length`).
2. `send.text.last_error` 가 `startService returned null …`·`startService refused …` 면 안드로이드가 카카오톡의 알림 답장
   서비스를 거절한 것입니다. `no matching message in the chat within …s of sending` 이면 거절 없이 보냈는데 방에 봇
   메시지가 생기지 않은 것입니다 — 조용히 버려졌거나, 카카오톡이 행을 늦게·다르게 저장한 경우입니다.
3. `/ex/info` 에서 다시 읽기가 돌았는지(`sender_auto_refresh.triggered`·`last_at_ms`), 값이 실제로 바뀌었는지
   (`sender.referer_changes`·`recipient_id_changes`), 읽다 실패하는지(`sender.read_failures`·`last_error`), 카카오톡이
   업데이트되거나 다시 떴는지(`kakao.changes`·`last_change`) 봅니다.
4. `POST /ex/sender/refresh` 로 바로 다시 읽게 한 뒤 텍스트 한 건을 보내 `GET /ex/reply/{id}` 가 `delivered` 인지 봅니다.
5. 그래도 이어지면 데몬을 다시 시작합니다(`iris_control stop` → `start`). `/process-command` 의 `restart` 는 HTTP 서버만
   다시 열고 `sender` 는 다시 읽지 않습니다. 데몬을 다시 시작하면 `send` 수치와 `ex_request_id` 는 처음부터 다시 셉니다.
6. 이슈로 알려 주실 때는 그 시각 전후의 `/ex/logs`(또는 `iris.log`)와 `/ex/info` 의 `send`·`sender`·`kakao`·
   `sender_auto_refresh` 를 붙여 주세요. 방 ID, `bot_id`, `recipient_id` 는 가려 주세요.

## 문서

- [API 레퍼런스](docs/API.md) — 모든 HTTP·WebSocket 엔드포인트와 이벤트 형식
- [구조](docs/ARCHITECTURE.md) — Iris 가 메시지를 읽고 보내는 방법, 각 파일이 하는 일
- [보안](docs/SECURITY.md) — 무엇을 막고 무엇은 막지 못하는지, 권장 배치
- [upstream 따라가기](docs/UPSTREAM.md) — 합치는 규칙과 연결 지점 목록
- [기기 검증](docs/VERIFICATION.md) — 무엇을 어디서 확인했고 무엇이 아직 확인되지 않았는지
- [로드맵](docs/ROADMAP.md) — 다음에 할 일
- [upstream README 사본](docs/upstream/README.md)
- [기여하기](CONTRIBUTING.md) · [보안 정책·취약점 제보](SECURITY.md) · [운영 방식](GOVERNANCE.md) · [행동 강령](CODE_OF_CONDUCT.md)

## 빌드

JDK 17 과 Android SDK 가 필요합니다.

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug   # → output/Iris-debug.apk
```

SDK 가 없으면 GitHub Actions 의 `build` 워크플로가 만든 `Iris-EX-apk` 아티팩트를 받으면 됩니다.

## 주의

이 프로젝트는 카카오와 관계가 없습니다. 카카오톡 앱의 데이터를 읽고 자동으로 메시지를 보내는 일은
카카오 서비스 약관에 어긋날 수 있고, 계정 이용이 제한될 수 있습니다. 카카오톡 앱 자체는 이 저장소나
릴리스에 들어 있지 않으며 직접 설치해야 합니다. 사용에 따른 책임은 사용자에게 있습니다.

## 라이선스와 출처

[MIT](LICENSE-MIT). 원본은 [dolidolih/Iris](https://github.com/dolidolih/Iris) (Copyright © dolidolih) 이고,
Iris 는 [ye-seola/go-kdb](https://github.com/ye-seola/go-kdb)(메시지 전송)와
[jiru/kakaodecrypt](https://github.com/jiru/kakaodecrypt)(복호화)를 바탕으로 합니다.
Iris-EX 가 더한 부분(`app/src/main/java/party/qwer/iris/ex/` 등)도 MIT 입니다.

upstream 에 있던 GPLv3 파일(`NotificationPoller.kt`)은 upstream 에서 이미 삭제되었고 이 저장소에도 없습니다.
`LICENSE-GPLv3.0` 은 upstream 이 참고용으로 남겨 둔 파일입니다.
