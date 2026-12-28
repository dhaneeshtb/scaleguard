# Builds the admin UI for serving by the ScaleGuard server at /adminui (see DefaultResponseHandler).
# For hosting at a site root (e.g. Vercel), run plain `npm run build` instead.
set -e   # a failed build must not leave the old index.html without its scripts
node -e 'const [a,b]=process.versions.node.split(".").map(Number); process.exit(a>22||(a===22&&b>=12)||(a===20&&b>=19)?0:1)' || {
  echo "The admin UI build needs Node.js 22.12 or newer (or 20.19+); this is $(node -v)." >&2; exit 1; }
# missing, from before the move to Vite, or installed by a Node.js too old for Vite's native part
node -e 'import("vite").catch(()=>process.exit(1))' 2>/dev/null || npm ci --no-audit --no-fund
PUBLIC_URL=/adminui npm run build
mkdir -p ../adminui
rm -rf ../adminui/static
cp -r build/* ../adminui/
