## 무엇을, 왜

<!-- 바꾼 것과 이유. 관련 이슈가 있으면 `Fixes #번호`. -->

## 확인 목록 ([docs/UPSTREAM.md](../blob/main/docs/UPSTREAM.md))

- [ ] 새 코드는 `ex/` 에만 있습니다 (`app/src/main/java/party/qwer/iris/ex/`, `app/src/main/assets/ex/`, `app/src/test/java/party/qwer/iris/ex/`).
- [ ] upstream 파일은 고치지 않았습니다. **또는** 한 줄짜리 `// [EX]` 연결 지점만 넣고 `docs/UPSTREAM.md` 의 표에 적었습니다.
- [ ] upstream 파일의 형식(들여쓰기, import 순서, 이름)을 바꾸지 않았습니다.
- [ ] upstream Iris 에도 해당하는 수정이 아닙니다. **또는** upstream 에 먼저 보냈습니다: <!-- upstream PR 링크 -->
- [ ] 엔드포인트의 요청·응답 형식과 이벤트 형식을 바꾸지 않았습니다 (기존 클라이언트가 그대로 동작).

## 테스트

- [ ] 동작을 바꿨다면 테스트를 더했고, `build`(단위 테스트·ex/ 커버리지 하한·APK 빌드)가 통과합니다.
- [ ] 실제 기기·redroid 에서만 확인할 수 있는 변경이면 확인한 환경을 적었습니다: <!-- 카카오톡 버전, Android/redroid 버전 -->
- [ ] 문서(`README.md`, `docs/API.md`, `docs/SECURITY.md`)를 함께 고쳤습니다 (해당하면).

## 그 밖에

- [ ] 실제 토큰, 방 ID, 닉네임, 대화 내용, IP 주소가 코드·테스트·설명에 없습니다.
- [ ] 커밋에 `Signed-off-by` 가 있습니다 (`git commit -s`, [DCO](../blob/main/CONTRIBUTING.md#dco-developer-certificate-of-origin)).

<!-- upstream 동기화 PR(sync/upstream-*)은 docs/UPSTREAM.md 의 "자동 동기화" 확인 목록을 따릅니다. -->
