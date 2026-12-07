# 로드맵

무엇을 왜 하려는지, 어디까지 됐는지 적습니다. 날짜 약속은 하지 않습니다.

## 방향

1. **Iris-EX (이 저장소)** 는 데몬입니다. upstream 을 바짝 따라가면서 운영에 필요한 것 — 지연 없는 감지,
   인증, 암호화, 관측 — 을 더합니다. upstream 의 API·이벤트 형식은 깨지 않습니다.
2. **통합 패키지 (별도 저장소)** 는 "설치"를 맡습니다. redroid, 카카오톡 설치, Iris-EX 실행, 봇 프로젝트
   생성을 한 번에 묶습니다. 데몬 저장소를 upstream 과 합치기 쉽게 유지하려고 나눴습니다.
3. **봇 라이브러리** 는 [node-iris](https://github.com/delivery-junior/node-iris) 와
   [create-node-iris-app](https://github.com/delivery-junior/create-node-iris-app) 입니다. Iris-EX 의 새 기능
   (토큰, WSS, 방 관리)을 가장 먼저 지원합니다.

## 0.1 — 기반

[0.1.0](https://github.com/delivery-junior/Iris-EX/releases/tag/ex-v0.1.0) 을 2026-12-07 에 **미리 보기(pre-release)** 로
냈습니다. 아래 기기 검증의 남은 항목(진짜 카카오톡)이 끝나면 정식 릴리스로 표시합니다.

- [x] upstream 을 따라가는 구조: `ex/` 분리, 연결 지점 목록, 매일 동기화 PR ([UPSTREAM](UPSTREAM.md))
- [x] 토큰 인증, `/query` 읽기 전용, 바인드 주소
- [x] 실시간 감지: inotify + 안전망 폴링
- [x] HTTPS/WSS: PEM 인증서 또는 자체 서명 인증서, 지문 공개
- [x] 새 대시보드
- [x] 문서: README, API 레퍼런스, 구조, 보안
- [x] CI: 단위 테스트 + APK 빌드, 태그 릴리스 (체크섬 + SLSA 빌드 출처 증명)
- [x] ex/ 코드 커버리지 측정(JaCoCo → Codecov)과 하한, CodeQL, OpenSSF Scorecard, Dependabot
- [ ] **기기 검증** — 아래 표. redroid(x86_64)에서 가짜 데이터로 확인할 수 있는 것은 끝났고,
      진짜 카카오톡이 있어야 하는 것이 남았습니다. 이게 끝나야 0.1 을 정식 릴리스로 표시합니다.

### 기기 검증

2026-12-07, redroid 14 (x86_64, Ubuntu 26.04 · 커널 7.0) 에서 가짜 카카오톡 데이터(픽스처)로 확인했습니다.
방법·숫자·다시 돌리는 법은 [VERIFICATION.md](VERIFICATION.md) 에 있습니다.

| 항목 | 상태 | 결과 |
|---|---|---|
| inotify 가 `app_process` 에서 동작 | 확인 (픽스처) | `realtime.active` 가 `true`, 메시지마다 `events`·`pokes` 가 오름 |
| `/data_mirror` 경로에서의 inotify | 확인 (픽스처) | `KAKAOTALK_APP_UID=0` 으로 미러 경로를 감시, 다른 마운트로 쓴 변경도 이벤트로 옴 |
| 지연 측정 | 확인 (픽스처) | 커밋 → `/ws` 프레임: 중앙값 4.2ms · p95 5.2ms (200건). upstream 방식 100ms 폴링은 49ms · 88ms. **고친 것**: 커밋마다 fsync 하는 쓰기는 처음에 약 0.8초 걸렸음 — 변경 뒤 다시 확인하도록 수정 |
| 카카오톡이 WAL 모드가 아닌 경우 | 확인 (픽스처) | 롤백 저널에서 중앙값 4.1ms, 500건 연속에도 빠짐·중복 없음 |
| Netty TLS 가 안드로이드에서 동작 | 확인 | TLS 1.3 으로 `https`·`wss` 동작, 평문 포트 닫힘, `IRIS_TLS_PLAIN_PORT` 동작 |
| 자체 서명 인증서 생성 | 확인 | 기기에서 생성, `openssl s_client` 지문 = `/ex/info` 지문, 다시 띄워도 같은 인증서 |
| redroid x86_64 | 확인 (픽스처) | 위 전부 |
| redroid arm64, 실제 기기 | **미확인** | 해당 환경 없음 |
| 진짜 카카오톡으로 위 전부 (실제 행 복호화, 카카오톡의 저널 방식·fsync 여부, 메시지 전송) | **미확인** | 로그인한 카카오톡이 있어야 함 |

## 0.2 — 운영 관측과 안정성

- [ ] 대시보드 화면 탭: 안드로이드 화면을 주기적으로 보여 주고(`screencap`) 터치·글자 입력을 전달.
      카카오톡 로그인을 adb·scrcpy 없이 브라우저에서 하기 위한 것 (통합 패키지의 로그인 단계)
- [x] 전송 결과 확인: `/reply` 응답에 `ex_request_id`, DB 에 봇 자신의 행이 생기면 `delivered`, 아니면
      `timeout`, 예외·서비스 거절이면 `failed` (`GET /ex/reply/{id}`, `WS /ex/ws`). 보내는 길(텍스트·미디어)별
      상태를 `/ex/info` 의 `send` 와 `/healthz?deep=1` 로. `startService` 가 돌려주는 거절 값(null·`"!"`·`"!!"`·`"?"`)도
      실패로 셈 ([API](API.md#get-exreplyid-ex--보낸-결과)). **단위 테스트로만 확인, 기기 검증 안 됨**
      ([VERIFICATION](VERIFICATION.md#전송-결과-확인--기기-검증-안-됨))
  - [ ] 진짜 카카오톡에서: 봇 행의 `isMine`·`user_id`·`created_at`·본문이 판정과 맞는지, 긴 메시지의 저장 방식,
        사진·파일 종류 번호, 알림 답장 서비스가 거절할 때 실제로 돌려주는 값
  - [ ] upstream 에 제안: `startService` 의 `ComponentName` 을 확인해 거절을 예외로 올리기 (지금은 버림)
  - [ ] node-iris: `reply(…, {confirm: true})` — `ex_request_id` 로 결과를 기다리고, 404 면 예전처럼 동작
- [ ] 이벤트 재전송: `/ws?since=<_id>` 로 끊긴 동안의 메시지를 이어 받기 (봇 재시작 때 메시지 유실 방지)
- [x] 답장 referer·recipient_id 를 "지금 값"으로: 설정 파일 mtime 이 바뀌거나 카카오톡이 다시 뜨면 다시 읽기
      (`/ex/info` 의 `sender`, `POST /ex/sender/refresh`). 텍스트 답장만 몇 시간 동안 조용히 사라지고 Iris 를
      다시 시작하면 고쳐진 운영 장애에서 나옴. **기기 검증 안 됨** ([VERIFICATION](VERIFICATION.md#답장-진단--기기-검증-안-됨))
  - [x] 보낸 텍스트 답장이 `timeout`·`failed` 면 저절로 다시 읽기(`reply:timeout`, 30초에 한 번, `/ex/info` 의
        `sender_auto_refresh`). **기기 검증 안 됨** ([VERIFICATION](VERIFICATION.md#확인되지-않은-텍스트-답장-뒤-저절로-다시-읽기--기기-검증-안-됨))
  - [ ] 진짜 장애에서: 다시 읽기만으로 텍스트가 다시 나가는지. 안 나가면 파일에 없는 값(메모리에만 있는 referer)을 의심
- [x] 카카오톡 상태 기록: 버전·업데이트 시각·프로세스 시작 시각·referer 파일 mtime (`/ex/info` 의 `kakao`), 바뀌면 로그와 다시 읽기.
      **기기 검증 안 됨** ([VERIFICATION](VERIFICATION.md#답장-진단--기기-검증-안-됨))
- [x] 남는 로그: 크기 제한·회전 파일, `GET /ex/logs?since=`, 요청 ID, 기동 스크립트 출력을 `/dev/null` 대신 파일로.
      **기기 검증 안 됨** ([VERIFICATION](VERIFICATION.md#답장-진단--기기-검증-안-됨))
- [ ] 지표: `/ex/metrics` (감지 지연 분포, 큐 길이, 폐기 수, 복호화 실패 수)
- [x] 로그에서 메시지 본문 빼는 옵션 (webhook 전송 로그) — 기본으로 뺌, `IRIS_EX_LOG_BODIES=on` 일 때만 남김
- [x] 운영 안내: 답장이 조용히 멈췄을 때 알아채는 법과 볼 것 ([README](../README.md#답장이-안-나갈-때))
- [ ] 권한이 나뉜 토큰: 읽기 전용 / 전송 가능 / 관리
- [ ] webhook 재시도와 서명(HMAC)
- [ ] 카카오톡 로그인 상태·세션 만료 감지 (`/ex/info` 에 표시, 이벤트로 알림)
- [ ] `/openapi.json` 에 `[EX]` 엔드포인트 반영

## 0.3 — 방 관리

운영에서 요청받은 기능입니다. 카카오톡 앱이 화면에서 하는 일을 대신 시키는 것이라, 먼저 **가능한지**부터
조사합니다 (앱 내부 인텐트·딥링크로 되는지, 화면 자동화가 필요한지).

- [ ] 오픈채팅 링크로 자동 참여 (닉네임·프로필 지정)
- [ ] 내보내기 / 내보내기 해제
- [ ] 부방장 지정·해제
- [ ] 메시지 가리기(방장 권한)
- [ ] 공지 등록

조사 결과와 방식은 `docs/` 에 문서로 남긴 뒤 구현합니다. 화면 자동화가 필요한 기능은 깨지기 쉬우므로
실험 기능으로 분리합니다.

## 통합 패키지

별도 저장소(가칭 iris-box, 설계 단계)에서 진행합니다. 목표는 **Docker 만 있으면 명령 한 줄로 봇까지** 입니다.

- 이미지 하나: redroid + Iris-EX + 부팅 시 자동 실행. `adb connect`·`adb push` 없이 컨테이너만 띄우면 됨
- 카카오톡 APK 는 넣지 않음(재배포 불가). 사용자가 받은 APK 를 폴더에 두면 첫 부팅 때 설치
- 로그인 화면: 브라우저로 여는 화면 미러링(별도 프로그램 설치 없이)
- 로그인 상태 백업·복원 (컨테이너를 새로 만들어도 다시 로그인하지 않게)
- Linux(binder 모듈 자동 설정), Windows(WSL2 + Docker Desktop), macOS(Apple Silicon) 지원 범위 확인
- 토큰·TLS 지문을 자동으로 만들어 봇 설정에 넣어 줌
- `create-node-iris-app` 으로 만든 봇을 같은 구성에 붙여 바로 실행

## node-iris 쪽 할 일

- [ ] `token` 옵션: HTTP 헤더와 WebSocket 연결에 토큰 전송
- [ ] `https://`·`wss://` 주소와 인증서 지문 고정
- [ ] `/ex/info` 로 서버 기능 확인 (Iris-EX 가 아니면 기존 방식으로 동작)
- [ ] 2.0: 평문 연결은 명시적으로 허용할 때만

## 하지 않는 것

- 카카오 서버에 직접 접속하는 방식(LOCO 등). 계정 정지 사례가 많아 운영에 쓸 수 없습니다.
- 카카오톡 APK 재배포.
- upstream 의 이벤트 형식을 깨는 변경. 새 필드는 `extension` 이나 `[EX]` 엔드포인트로만 더합니다.
