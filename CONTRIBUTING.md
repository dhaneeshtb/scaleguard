# Contributing to ScaleGuard

Thanks for looking. ScaleGuard is a gateway written in Java 25 on Netty, with a React admin UI. You don't need to know
the whole codebase to help: most changes touch one package. Bug reports, docs, tests and design feedback count as much as code.

- **Pick something:** [starter tasks](docs/STARTER_TASKS.md), each with the file to open and what "done" means, or
  [good first issues](https://github.com/dhaneeshtb/scaleguard/labels/good%20first%20issue).
- **Ask first if unsure:** [Discussions](https://github.com/dhaneeshtb/scaleguard/discussions). "How does X work?" is a fine question.
- **Be kind:** we follow the [Code of Conduct](CODE_OF_CONDUCT.md).

## Get it running

You need **Java 25**, **Maven** and **Node.js 22+** (Node only for the admin UI).

```bash
git clone https://github.com/YOUR-USERNAME/scaleguard.git && cd scaleguard
./dev.sh
```

It builds the UI and the server, starts them, and prints the address and a password. The first run downloads the
dependencies, so it takes a few minutes; after that it's well under a minute. Everything it stores goes to `.dev-home/` in the
checkout, never to a real installation in `~/.scaleguard`. No Docker, database or certificate is needed.

Windows: `.\dev.ps1` in PowerShell does the same (`.\dev.ps1 -Ui` to rebuild the admin UI). WSL with `./dev.sh` works too.

### Work on the admin UI

Keep `./dev.sh` running and start the UI with live reload in a second terminal:

```bash
cd admin-ui && npm start
```

Open http://localhost:3000, and sign in with `http://localhost:8080` as the host. More in [admin-ui/README.md](admin-ui/README.md).

### Run the tests

```bash
mvn test                              # everything, about a minute
mvn test -Dtest=CircuitBreakerTest    # one class
```

Tests use JUnit 4 and sit in the same package under `src/test/java`. Harnesses for load, WAF, HTTP/2, gRPC, HTTP/3 and DNS are in
[dev-tools](dev-tools/README.md); you only need them when you change those parts.

## Find your way around

A request goes: listener → route match → rate limit → WAF → load balancer → backend. The server code is in
`src/main/java/com/scaleguard/server/`:

| If you know… | Look in | What it does |
|---|---|---|
| Java basics | `http/router/` | Routes, balancing strategies, health checks, rate limits |
| Networking, Netty | `http/reverse/`, `http/h2/`, `http/h3/` | The proxy itself: HTTP/1.1, HTTP/2, gRPC, HTTP/3 |
| Security | `security/`, `security/waf/`, `security/oauth/` | Firewall rules, login protection, OAuth 2.0 server |
| DNS | `dns/` | Authoritative DNS server and resolver |
| SQL, data | `analytics/`, `db/` | Request analytics in DuckDB; settings in SQLite or PostgreSQL |
| Distributed systems | `cluster/` | Leader election, replicated change log, failover |
| TLS | `certificates/` | Let's Encrypt ordering and renewal |
| React, TypeScript | `admin-ui/src/` | The admin UI |
| Docker, Kubernetes, shell | `docker/`, `install.sh` | Packaging and installation |
| Writing | `docs/`, `README.md` | Guides and the API reference |

[CLAUDE.md](CLAUDE.md) has the detailed architecture notes and known pitfalls. They were written for AI coding agents, but they are
the best reference for people too. (`licencing/` is leftover code: the server only uses a few of its helpers, such as the one that
finds the data folder. ScaleGuard is MIT and needs no licence key.)

## Send a pull request

1. Say you're working on it: comment on the issue, or open one for anything bigger than a small fix, so you don't spend a
   weekend on something that won't fit.
2. Branch from `main` and keep the change to one topic. Small pull requests get reviewed sooner.
3. Add a test if you changed server logic, and a screenshot if you changed the UI.
4. If you added or changed an admin endpoint, update `docs/API.md` and `docs/openapi.yaml`.
5. Run `mvn test`, push, and open the pull request. A draft is welcome if you want early feedback.

If nobody has answered after a week, comment on the thread to bring it back up. If a change isn't right for the project, you'll be told why.

**Style:** match the code around yours. Log with SLF4J, not `System.out`, and never log per request at INFO. Commit messages say what
changed and where, for example `DNS: wait for the sockets to close when the server stops`.

**AI tools** are fine. You are responsible for the change: understand it, test it, and be ready to discuss it.

**Security problems:** don't open an issue. Follow [SECURITY.md](SECURITY.md).

By contributing you agree that your work is released under the project's [MIT license](LICENSE).
