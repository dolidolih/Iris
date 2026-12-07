# 보안 정책

Iris-EX 는 로그인된 카카오톡 계정의 대화 전체와 세션 토큰에 접근하는 root 데몬입니다. 무엇을 막고 무엇을 막지
못하는지(위협 모델)는 [docs/SECURITY.md](./docs/SECURITY.md) 에 있습니다. 이 문서는 취약점을 알리는 방법과
처리 절차입니다.

## 지원 버전

아직 정식 릴리스 전(0.1, 개발 중)입니다. 보안 수정은 **`main` 브랜치의 최신 커밋**에 넣고, 릴리스가 나온 뒤에는
**가장 최근 `ex-v*` 릴리스**에만 제공합니다. 이전 릴리스에 따로 수정본을 내지 않습니다.

## 취약점 제보

공개 이슈에 올리지 마세요. GitHub 저장소의
[Security → Report a vulnerability](https://github.com/delivery-junior/Iris-EX/security/advisories/new)
(비공개 보안 권고)로 알려 주세요. 제보 내용은 메인테이너에게만 보이며, 공개 전까지 비공개로 유지됩니다.
영향을 받는 커밋이나 버전, 재현 방법, 예상 영향을 적어 주시면 됩니다. 한국어·영어 모두 괜찮습니다.

재현에 쓴 자료에서 **토큰, 방 ID, 닉네임, 대화 내용, IP 주소**는 지워 주세요.

### upstream(dolidolih/Iris) 코드의 문제라면

`app/src/main/java/party/qwer/iris/ex/` 밖의 코드는 대부분 upstream 것입니다. 그래도 Iris-EX 사용자에게 영향이
있으면 여기로 알려 주세요. 여기서 먼저 막을 수 있는 것은 막고, 제보자와 상의한 뒤 upstream 에도 알립니다.

## 처리 절차

- **첫 답변**: 제보를 받은 날부터 **14일 이내**(목표 7일 이내)에 확인 여부를 답변합니다.
- **수정**: 확인된 취약점 중 중간(medium) 이상 심각도는 **60일 이내**, 치명적(critical)인 것은 가능한 한 빨리
  `main` 에 수정하고 새 릴리스를 냅니다.
- **공개**: 수정이 나간 뒤 GitHub 보안 권고(GHSA)를 공개하고, 필요하면 CVE 를 요청합니다. GitHub 릴리스 노트에
  고친 취약점(GHSA/CVE 번호)을 적습니다.
- 제보자가 원하면 보안 권고에 이름을 적어 감사를 표합니다.

## 배포본 검증

릴리스 APK 는 GitHub Actions([`release.yml`](./.github/workflows/release.yml))에서만 빌드해 올립니다. 릴리스에는
`Iris-EX.apk` 와 `Iris-EX.apk.SHA256`, `Iris-EX.apk.MD5` 가 함께 붙습니다.

```bash
sha256sum -c Iris-EX.apk.SHA256
```

체크섬은 내려받다 깨진 파일을 가려낼 뿐, 누가 만들었는지는 증명하지 못합니다. 그래서 릴리스 워크플로는 APK 에
대한 SLSA 빌드 출처 증명(GitHub artifact attestation)도 남깁니다. 이 저장소의 `release.yml` 이 어느 커밋에서
만든 파일인지 확인할 수 있습니다 ([GitHub CLI](https://cli.github.com/) 필요):

```bash
gh attestation verify Iris-EX.apk -R delivery-junior/Iris-EX
```

출처 증명은 `ex-v0.1.0` 부터 붙습니다. Git 태그 서명은 아직 없습니다. APK 는 디버그 키로 서명됩니다(`app_process` 로 실행하므로 설치 서명을 쓰지 않습니다).

## 사용 시 주의

- 토큰을 가진 사람은 그 카카오톡 계정으로 할 수 있는 모든 일을 할 수 있습니다. 토큰을 이슈·로그·스크린샷에 올리지 마세요.
- `IRIS_AUTH=off` 는 모든 경로를 엽니다. 운영에서 쓰지 마세요.
- adb 포트(5555)는 인증 없는 root 셸입니다. Iris-EX 와 상관없이 밖에 열면 안 됩니다.
- 자세한 내용: [docs/SECURITY.md](./docs/SECURITY.md)

---

**English**: Please report vulnerabilities privately via
[GitHub private vulnerability reporting](https://github.com/delivery-junior/Iris-EX/security/advisories/new),
not in public issues — including issues in code inherited from upstream dolidolih/Iris when they affect Iris-EX users.
The project is pre-release: fixes land on `main` and, once releases exist, in the latest `ex-v*` release only.
We acknowledge reports within 14 days, fix confirmed medium-or-higher issues within 60 days, and publish a GitHub
Security Advisory after the fix is out. The threat model is in [docs/SECURITY.md](./docs/SECURITY.md).
