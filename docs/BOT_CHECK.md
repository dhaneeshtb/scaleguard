# Bot check

Visitors prove they use a real browser before they reach your app, then go straight through for 12 hours. Set **per route**, for
the whole route or some of its paths. **Off by default**; a route without it behaves as it always has.

Turn it on in the admin UI: **Overview → a source system → Bot check**, or through the API (below). The AI assistant can also propose it for a route ("turn on the bot check for shop"); you approve the change as usual.

| Kind | What the visitor sees | Good for |
|---|---|---|
| **Invisible puzzle** | A page for well under a second while the browser does a small calculation | Scripts and scrapers that don't run JavaScript. Nothing leaves your site |
| **CAPTCHA** | The widget of Cloudflare Turnstile, hCaptcha or Google reCAPTCHA v2 | Bots that drive a real browser too. The provider sees your visitors, so your privacy notice may have to say so |

## Search engines always get through

A site must not drop out of search results because of the check, so these pass without it:

- **Search engines proved by their network:** Google, Bing, Apple, Yandex, Baidu, Yahoo, Naver, Seznam, PetalBot, Sogou and Mojeek. A request
  that says it is one of them is checked the way each engine documents: its address must resolve to a name in the engine's domain, and that
  name back to the address. The answer is remembered for a day. A program that only copies Googlebot's name is refused.
- **What crawlers read to find pages:** `/robots.txt`, `/llms.txt`, `/ads.txt`, `/sitemap*.xml` and `/.well-known/`.

While an address is looked up for the first time, its first requests pass (at most 50), so a real crawler is never turned away; an impostor
gains about a second once an hour. DuckDuckGo and a few small engines publish only address lists and can't be proved this way: list the
pages they should read under **Never these paths** if they matter to you.

## Before you turn it on

**Every other program gets `403`:** API clients, mobile apps, webhooks, uptime monitors and AI crawlers. So

- list the paths they use under **Never these paths**, such as `/api, /webhooks`, or
- check only some paths with **Only these paths**, such as `/search, /cart`, or
- put a fixed address (your monitor, your office) on the **exempt** list of the Rate limiting page.

Also let through: CORS preflights (`OPTIONS`). gRPC calls are not checked.

The first page a visitor asks for is replaced by the check with status `403`, so that caches and crawlers don't take it for
your page. A form sent, or data loaded by a page, without having passed gets `403` with a JSON message.

## CAPTCHA keys

1. Create a widget at [Turnstile](https://dash.cloudflare.com/?to=/:account/turnstile), [hCaptcha](https://dashboard.hcaptcha.com/) or
   [reCAPTCHA](https://www.google.com/recaptcha/admin) (choose **v2, "I'm not a robot"**), and add your route's host name there.
2. Open the route's **Bot check**, choose **CAPTCHA** and save the site key and the secret key.

All routes share the keys. The secret is encrypted with a key derived from the admin credentials and never returned; after changing the admin
password, enter it again. ScaleGuard must be able to reach the provider over HTTPS. It sends the provider the visitor's answer, not their address.

- **No keys saved:** the puzzle is used.
- **The provider can't be reached, or the saved secret is refused:** new visitors can't pass and are asked to try again. The reason is in ScaleGuard's log.
  Switch the route to the puzzle until it works again.

## API

```bash
curl -X POST "https://admin.example.com/config/sourcesystems?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"id":"<route id>","botCheck":{"enabled":true,"type":"captcha","paths":"","except":"/api, /webhooks"}}'
```

| Field (`botCheck.…`) | Default | Meaning |
|---|---|---|
| `enabled` | `false` | Turns it on for the route |
| `type` | `puzzle` | `puzzle` or `captcha` |
| `paths` | – | Paths to check, comma-separated; blank = the whole route. `/cart` covers `/cart` and `/cart/…`; `*` matches anything |
| `except` | – | Paths that are never checked, written the same way |

| Keys | |
|---|---|
| `GET /botcheck` | `{"provider": "turnstile", "siteKey": "…", "secretSaved": true}`; without keys `{"secretSaved": false}` |
| `POST /botcheck` | `{"provider": "turnstile"\|"hcaptcha"\|"recaptcha", "siteKey", "secret"}`. Without `secret` the saved one stays |
| `DELETE /botcheck` | Removes them |

Requests it stopped have the outcome `bot_check` in request analytics.

## AI crawlers

Separate from the check, a route can refuse crawlers by kind: **a source system → AI crawlers**, or `crawlers` on the source system. All are
allowed unless you block them, and it works with the bot check on or off. The AI assistant can also propose it ("block AI training on shop").

| `crawlers.…` | Refuses | Examples |
|---|---|---|
| `aiTraining` | Crawlers that collect pages to train AI models | GPTBot, ClaudeBot, CCBot, Bytespider |
| `aiSearch` | Crawlers that index pages so an AI assistant can cite them | OAI-SearchBot, PerplexityBot |
| `aiAssistants` | Assistants fetching a page for a person's question | ChatGPT-User, Claude-User |
| `seoTools` | Backlink and ranking crawlers | AhrefsBot, SemrushBot |

Each is `"allow"` or `"block"`. A blocked crawler gets `403` (outcome `crawler_blocked` in request analytics) but can still read
`/robots.txt`, and the settings page gives you the lines to add there. **Search engines and link previews have no setting and are never
refused.** Blocking `aiSearch` or `aiAssistants` means AI answers stop citing the site. `GET /analytics/crawlers` lists every crawler
ScaleGuard knows, with its kind and owner. The **SEO & AEO** page shows what each platform takes and gives back: data served to its
crawlers and crawls for each visitor it sends.

Crawlers are recognised by the name they send. One that hides its name is a matter for the bot check and rate limits.

## Limits

- A pass belongs to one IP address, so someone whose address changes, as on some mobile networks, is asked again.
- The puzzle doesn't stop a full headless browser, and people can be paid to solve CAPTCHAs. Rate limits, the firewall and
  [login protection](LOGIN_PROTECTION.md) work alongside. The rate limit counts first.
