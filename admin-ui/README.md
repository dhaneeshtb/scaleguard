# ScaleGuard admin UI

React 18 and TypeScript, built with Vite and Tailwind 3. The server serves the built files at `/adminui`.

## Develop

Start a server from the repository root, then the UI with live reload:

```bash
./dev.sh                      # terminal 1: server on http://localhost:8080, prints the password
cd admin-ui && npm ci && npm start   # terminal 2: UI on http://localhost:3000
```

Sign in with `http://localhost:8080` as the host. To see your change inside the real server, stop it and run `./dev.sh --ui`.

`npm run build` type-checks as well, so run it before you open a pull request. `npm test` runs the UI
tests (`CI=true npm test` runs them once and stops).

## Where things are

| Path | What |
|---|---|
| `src/App.tsx` | Page routes |
| `src/Layout.tsx` | Sidebar, top bar and command palette; add new pages to `navSections` |
| `src/pages/`, `src/components/` | The pages |
| `src/components/ui/controls.tsx` | Shared building blocks: use these before writing new ones |
| `src/components/EntityEditor.tsx` | The editor for routes, targets and host groups |
| `tailwind.config.js`, `src/index.css` | Colours, type sizes and spacing |

[CLAUDE.md](CLAUDE.md) lists the pitfalls that have cost time before.
