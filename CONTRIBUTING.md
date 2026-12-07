# 기여하기

이슈와 풀 리퀘스트를 환영합니다. 한국어·영어 모두 괜찮습니다.

Iris-EX 는 [dolidolih/Iris](https://github.com/dolidolih/Iris) 의 fork 이고 upstream 을 매일 합칩니다.
그래서 **합치기 쉬운 상태를 유지하는 것**이 첫 번째 규칙입니다. 자세한 규칙은 [docs/UPSTREAM.md](./docs/UPSTREAM.md) 에
있고, 아래는 기여할 때 알아야 할 요약입니다.

## 어디에 무엇을 고치나

- **새 코드는 `ex/` 에만 둡니다.**
  - 코드: `app/src/main/java/party/qwer/iris/ex/`
  - 화면: `app/src/main/assets/ex/`
  - 테스트: `app/src/test/java/party/qwer/iris/ex/`
- **upstream 파일은 "연결 지점"만 고칩니다.** 호출 한 줄을 넣고 `// [EX]` 주석을 붙인 뒤,
  [docs/UPSTREAM.md 의 연결 지점 표](./docs/UPSTREAM.md#연결-지점)에 적습니다. 로직은 `ex/` 에 둡니다.
  표에 없는 upstream 파일 수정은 병합하지 않습니다.
- **upstream 파일의 형식을 바꾸지 않습니다.** 들여쓰기 정리, import 정렬, 이름 변경을 하지 않습니다.
- 빌드 파일(`app/build.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml`)도 upstream 파일입니다.
  Iris-EX 에만 필요한 빌드 설정은 [`gradle/ex-coverage.gradle.kts`](./gradle/ex-coverage.gradle.kts) 에 둡니다.

### upstream 먼저

upstream Iris 에도 해당하는 버그 수정·개선은 **upstream 에 먼저 PR 로 보내 주세요.** 받아들여지면 다음 동기화 때
여기로 들어옵니다. upstream 코드의 버그를 여기서만 고치면 매일 하는 병합에서 충돌합니다.
여기서 받는 것은 Iris-EX 가 더한 기능(실시간 감지, 인증, TLS, 대시보드, 보낸 결과 확인, 답장 진단·로그, 빌드·문서)에 대한 변경입니다.

## 개발 환경

- JDK 17, Android SDK (compileSdk 35). 빌드 방법은 [build.md](./build.md) 를 따릅니다.

```bash
./gradlew :app:testDebugUnitTest   # 단위 테스트 (JVM, 기기 필요 없음)
./gradlew :app:exCoverageReport    # ex/ 커버리지 보고서 → app/build/reports/ex-coverage/html/index.html
./gradlew :app:exCoverageVerify    # ex/ 줄·분기 커버리지가 하한(100%) 아래면 실패
./gradlew :app:assembleDebug       # APK → output/Iris-debug.apk
```

Android SDK 가 없어도 기여할 수 있습니다. 브랜치를 올려 PR 을 열면 CI
([`build.yml`](./.github/workflows/build.yml))가 단위 테스트, ex/ 커버리지, APK 빌드를 실행하고 APK 를
아티팩트로 남깁니다. 커버리지 표는 워크플로 실행의 요약(Summary)에 나옵니다.

`main` 에는 `build` 와 CodeQL 이 통과한 풀 리퀘스트만 들어갑니다([GOVERNANCE.md](./GOVERNANCE.md#결정-방식)).

## 테스트 정책

- **새 기능이나 동작 변경에는 그 동작을 확인하는 테스트를 같은 PR 에 추가합니다.** 버그 수정에는 그 버그를 재현하는
  테스트를 넣어 주세요.
- 테스트는 JUnit 4 로 `app/src/test/java/party/qwer/iris/ex/` 에 씁니다. HTTP 동작은 Ktor 테스트 호스트
  (`testApplication`)로 확인합니다([`ExServerTest.kt`](./app/src/test/java/party/qwer/iris/ex/ExServerTest.kt)).
- 환경변수·작업 폴더·APK 자산처럼 기기에만 있는 것은 생성자 인자로 받게 만들어(`TokenAuth`, `TlsSetup`, `RealtimeWatch`, `ExDeps`, `ReplyTracker`, `SenderTracker`,
  `KakaoWatch`, `AutoRefresher`, `LogHub`)
  테스트에서 가짜 값을 넣습니다. 커버리지 제외 주석으로 수치를 맞추지 않습니다.
- 커버리지 수치는 **ex/ 코드만** 셉니다. upstream 코드는 upstream 에서 관리하고 대부분 실제 기기가 있어야 돌아서
  넣지 않습니다([codecov.yml](./codecov.yml)).
- **ex/ 는 줄과 분기 모두 100% 를 유지합니다.** CI 의 `exCoverageVerify` 가 하한으로 강제합니다. 지나갈 수 없는 분기가
  생기면 제외하지 말고 그 분기가 없도록 코드를 고쳐 주세요(죽은 방어 코드, `?.` 연쇄가 만드는 가짜 분기 등).
- Android 에 닿는 코드는 작은 클래스 하나로 떼어 주입합니다(`InotifyWatcher` ← `DirWatcher`). 단위 테스트의 android.jar 는
  빈 스텁이라(`isReturnDefaultValues`) 거기서 확인되는 것은 우리 쪽 연결뿐입니다 — 이런 부분을 고치면 실제 기기나
  redroid 에서 확인한 내용을 PR 에 적어 주세요.
- 기본 연결(`ExDeps.default`, `IrisAuth.instance`, `Realtime`)은
  [`DefaultWiringTest.kt`](./app/src/test/java/party/qwer/iris/ex/DefaultWiringTest.kt) 가, 답장 진단 싱글턴(`ExLog`, `SenderState`,
  `KakaoState`)은 [`DiagnosticsWiringTest.kt`](./app/src/test/java/party/qwer/iris/ex/DiagnosticsWiringTest.kt) 가 가짜 없이
  확인합니다. Gradle 이
  테스트에 `IRIS_WORK_DIR`·`IRIS_CONFIG_PATH` 를 빌드 폴더로 주고 `assets/` 를 클래스패스에 올립니다.

## 커밋

- 제목은 영어 명령형 한 줄로, 무엇을 바꿨는지 씁니다. 범위가 분명하면 접두사를 붙입니다
  (`docs: …`, `ci: …`, `scripts: …`, `test: …`). 본문에는 왜 바꿨는지를 적습니다.
- upstream 을 합칠 때는 merge 커밋을 씁니다. rebase·squash 로 upstream 이력을 다시 쓰지 않습니다.

### DCO (Developer Certificate of Origin)

기여한 코드를 이 프로젝트의 MIT 라이선스로 낼 권리가 있다는 뜻으로, 커밋마다
[DCO 1.1](https://developercertificate.org/) 에 동의하는 `Signed-off-by` 줄을 붙여 주세요.

```bash
git commit -s -m "Fix token file permissions on restart"   # → Signed-off-by: 이름 <이메일>
```

Dependabot 과 upstream 동기화 같은 자동화 PR 에는 적용하지 않습니다. 현재 CI 에서 자동 검사하지는 않고, 병합 전에
메인테이너가 확인합니다.

## 풀 리퀘스트

- `main` 에서 브랜치를 만들어 GitHub 풀 리퀘스트로 보내 주세요. 한 PR 에는 한 가지 변경만 담아 주세요.
- PR 템플릿의 확인 목록(upstream 규칙)을 채워 주세요.
- 동작을 바꾸면 테스트와 문서(`README.md`, `docs/API.md`, `docs/SECURITY.md`)를 함께 고쳐 주세요.
- 엔드포인트의 요청·응답 형식과 이벤트 형식(`{msg, room, sender, json}`)은 upstream 과 같게 유지합니다.
  기존 클라이언트가 깨지는 변경은 받지 않습니다.
- **실제 토큰, 방 ID, 사용자 ID, 닉네임, 대화 내용, IP 주소를 코드·테스트·이슈·로그에 올리지 마세요.**
  `<token>`, `<room-id>`, `127.0.0.1:3000` 같은 자리표시자를 쓰세요.

## 코드 리뷰 기준

모든 변경(메인테이너 자신의 것 포함)은 PR 로 들어가며, 병합 전에 아래를 확인합니다.

- `build`(단위 테스트·ex/ 커버리지 하한·APK 빌드)와 CodeQL 이 통과했다.
- [UPSTREAM.md 의 확인 명령](./docs/UPSTREAM.md#연결-지점)(`git diff upstream/main -- …`)의 결과가
  [연결 지점 표](./docs/UPSTREAM.md#연결-지점)와 같다.
- 동작 변경·버그 수정에 테스트가 있다. ex/ 커버리지가 이유 없이 떨어지지 않았다.
- 인증·`/query` 읽기 전용·TLS 를 건드리면 실패했을 때 **닫히는 쪽**으로 동작한다(토큰을 못 만들면 모두 거절,
  인증서를 못 만들면 기동 실패). 토큰, 답장 referer, 대화 내용이 로그·`/ex/info` 에 새로 남지 않는다.
- 실제 기기에서만 확인할 수 있는 변경이면 확인한 환경(카카오톡 버전, Android/redroid 버전)이 PR 에 적혀 있다.

같은 저장소에서 올린 PR 에는 [@delivery-jr-automate](https://github.com/delivery-jr-automate) 계정이 **AI 자동 검토**를
남깁니다([`ai-review.yml`](./.github/workflows/ai-review.yml)). 리뷰 본문에 AI 검토라고 표시되며, 사람의 독립 리뷰가
아닙니다. 포크에서 올린 PR 과 upstream 동기화 PR 은 메인테이너가 직접 검토합니다.

## 행동 강령

이 프로젝트는 [Contributor Covenant 2.1](./CODE_OF_CONDUCT.md) 을 따릅니다. 운영 방식과 역할은
[GOVERNANCE.md](./GOVERNANCE.md) 에 있습니다.

## 버그 제보·기능 제안

[GitHub Issues](https://github.com/delivery-junior/Iris-EX/issues) 의 양식을 써 주세요. 버그 제보에는 카카오톡 버전,
Android/redroid 버전, `/ex/info` 출력(`bot_id`·`sender.recipient_id` 는 가림)이 필요합니다. 답장이 나가지 않는 문제면
[README 의 "답장이 안 나갈 때"](./README.md#답장이-안-나갈-때) 에 적은 값도 같이 붙여 주세요.

보안 문제는 공개 이슈 대신 [SECURITY.md](./SECURITY.md) 의 방법으로 알려 주세요.

---

**English summary**: New code goes only under `ex/` (`app/src/main/java/party/qwer/iris/ex/`, `app/src/main/assets/ex/`,
`app/src/test/java/party/qwer/iris/ex/`). Upstream files may only get one-line `// [EX]` hooks that are listed in
[docs/UPSTREAM.md](./docs/UPSTREAM.md); fixes that also apply to upstream Iris should be sent upstream first.
Add tests for behaviour changes, sign off commits (`git commit -s`, DCO 1.1), and never post real tokens, room IDs,
nicknames or message contents. You do not need an Android SDK: CI runs the unit tests, the `ex/` coverage floor and the
APK build on every pull request.
