# Sites: static hosting deployed from GitHub

Approved 2026-12-22.

**Why.** Host a website on a route without running a backend: connect GitHub once in the admin UI, and every push to the
chosen branch goes live by itself, as on Vercel. Files live on this server or in S3.

**Goals.** One-time GitHub connect from the UI; automatic deploys; local or S3 storage; deploy history and rollback;
single-page apps; a failed build never replaces the live version.
**Not in this version.** Server-rendered apps, preview links per branch, build-time environment variables, zip upload.
**Must not happen.** Any change for existing routes; repository code running on the gateway; keys shown after saving.

## Approaches considered
1. **Build on GitHub Actions, ScaleGuard commits the workflow file (chosen).** Nothing extra on the gateway, builds can't
   affect live traffic. Costs one commit in the repo, write permission to it, and Actions minutes.
2. Build on the ScaleGuard server. Nothing in the repo, but needs Node, competes with traffic and runs repo code on the gateway.

## Design
- **Target type.** A site is a target system with `scheme: site`, `host: <site id>`, exactly like cloud functions. IP rules,
  rate limits, WAF, OAuth, CORS, protocols and analytics run before it, unchanged.
- **GitHub.** The connect button registers a private GitHub App owned by the user (app manifest flow), so there is no shared
  secret and no token to paste. Stored write-only in `system_properties` (`sites.github`).
- **Noticing pushes.** The cluster's master checks every site about once a minute. A signed webhook only makes that check
  happen at once, so a gateway GitHub can't reach still deploys.
- **Plain repos** (no `package.json` build script): the branch is downloaded and published as it is.
- **Built repos.** ScaleGuard commits `.github/workflows/scaleguard-<id>.yml`, which builds and uploads an artifact; ScaleGuard
  downloads it when the run succeeds. No secrets are placed in the repo.
- **Storage.** Files are stored once per content (SHA-256), with a manifest (path -> hash) per deploy, so a deploy uploads only
  what changed and rollback is a pointer change. With S3, the local folder is a cache. Local storage exists on one node only.
- **Going live** swaps the in-memory manifest after every file and the manifest are stored. The last 10 good deploys are kept.
- **Serving.** Looked up in the manifest only (never a path on disk). `index.html`, clean URLs, SPA fallback, `404.html`, ETag,
  ranges, gzip. Dotfiles are never published.
- **State.** Replicated table `sites` (definition and deploy history as JSON).
