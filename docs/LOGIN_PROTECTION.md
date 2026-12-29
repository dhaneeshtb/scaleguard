# Login protection

For apps that already have their own sign-in. ScaleGuard doesn't add a second login: it watches the app's login
pages and stops password guessing, bots and unwanted countries before they reach the app. Users sign in exactly as
before.

It is set **per route** and is **off by default**. A route without it behaves as it always has.

Turn it on in the admin UI: **Overview → a source system → Sign-in**, and choose **Yes, it has its own login page. Protect it**, or through the API (below).

## What it does

| Feature | What happens | Applies to |
|---|---|---|
| **Slow-down** | After *Slow down after* failed sign-ins from one IP within the *Counting window*, that IP's requests to the login paths get `429` with `Retry-After` until the window ends | Login paths |
| **Automatic block** | After *Block the IP after* failed sign-ins (attempts made while slowed down count too), the IP goes on the gateway blocklist for *Block for* minutes: `403` on every route, on every node | Login paths |
| **Firewall block** | After *Block after firewall hits* requests refused by the firewall on this route, the IP is blocked the same way | The whole route |
| **Bot check** | A browser opening a login page first gets a short puzzle page (well under a second), then a cookie valid for 12 hours, bound to its IP. Requests without the cookie that aren't a browser page load get `403` | Login paths |
| **Country rule** | Only the listed countries may use the login paths ("Only these"), or all but them ("All but these"). Others get `403` | Login paths |
| **Alerts** | A JSON `POST` to your webhook when an IP is slowed down or blocked | The route |

A failed sign-in is a response from your app with one of the *Failed sign-in answers* statuses (default `401,403`) on a
login path. The rest of the route (pages, APIs, assets) is untouched, except by the firewall block.

Automatic blocks show on the **Blocked IPs** page with a note such as "Auto-banned: 20 failed sign-ins in 10 min on
shop", and can be lifted there. An IP on the **exempt** list (Rate limiting page) is never blocked automatically.

## Before you turn it on

- **Failed-sign-in answers.** Check what your app returns for a wrong password. Many APIs return `401`. Some HTML
  forms return `200` with an error message: those can't be told apart from a success, so slow-down and blocking
  won't trigger. The bot check, country rule and firewall block still work.
- **Client IPs.** Counting and blocking use the real client IP. Behind a load balancer or CDN, add it on the
  **Rate limiting** page under trusted proxies, or every user will look like the proxy's IP.
- **Bot check and non-browser clients.** A mobile app or API client that posts to a login path without opening it in
  a browser first gets `403` while the bot check is on. Leave the bot check off for such paths, or list only the
  browser login page (`/login`) and not the API path.
- **Other pages.** To check more than the login pages, or to use a CAPTCHA, see the [bot check](BOT_CHECK.md) for any route.
  A visitor who passed one puzzle doesn't get the other.
- **Country rule needs IP location.** Turn on IP location on the **Visitor map** page. An IP that hasn't been located
  yet is let through, and is looked up so the rule applies from the next request.

## Settings

| Field (API: `loginGuard.…`) | Default | Meaning |
|---|---|---|
| `enabled` | `false` | Turns the whole feature on for the route |
| `paths` | — | Login paths, comma-separated. `/login` covers `/login` and `/login/…`; `*` matches anything (`/api/*/auth`) |
| `failStatuses` | `401,403` | Your app's responses that mean a failed sign-in |
| `windowMinutes` | `10` | Counting window, 1–1440 |
| `maxFailures` | `5` | Failed sign-ins before slow-down; `0` = off |
| `banAfter` | `20` | Failed sign-ins before an automatic block; `0` = off |
| `banMinutes` | `60` | Length of an automatic block, 1–43200 (30 days) |
| `wafBanAfter` | `0` | Firewall blocks on the route before an automatic block; `0` = off |
| `challenge` | `false` | Bot check on the login paths |
| `countries` | — | Two-letter country codes, e.g. `IN, AE`; blank = any country |
| `countryMode` | `allow` | `allow` = only these countries, `deny` = all but these |
| `alertWebhook` | — | `http(s)` URL for alerts; blank = none |

Example:

```bash
curl -X POST "https://admin.example.com/config/sourcesystems?scaleguard=true" \
  -H "Authorization: $TOKEN" -H "Content-Type: application/json" \
  -d '{"id":"<route id>","loginGuard":{"enabled":true,"paths":"/login, /api/auth/token","failStatuses":"401",
       "maxFailures":5,"windowMinutes":10,"banAfter":20,"banMinutes":60,"challenge":true,
       "countries":"IN, AE","countryMode":"allow","alertWebhook":"https://hooks.slack.com/services/…"}}'
```

Turn it off with `{"id":"<route id>","loginGuard":{"enabled":false}}`.

## Alerts

Each alert is a `POST` with `Content-Type: application/json`:

```json
{
  "text": "ScaleGuard: 203.0.113.9 blocked on every route for 60 min: 20 failed sign-ins in 10 min on shop.",
  "content": "…same text…",
  "event": "login.banned",
  "route": "shop",
  "ip": "203.0.113.9",
  "country": "NL",
  "time": 1797004451173
}
```

`text` is read by Slack and Microsoft Teams incoming webhooks, `content` by Discord. Events: `login.slowed`,
`login.banned`. `country` is present when the IP has been located. At most 20 alerts a minute are sent per route.

## Limits

- Counters are kept in memory on each node, so in a cluster each node counts the requests it receives. Blocks are
  shared: once any node blocks an IP, every node refuses it.
- Counters reset when ScaleGuard restarts. Blocks don't; they last until they expire.
- Failures are counted per IP, not per username.
- HTTP/1.1, HTTP/2 and HTTP/3 requests are covered. gRPC calls are not.
- The bot check stops scripts that don't run JavaScript. A full headless browser can pass it; slow-down and blocking
  still apply to it.
