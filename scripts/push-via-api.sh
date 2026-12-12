#!/data/data/com.termux/files/usr/bin/bash
# Push the current working tree to GitHub using the REST Git Data API.
# Needed because github.com:443 (git protocol) is blocked here, while api.github.com works.
set -euo pipefail

REPO="${REPO:-jason081112/opencode-mobile-notify}"
BRANCH="${BRANCH:-main}"
MSG="${1:-Update from local}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

commit_sha="$(gh api "repos/$REPO/git/ref/heads/$BRANCH" --jq '.object.sha' 2>/dev/null || true)"
case "$commit_sha" in
  *"{"*) commit_sha="" ;;
esac
base_tree=""
parent=""
if [ -n "$commit_sha" ]; then
  base_tree="$(gh api "repos/$REPO/git/commits/$commit_sha" --jq '.tree.sha')"
  parent="$commit_sha"
  echo "base commit: $commit_sha"
else
  echo "no existing branch; creating initial commit"
fi

# Create one blob per file and collect tree entries.
entries="$TMP/entries.jsonl"
: > "$entries"
while IFS= read -r -d '' file; do
  rel="${file#./}"
  payload="$TMP/blob.json"
  {
    printf '{"content":"'
    base64 -w0 < "$file"
    printf '","encoding":"base64"}'
  } > "$payload"
  sha="$(gh api "repos/$REPO/git/blobs" --input "$payload" --jq '.sha')"
  printf '{"path":"%s","mode":"100644","type":"blob","sha":"%s"}\n' "$rel" "$sha" >> "$entries"
done < <(find . -type f -not -path './.git/*' -not -path './scripts/push-via-api.sh.bak' -print0)

# Assemble tree body.
tree_body="$TMP/tree.json"
{
  if [ -n "$base_tree" ]; then printf '{"base_tree":"%s","tree":[' "$base_tree"; else printf '{"tree":['; fi
  paste -sd, "$entries"
  printf ']}'
} > "$tree_body"

tree_sha="$(gh api "repos/$REPO/git/trees" --input "$tree_body" --jq '.sha')"
echo "tree: $tree_sha"

commit_body="$TMP/commit.json"
if [ -n "$parent" ]; then
  printf '{"message":"%s","tree":"%s","parents":["%s"]}' "$MSG" "$tree_sha" "$parent" > "$commit_body"
else
  printf '{"message":"%s","tree":"%s"}' "$MSG" "$tree_sha" > "$commit_body"
fi
new_commit="$(gh api "repos/$REPO/git/commits" --input "$commit_body" --jq '.sha')"
echo "commit: $new_commit"

if [ -n "$parent" ]; then
  ref_body="$TMP/ref.json"
  printf '{"sha":"%s","force":false}' "$new_commit" > "$ref_body"
  gh api -X PATCH "repos/$REPO/git/refs/heads/$BRANCH" --input "$ref_body" --jq '.object.sha'
else
  gh api "repos/$REPO/git/refs" -f ref="refs/heads/$BRANCH" -f sha="$new_commit" --jq '.object.sha'
fi
echo "pushed to $REPO#$BRANCH -> $new_commit"
