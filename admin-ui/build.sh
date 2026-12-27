# Builds the admin UI for serving by the ScaleGuard server at /adminui (see DefaultResponseHandler).
# For hosting at a site root (e.g. Vercel), run plain `npm run build` instead.
set -e   # a failed build must not leave the old index.html without its scripts
[ -x node_modules/.bin/vite ] || npm ci --no-audit --no-fund   # missing, or left from before the move to Vite
PUBLIC_URL=/adminui npm run build
mkdir -p ../adminui
rm -rf ../adminui/static
cp -r build/* ../adminui/
