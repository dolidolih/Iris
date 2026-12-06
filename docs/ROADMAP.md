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

## 0.1 — 기반 (진행 중)

- [x] upstream 을 따라가는 구조: `ex/` 분리, 연결 지점 목록, 매일 동기화 PR ([UPSTREAM](UPSTREAM.md))
- [x] 토큰 인증, `/query` 읽기 전용, 바인드 주소
- [x] 실시간 감지: inotify + 안전망 폴링
- [x] HTTPS/WSS: PEM 인증서 또는 자체 서명 인증서, 지문 공개
- [x] 새 대시보드
- [x] 문서: README, API 레퍼런스, 구조, 보안
- [x] CI: 단위 테스트 + APK 빌드, 태그 릴리스
- [x] ex/ 코드 커버리지 측정(JaCoCo → Codecov)과 하한, CodeQL, OpenSSF Scorecard, Dependabot
- [ ] **기기 검증** — 아래 "검증해야 할 것". 이게 끝나야 0.1 을 릴리스합니다.

### 검증해야 할 것

코드와 단위 테스트는 있지만 실제 안드로이드에서 돌려 봐야 아는 것들입니다.

| 항목 | 확인 방법 | 걱정되는 점 |
|---|---|---|
| inotify 가 `app_process` 에서 동작 | `/ex/info` 의 `realtime.active`, 메시지를 받을 때 `events` 가 오르는지 | `FileObserver` 는 Looper 없이도 돌지만 `app_process` 에서 확인 필요 |
| `/data_mirror` 경로에서의 inotify | `KAKAOTALK_APP_UID` 를 준 환경에서 같은 확인 | 다른 마운트로 본 같은 파일의 이벤트가 오는지 |
| 지연 측정 | 메시지 `created_at` 대신 수신 시각 차이를 100건 측정, upstream 과 비교 | — |
| 카카오톡이 WAL 모드가 아닌 경우 | `-journal`·본 파일 변경도 보고 있으므로 동작해야 함 | 버전별 차이 |
| Netty TLS 가 안드로이드에서 동작 | `IRIS_TLS=on` 으로 `curl -k https://…/healthz`, `wss` 연결 | Netty 의 JDK SSL 경로가 Conscrypt 와 맞는지. HTTP/2 는 꺼 둠 |
| 자체 서명 인증서 생성 | 기기에서 생성 → `openssl s_client` 로 지문 비교 | 기기의 EC 키 생성·서명 |
| redroid(x86_64, arm64) | 위 전부 | — |

## 0.2 — 운영 관측과 안정성

- [ ] 대시보드 화면 탭: 안드로이드 화면을 주기적으로 보여 주고(`screencap`) 터치·글자 입력을 전달.
      카카오톡 로그인을 adb·scrcpy 없이 브라우저에서 하기 위한 것 (통합 패키지의 로그인 단계)
- [ ] 전송 결과 확인: `/reply` 에 요청 ID 를 주고, DB 에 봇 자신의 행이 생기면 "보냄"으로 표시하는 조회
      (`GET /ex/reply/{id}`). 지금은 큐에 넣었다는 것만 알 수 있음
- [ ] 이벤트 재전송: `/ws?since=<_id>` 로 끊긴 동안의 메시지를 이어 받기 (봇 재시작 때 메시지 유실 방지)
- [ ] 지표: `/ex/metrics` (감지 지연 분포, 큐 길이, 폐기 수, 복호화 실패 수)
- [ ] 로그에서 메시지 본문 빼는 옵션 (webhook 전송 로그)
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
