#!/bin/sh
# Uploads dist/scaleguard.tar.gz and dist/scaleguard.jar (built by make-release.sh, which calls this at the end) to a GitHub release, replacing the files
# of the same name. Creates the release when the tag has none. Needs curl, python3 and a token with write access to the repo's contents.
#
#   ./publish-release.sh [TAG]     TAG defaults to the release GitHub marks latest (what install.sh and update.sh download)
# Token: GH_TOKEN if set, else the GitHub login git stores for pushing, else it asks (hidden). Never paste it into chat or commit it.
set -eu
cd "$(dirname "$0")"
REPO="dhaneeshtb/scaleguard"
TAG="${1:-$(curl -fsSL "https://api.github.com/repos/$REPO/releases/latest" 2>/dev/null | python3 -c 'import sys,json; print(json.load(sys.stdin)["tag_name"])' 2>/dev/null || echo v1.0.0)}"
echo "Release: $TAG"
# the token: GH_TOKEN, else the GitHub login git already stores for pushing, else asked for (hidden) in a terminal
if [ -z "${GH_TOKEN:-}" ]; then
  GH_TOKEN="$(printf 'protocol=https\nhost=github.com\n\n' | GIT_TERMINAL_PROMPT=0 git credential fill 2>/dev/null | sed -n 's/^password=//p' || true)"
  [ -n "$GH_TOKEN" ] && echo "Using the GitHub login stored for git"
fi
if [ -z "${GH_TOKEN:-}" ] && [ -t 0 ]; then
  printf 'GitHub token (not shown): '; stty -echo 2>/dev/null || true; read -r GH_TOKEN || true; stty echo 2>/dev/null || true; echo
fi
[ -n "${GH_TOKEN:-}" ] || { echo "No GitHub token: set GH_TOKEN, or log in to GitHub with git (a push asks you once)" >&2; exit 1; }

[ -f dist/scaleguard.tar.gz ] && [ -f dist/scaleguard.tar.gz.sha256 ] && [ -f dist/scaleguard.jar ] && [ -f dist/scaleguard.jar.sha256 ] || { echo "dist/ has no package; run ./make-release.sh" >&2; exit 1; }

api() { curl -fsS -H "Authorization: Bearer $GH_TOKEN" -H "Accept: application/vnd.github+json" "$@"; }
json() { python3 -c "import sys,json; d=json.load(sys.stdin); print($1)"; }

# the release for this tag, created if missing
if REL="$(api "https://api.github.com/repos/$REPO/releases/tags/$TAG" 2>/dev/null)"; then :
else REL="$(api -X POST "https://api.github.com/repos/$REPO/releases" -d "{\"tag_name\":\"$TAG\",\"name\":\"ScaleGuard ${TAG#v}\"}")"; fi
ID="$(printf '%s' "$REL" | json 'd["id"]')"

for f in scaleguard.tar.gz.sha256 scaleguard.tar.gz scaleguard.jar.sha256 scaleguard.jar; do
  old="$(printf '%s' "$REL" | json "next((a['id'] for a in d.get('assets',[]) if a['name']=='$f'), '')")"
  [ -z "$old" ] || api -X DELETE "https://api.github.com/repos/$REPO/releases/assets/$old"
  api -X POST -H "Content-Type: application/octet-stream" --data-binary "@dist/$f" \
    "https://uploads.github.com/repos/$REPO/releases/$ID/assets?name=$f" | json 'd["name"], d["size"], d["state"]'
done
echo "Published: https://github.com/$REPO/releases/tag/$TAG"
echo "Run it anywhere with Java 25:  curl -fLO https://github.com/$REPO/releases/latest/download/scaleguard.jar && SCALEGUARD_ADMIN_USER=admin SCALEGUARD_ADMIN_PASSWORD=choose-one java -jar scaleguard.jar"
