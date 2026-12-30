# admin-ui — agent guide

React 18 + TypeScript (Vite; `npm run build` type-checks first), Tailwind 3 (`darkMode: 'class'`) + our own components, framer-motion,
react-router 6, axios. Built output goes to `../adminui` (`./build.sh`), served by the JAR at `/adminui`.

## Structure
- `src/Layout.tsx` — sidebar (nav sections), top bar, ⌘K `CommandPalette`, control-plane ping. Add pages to `navSections`.
- `src/App.tsx` — routes. `src/pages/protection/` (Firewall, RateLimiting), `src/pages/Home.tsx` (overview),
  `src/components/EntityEditor.tsx` — the single editor for source systems / target systems / host groups
  (used by `pages/ManageHost.tsx` and `pages/ManageSource.tsx`).
- `src/components/ui/controls.tsx` — shared atoms: PageHeader, Card, Field, ToggleRow, Segmented, Stat, Pill, SaveBar.
- `src/components/sourceupdate.ts` — schemas for the three entity types; `updateSource` POSTs only schema keys
  (add a key there or it won't be saved).
- Design tokens: `tailwind.config.js` (slate is re-tinted ink, fonts Inter/JetBrains Mono), `src/index.css`
  (`sg-card`, `sg-eyebrow`, `sg-kbd`, `sg-gradient-text`, backdrop), `src/components/ui/kit.tsx` (Button, IconButton, Badge, Switch, Modal, Tooltip, Menu, `useToast`; styled by the `sg-*` rules in index.css). No component library: extend the kit instead of adding one.

## Typography
One scale (`tailwind.config.js`): 11 · 12 · 13 · 15 · 18 · 22 · 28 px, each with its line height and letter spacing. Don't pick a
size by eye; use the role classes in `src/index.css`:

| Role | Class | For |
|---|---|---|
| Page title | `sg-title` (18) | the page's name, once per page (PageHeader does it) |
| Section / card title | `sg-heading` (15) | Card titles, section headers |
| Group title | `sg-subheading` (13 semibold) | a titled group inside a card, a list item's name |
| Body | `sg-body` (13) | text people read |
| Caption | `sg-caption` (12 muted) | descriptions, hints, secondary lines |
| Label | `sg-label` (12 medium) | names of fields and figures, in sentence case |
| Figure | `sg-metric` (22) / `sg-metric-sm` (18), unit `sg-unit` | numbers; tabular so they line up |
| Overline | `sg-eyebrow` (11 capitals) | overlines and table headers only |

Capitals are for overlines and table headers, never for field or metric labels. Numbers in tables are tabular already; put
numeric columns on the right (`text-right`). The hero name on the Overview is the only `text-2xl`.

## API usage
Every call: `` `${auth.data.host}/<path>?scaleguard=true` `` with header `Authorization: auth.data.token`
(`useAuth()` from `contexts/AuthContext`).

## Rules learned the hard way
- Never define components inside another component's body — they remount on every parent render and wipe input state.
- Use react-router `Link` / `navigate`, never `<a href="/...">` for in-app pages (the JAR serves the UI under `/adminui`).
- `process.env.PUBLIC_URL` and `process.env.REACT_APP_HASH_ROUTER` are filled in at build time by `vite.config.mts`; no other `process.env` value exists in the browser.
- npm 10 can crash with "reading 'edgesOut'" when adding packages; `npx npm@11 install …` works. `npm ci` is fine on either.
- To preview without a server: `../dev-tools/ui-preview/build-preview.sh` → open `design-preview.html` (mock API in `mock.js`).
