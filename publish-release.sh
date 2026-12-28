#!/bin/sh
# Uploads dist/scaleguard.jar, dist/scaleguard-agent.jar and their checksums (built by make-release.sh, which calls this at the end) to a GitHub release, replacing the files
# of the same name. Creates the release when the tag has none. Needs curl, python3 and a token with write access to the repo's contents.
#
#   ./publish-release.sh [TAG [FILE...]]   TAG defaults to the release GitHub marks latest (what install.sh and update.sh download);
#                                          FILEs (e.g. scaleguard.jar) re-upload only those, after a dropped connection
# Token: GH_TOKEN if set, else the GitHub login git stores for pushing, else it asks (hidden). Never paste it into chat or commit it.
set -eu
cd "$(dirname "$0")"
REPO="dhaneeshtb/scaleguard"
# the latest tag comes from the page's redirect: the API refuses after 60 requests an hour, and a guess would overwrite another release
TAG="${1:-$(curl -fsSL -o /dev/null -w '%{url_effective}' "https://github.com/$REPO/releases/latest" | sed -n 's#.*/releases/tag/##p' || true)}"
[ -n "$TAG" ] || { echo "Couldn't tell which release is the latest; name it: ./publish-release.sh TAG" >&2; exit 1; }
[ $# -gt 0 ] && shift
FILES="${*:-scaleguard-agent.jar.sha256 scaleguard-agent.jar scaleguard.jar.sha256 scaleguard.jar}"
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

[ -f dist/scaleguard.jar ] && [ -f dist/scaleguard.jar.sha256 ] || { echo "dist/ has no package; run ./make-release.sh" >&2; exit 1; }

# the token goes to curl from a private file, so it never shows in the process list
HDR="$(mktemp)"; trap 'rm -f "$HDR"' EXIT; chmod 600 "$HDR"
printf 'Authorization: Bearer %s\n' "$GH_TOKEN" > "$HDR"
api() { curl -fsS -H @"$HDR" -H "Accept: application/vnd.github+json" "$@"; }
json() { python3 -c "import sys,json; d=json.load(sys.stdin); print($1)"; }

# the release for this tag, created if missing
if REL="$(api "https://api.github.com/repos/$REPO/releases/tags/$TAG" 2>/dev/null)"; then :
else REL="$(api -X POST "https://api.github.com/repos/$REPO/releases" -d "{\"tag_name\":\"$TAG\",\"name\":\"ScaleGuard ${TAG#v}\"}")"; fi
ID="$(printf '%s' "$REL" | json 'd["id"]')"

# up to 3 attempts a file: a dropped connection can leave a broken asset behind, so each attempt replaces it
upload() {
  f="$1"; n=1
  while :; do
    old="$(api "https://api.github.com/repos/$REPO/releases/$ID" | json "next((a['id'] for a in d.get('assets',[]) if a['name']=='$f'), '')")"
    [ -z "$old" ] || api -X DELETE "https://api.github.com/repos/$REPO/releases/assets/$old"
    if out="$(api -X POST -H "Content-Type: application/octet-stream" --data-binary "@dist/$f" \
        "https://uploads.github.com/repos/$REPO/releases/$ID/assets?name=$f")"; then
      printf '%s' "$out" | json 'd["name"], d["size"], d["state"]'
      return 0
    fi
    [ "$n" -lt 3 ] || { echo "Upload of $f failed 3 times; run ./publish-release.sh $TAG $f to try again" >&2; return 1; }
    n=$((n + 1)); echo "Upload of $f failed; trying again ($n of 3)" >&2; sleep 10
  done
}
for f in $FILES; do
  [ -f "dist/$f" ] || { echo "dist/$f doesn't exist" >&2; exit 1; }
  upload "$f"
done
echo "Published: https://github.com/$REPO/releases/tag/$TAG"
echo "Run it anywhere with Java 25:  curl -fLO https://github.com/$REPO/releases/latest/download/scaleguard.jar && SCALEGUARD_ADMIN_USER=admin SCALEGUARD_ADMIN_PASSWORD=choose-one java -jar scaleguard.jar"
