#!/usr/bin/env bash
# upstream(dolidolih/Iris) main 을 우리 main 에 합치는 브랜치를 만들고 PR 을 연다.
# 로컬에서도 쓸 수 있다:  scripts/upstream-sync.sh --local  (PR/이슈 없이 합치기만 시도)
set -euo pipefail

UPSTREAM_URL="https://github.com/dolidolih/Iris.git"
LOCAL_ONLY=0
[ "${1:-}" = "--local" ] && LOCAL_ONLY=1

git remote get-url upstream >/dev/null 2>&1 || git remote add upstream "$UPSTREAM_URL"
git fetch --quiet upstream main

# .gitattributes 의 `merge=ours` 가 동작하려면 드라이버가 등록되어 있어야 한다.
git config merge.ours.driver true
# 로컬에서 돌릴 때는 이미 설정된 작성자를 그대로 쓴다.
git config user.name  >/dev/null 2>&1 || git config user.name  "github-actions[bot]"
git config user.email >/dev/null 2>&1 || git config user.email "41898282+github-actions[bot]@users.noreply.github.com"

base="$(git rev-parse HEAD)"
upstream_sha="$(git rev-parse upstream/main)"
short="$(git rev-parse --short upstream/main)"

if git merge-base --is-ancestor "$upstream_sha" "$base"; then
  echo "Already up to date with upstream ($short)."
  exit 0
fi

count="$(git rev-list --count "$base..$upstream_sha")"
log="$(git log --no-merges --format='- %h %s' "$base..$upstream_sha" | head -50)"
branch="sync/upstream-$short"

git switch --quiet -c "$branch"
if git merge --no-ff --no-edit -m "Merge upstream dolidolih/Iris@$short" upstream/main; then
  # upstream README 는 우리 README 를 덮지 않고 참고용 사본으로 남긴다.
  mkdir -p docs/upstream
  git show upstream/main:README.md > docs/upstream/README.md
  if ! git diff --quiet -- docs/upstream/README.md; then
    git add docs/upstream/README.md
    git commit --quiet -m "docs: upstream README 사본 갱신 ($short)"
  fi
  echo "Merged $count upstream commit(s) cleanly."
  [ "$LOCAL_ONLY" = 1 ] && exit 0

  if git ls-remote --exit-code --heads origin "$branch" >/dev/null 2>&1; then
    echo "Branch $branch already pushed — a PR for this upstream commit exists."
    exit 0
  fi
  git push --quiet origin "$branch"
  body="$(printf 'upstream [dolidolih/Iris](https://github.com/dolidolih/Iris) 의 새 커밋 %s개를 합칩니다 (`%s` 까지).\n\n%s\n\n확인할 것: `build` 워크플로 통과, `docs/UPSTREAM.md` 의 연결 지점 목록이 그대로인지.\n\nupstream README 가 바뀌었다면 `docs/upstream/README.md` 의 diff 를 보고 우리 문서에 반영합니다.' "$count" "$short" "$log")"
  if ! gh pr create --base main --head "$branch" --title "upstream 동기화: dolidolih/Iris@$short" --body "$body"; then
    # 조직 설정이 "Actions 가 PR 을 만들 수 있음"을 막고 있으면 여기로 온다. 브랜치는 이미 올라가 있어서
    # 다음 실행은 "이미 PR 이 있다"고 보고 지나가므로, 조용히 묻히지 않게 이슈로 알린다.
    gh issue create --title "upstream 동기화: PR 을 열지 못했습니다 (dolidolih/Iris@$short)" \
      --body "$(printf '`%s` 브랜치는 올렸지만 PR 을 만들지 못했습니다. 아래 주소에서 직접 PR 을 열어 주세요.\n\nhttps://github.com/%s/compare/main...%s?expand=1\n\n조직 설정 Actions → General → "Allow GitHub Actions to create and approve pull requests" 가 꺼져 있으면 이렇게 됩니다.\n\n%s' "$branch" "${GITHUB_REPOSITORY:-delivery-junior/Iris-EX}" "$branch" "$body")" \
      || echo "could not open an issue either"
  fi
  # GITHUB_TOKEN 으로 만든 PR 은 pull_request 워크플로를 깨우지 않으므로 직접 실행한다.
  # main 의 필수 검사는 build 와 CodeQL 이다 — 둘 다 동기화 브랜치에서 돌려야 PR 을 병합할 수 있다.
  gh workflow run build.yml --ref "$branch" || echo "could not start build for $branch"
  gh workflow run codeql.yml --ref "$branch" || echo "could not start codeql for $branch"
else
  conflicts="$(git diff --name-only --diff-filter=U | sed 's/^/- /')"
  git merge --abort
  echo "Merge conflict:"
  echo "$conflicts"
  [ "$LOCAL_ONLY" = 1 ] && exit 1

  title="upstream 동기화 충돌: dolidolih/Iris@$short"
  if gh issue list --state open --search "in:title \"$title\"" --json number -q '.[0].number' | grep -q .; then
    echo "An issue for this conflict is already open."
    exit 0
  fi
  body="$(printf 'upstream 커밋 %s개(`%s` 까지)를 자동으로 합치지 못했습니다.\n\n충돌 파일:\n%s\n\n새 커밋:\n%s\n\n로컬에서 `scripts/upstream-sync.sh --local` 로 재현하고, `docs/UPSTREAM.md` 의 연결 지점을 다시 붙인 뒤 PR 을 올립니다.' "$count" "$short" "$conflicts" "$log")"
  gh issue create --title "$title" --body "$body"
fi
