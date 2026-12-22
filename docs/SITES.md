# Sites

Host static websites on a route: upload a zip, or deploy from GitHub on every push. Find it under **Platform → Sites**. A site is an ordinary
target (`scheme: site`, `host: <site id>`): the request has already passed IP lists, rate limiting, the WAF and OAuth / client
authentication; CORS, per-route protocols and the access log apply as for any route.

## Upload a zip

**New site → Upload a zip.** Give it a name, choose the zip and press **Upload and publish**. It opens at `<name>.<system hostname>`:
with the system hostname `x.y.com`, a site called `abcd` is at `https://abcd.x.y.com`. No GitHub is needed.

- **DNS, once:** add a wildcard record where you manage the domain: `CNAME`, name `*.x.y.com`, value `x.y.com`. It covers every site;
  the page says so while it is missing. Nothing to add when ScaleGuard's own DNS serves the domain: it already answers every name below it.
- **Certificate:** each address gets its own when it is created, or uses a wildcard certificate for `*.x.y.com` if there is one. Let's
  Encrypt limits how many a domain gets per week (50 at the time of writing), so order the wildcard if you create many sites. If DNS wasn't
  ready, request it again from the route once it is.
- **The zip** holds the finished site with an `index.html` at its top, or inside the folder(s) everything is wrapped in. Nothing is built.
- **New version:** drop another zip on the site's page, or upload it as a new site with the same address: the site is updated, not duplicated. A zip that can't be published leaves the current version in place, and you can roll back.
- The address is an ordinary route, so its firewall, rate limits and login settings apply. It is deleted with the site. You can add your own
  domain as well. A GitHub site can take a default address too, on its page.

## Set up GitHub

1. **Connect GitHub** (once). GitHub asks you to create a private app owned by you, then which repositories it may use. For
   repositories of an organization, enter its name first.
2. **New site.** Choose the repository. ScaleGuard reads its `package.json` and suggests the build settings.
3. Enter the address and press **Deploy**. Point the address's DNS here first, so the certificate can be issued.

From then on each push to the branch goes live. A failed build or download leaves the current version in place. The last 10 good
deploys are kept; **Roll back** serves an older one at once, until the next push.

## How a push becomes a deploy

- The cluster's master checks each site's branch about once a minute (`scaleguard.sites.pollSeconds`). If GitHub can reach this
  server by a public name, a signed webhook triggers the check right away. The webhook is optional; nothing depends on it.
- **Plain files:** the branch is downloaded and the chosen folder is published.
- **Built sites:** ScaleGuard commits `.github/workflows/scaleguard-<id>.yml` to the branch. GitHub Actions installs, builds and
  uploads the output; ScaleGuard downloads it. Repository code never runs on the gateway. If the branch is protected against
  direct pushes, let the app bypass the rule, otherwise the file can't be added and the site isn't created.

Only static output can be hosted: Next.js needs `output: 'export'`, SvelteKit needs `adapter-static`. Build-time environment
variables, server rendering and per-branch previews are not supported.

## Where files are kept

| | This server | S3 |
|---|---|---|
| Files | `~/.scaleguard/sites` (`-Dscaleguard.sites.path`) | A private bucket: Amazon S3, Cloudflare R2, MinIO, … with a local cache |
| Cluster | Only the node that deployed has them; use S3 | Every node fetches what it needs |
| Configuration backup | Files are not in it; press **Deploy again** after a restore | Files stay in the bucket |

Each distinct file is stored once per site, so a deploy uploads only what changed. The access key needs `s3:PutObject`,
`s3:GetObject` and `s3:DeleteObject` on the bucket (and `s3:ListBucket`, or S3 reports missing objects as 403). The storage of an
existing site can't be changed; create it again.

## What visitors get

- `/` and folders answer `index.html`; `/about` answers `about.html`; `/docs` redirects to `/docs/`.
- **Single-page app:** other page addresses answer `index.html`. Missing scripts and images stay 404.
- Anything else is `404.html` (if the site has one) with status 404.
- ETag, gzip and byte ranges. Files with a content hash in their name are cached for a year, everything else is revalidated.
- Files and folders starting with a dot are never published. `/.well-known/*`, `/health`, `/healthz`, `/info`, `/stats`, `/config`
  and `/metrics` are answered by the gateway itself on every route, so a site can't use those addresses.

## Settings and secrets

| Property | Default | |
|---|---|---|
| `scaleguard.sites.pollSeconds` | 60 (min 10) | How often to look for pushes |
| `scaleguard.sites.maxMb` / `.maxFiles` | 1024 / 50000 | Largest site |
| `scaleguard.sites.path` | `~/.scaleguard/sites` | Local files and S3 cache |
| `scaleguard.sites.githubUrl` / `.githubApi` | github.com | GitHub Enterprise Server: `https://ghe.example.com` and `https://ghe.example.com/api/v3` |

The app's private key and the S3 secret key are stored in `system_properties` (`sites.github`, `sites.s3`), are never returned by the
API, and are part of configuration backups. The app may write code and workflows in the repositories you give it, so give it only
those. Sites live in the replicated table `sites`.

## Testing

`SitesTest` covers S3 signing, unpacking, page matching and the workflow file. `dev-tools/py/sites_backends.py` stands in for GitHub
and S3 to try the whole flow without an account.
