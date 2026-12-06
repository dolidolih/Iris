# 운영 방식 (Governance)

Iris-EX 는 **메인테이너 한 명**이 개발을 맡고, 두 번째 메인테이너 계정이 권한을 함께 가진 프로젝트입니다.
이 문서는 결정 방식, 역할, upstream 과의 관계, 메인테이너가 활동할 수 없을 때 어떻게 되는지를 사실대로 적습니다.

## upstream 과의 관계

Iris-EX 는 [dolidolih/Iris](https://github.com/dolidolih/Iris) 의 fork 입니다. upstream 프로젝트와 그 메인테이너는
Iris-EX 와 별개이며, Iris-EX 의 결정에 책임이 없습니다.

- 카카오톡 DB 구조·복호화·답장 방식 같은 **핵심 동작은 upstream 이 결정**합니다. Iris-EX 는 그 위에 실시간 감지,
  인증, TLS, 대시보드, 빌드 자동화를 더하고, API 와 이벤트 형식은 upstream 과 같게 유지합니다.
- upstream 의 새 커밋은 매일 자동으로 PR 이 열리고([`upstream-sync.yml`](./.github/workflows/upstream-sync.yml)),
  메인테이너가 확인한 뒤 merge 커밋으로 합칩니다. 규칙은 [docs/UPSTREAM.md](./docs/UPSTREAM.md) 에 있습니다.
- upstream 에도 해당하는 수정은 upstream 에 먼저 보냅니다. Iris-EX 에 관한 문의·버그를 upstream 저장소에
  올리지 말아 주세요.

## 역할

| 역할 | 누구 | 하는 일 |
|---|---|---|
| 메인테이너 | [@delivery-jr](https://github.com/delivery-jr) (딜리버리 막내) | 개발, 이슈·PR 검토와 병합, upstream 동기화 PR 확인, 릴리스(`ex-v*` 태그 → GitHub 릴리스), 보안 제보 처리([SECURITY.md](./SECURITY.md)), CI 관리, 행동 강령 집행 |
| 두 번째 메인테이너 계정 | [@delivery-jr-automate](https://github.com/delivery-jr-automate) — 회사 대표와 유지보수 팀이 함께 쓰는 공동 관리 계정 | GitHub 조직 owner, 이 저장소 admin. 메인테이너가 활동할 수 없을 때 병합·릴리스·보안 제보 처리를 이어 받음(아래 연속성 절). 이 계정이 남기는 PR 리뷰·승인은 **AI 자동 검토**이며 리뷰 본문에 그렇게 표시됨 |
| 기여자 | 이슈·PR 을 올리는 누구나 | [CONTRIBUTING.md](./CONTRIBUTING.md) 의 기준(ex/ 규칙, 테스트, 문서, DCO 서명)을 따름 |
| 자동화 | Dependabot, GitHub Actions(build·CodeQL·Scorecard·upstream-sync) | 의존성 업데이트 PR, 테스트·정적 분석, upstream 동기화 PR. 사람의 검토를 대신하지 않음 |

GitHub 조직 `delivery-junior` 의 소유자(owner)는 두 계정(@delivery-jr, @delivery-jr-automate)입니다.

## 결정 방식

- 모든 변경은 `main` 에 대한 풀 리퀘스트로 들어갑니다(메인테이너 자신의 변경, upstream 동기화 포함). `main` 은
  저장소 규칙(ruleset)으로 보호되며, 병합하려면 다음을 모두 만족해야 합니다.
  - 필수 검사 통과: `build`(단위 테스트·ex/ 커버리지 하한·APK 빌드)와 CodeQL(`java-kotlin`, `actions`).
    브랜치가 `main` 최신 상태여야 합니다.
  - 리뷰 스레드가 모두 해결(resolve)됨.
  - `main` 에 대한 직접 push, 강제 push, 삭제는 금지됩니다.
  - **우회 없음** — 이 규칙은 조직·저장소 관리자에게도 똑같이 적용됩니다.
- **[CODEOWNERS](./.github/CODEOWNERS)(@delivery-jr, @delivery-jr-automate) 승인 1건이 필수입니다.** 승인은 마지막 push
  뒤의 것이어야 합니다. 메인테이너가 올린 PR 의 승인은 보통 @delivery-jr-automate 의 AI 자동 검토이고, 리뷰 본문에
  그렇게 표시됩니다 — 사람의 독립 리뷰가 아닙니다. upstream 동기화 PR 처럼 AI 검토가 돌지 않는 PR 은
  @delivery-jr 가 직접 확인하고 승인합니다.
- **병합 방식**: upstream 동기화 PR(`sync/upstream-*`)은 upstream 이력을 보존하려고 **merge 커밋**으로 합칩니다.
  그래서 `main` 에 선형 이력을 요구하지 않습니다. 그 밖의 PR 은 merge 커밋 또는 squash 로 합칩니다. rebase 병합은 쓰지 않습니다.
- 기능 추가·동작 변경은 메인테이너가 결정합니다. 큰 변경은 먼저 이슈로 제안해 주세요. upstream 과 호환되지 않는
  변경(엔드포인트·이벤트 형식)은 받지 않습니다. 메인테이너는 결정 이유를 이슈·PR 에 남깁니다.
- 버전은 `ex/ExServer.kt` 의 `ExVersion.VERSION` 이고 태그는 `ex-v<버전>` 입니다. 변경 내역은 GitHub 릴리스 노트에
  적고, 기준 upstream 커밋을 함께 적습니다.
- @delivery-jr-automate 의 리뷰는 **AI 자동 검토**이고 리뷰 본문에 그렇게 적혀 있습니다. 사람인 다른 개발자의 독립
  리뷰가 아니라는 뜻이며, 이 밖에 build·CodeQL 자동 검사와 [CONTRIBUTING.md](./CONTRIBUTING.md#코드-리뷰-기준) 의
  리뷰 기준을 적용합니다.

## 메인테이너가 활동할 수 없을 때 (연속성)

**현재 상태(사실)**: 메인테이너(@delivery-jr) 외에 두 번째 메인테이너 계정 @delivery-jr-automate 가 있습니다.
이 계정은 회사 대표와 유지보수 팀이 함께 쓰며, GitHub 조직 `delivery-junior` 소유자(owner)와 이 저장소 관리자(admin)
권한을 가지고 있습니다. 그래서 메인테이너가 갑자기 활동할 수 없게 되어도 PR 병합·릴리스·보안 제보 처리를 이어 갈 수 있습니다.

그 밖에 사용자가 할 수 있는 일:

- Iris-EX 가 더한 코드는 MIT 라이선스이고 저장소는 공개되어 있으므로, 누구나 포크해서 이어 갈 수 있습니다.
- Iris-EX 가 멈춰도 upstream Iris 는 별개로 계속됩니다. Iris-EX 는 upstream 의 API 를 바꾸지 않으므로, 클라이언트는
  토큰 전송만 빼면 upstream Iris 로 돌아갈 수 있습니다(단, upstream 에는 인증·TLS 가 없습니다).
- 메인테이너가 응답하지 않으면(이슈·보안 제보에 30일 넘게 답이 없으면) 이슈에 그 사실을 남겨 다른 사용자가 알 수 있게 해 주세요.

권한을 가진 사람이나 계정이 바뀌면 이 문서에 이름과 권한을 적습니다.

## 이 문서 바꾸기

운영 방식 변경도 PR 로 합니다.

---

**English summary**: Iris-EX is a fork of dolidolih/Iris; upstream and its maintainer are separate from and not
responsible for Iris-EX. Upstream decides the core behaviour (KakaoTalk DB access, decryption, replies); Iris-EX adds
realtime detection, authentication, TLS, a dashboard and build automation, keeps the wire format compatible, and merges
upstream daily through an automated pull request that the maintainer checks and merges with a merge commit.
There is one primary maintainer, @delivery-jr. A second maintainer account, @delivery-jr-automate, shared by the company
CEO and the maintenance team, is a GitHub org owner and repo admin, so work can continue if the primary maintainer is
unavailable. Every change goes through a pull request to `main`, protected by a ruleset with no bypass: required checks
(`build` and CodeQL) on an up-to-date branch, resolved review threads, no direct or force push, no deletion. Linear
history is not required because upstream is merged with merge commits. **One CODEOWNER approval, given after the last push, is required.**
Approvals left by @delivery-jr-automate are AI-automated reviews, say so in the review body, and are not an independent
human review; pull requests the AI reviewer does not run on (e.g. upstream sync) are approved by @delivery-jr.
