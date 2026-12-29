# Sign-in in front of a route

Put a sign-in in front of an application that has none of its own: an internal dashboard, a staging site, an admin tool. Visitors sign in
with your identity provider before they reach it. The application needs no change. **Per route and off by default.**

This is for applications without a login. One that already signs its users in doesn't need it; see [login protection](LOGIN_PROTECTION.md)
for guarding an existing sign-in page.

## Set it up

1. At your provider, create an OAuth / OpenID Connect client of type **web application**:
   [Google](https://console.cloud.google.com/apis/credentials), [Microsoft Entra](https://entra.microsoft.com/), Okta, Auth0, Keycloak, or
   any other OpenID Connect provider.
2. In ScaleGuard open the route, **Sign-in**, and choose **No, it has none. Add a sign-in in front**. (The same section offers to protect a login page the application already has; a route uses one or the other.) Copy the **address to register at the provider**
   (`https://your-host/.scaleguard/signin/callback`) into the client's allowed redirect URIs.
3. Enter the provider's **issuer URL**, the **client ID** and the **client secret**.
4. Under **Who may come in**, list e-mail addresses and domains: `ann@example.com, @example.com`. Left blank, anyone the provider signs in
   gets through, which for Google means anyone with a Google account.

| Provider | Issuer URL |
|---|---|
| Google | `https://accounts.google.com` |
| Microsoft Entra | `https://login.microsoftonline.com/<tenant id>/v2.0` |
| Okta, Auth0 | `https://<your domain>` |
| Keycloak | `https://<host>/realms/<realm>` |

## What visitors and the application see

- A browser without a session is sent to the provider and comes back to the page it asked for. The session lasts 12 hours by default.
- A request that isn't a browser page load (an API call, a form post) without a session gets `401`.
- The application gets the visitor in two headers: `X-Forwarded-Email` and `X-Forwarded-User` (the provider's id for that account). Any
  the visitor sent themself are removed first, so the application can trust them, **as long as it can only be reached through ScaleGuard**.
- `/.scaleguard/signin/logout` ends the session on this site. It doesn't sign the visitor out of the provider.
- **Only these paths** limits the sign-in to part of the route. **Never these paths** leaves webhooks, health checks and APIs with their
  own keys open.

## API

```bash
curl -X POST "https://admin.example.com/config/sourcesystems?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"id":"<route id>","signIn":{"enabled":true,"issuer":"https://accounts.google.com","clientId":"…","clientSecret":"…","allow":"@example.com"}}'
```

| Field (`signIn.…`) | Default | Meaning |
|---|---|---|
| `enabled` | `false` | Turns it on for the route |
| `issuer` | – | The provider's issuer URL. `https` only, except a provider on this machine |
| `clientId`, `clientSecret` | – | From the provider. The secret is encrypted with a key derived from the admin credentials and comes back as `enc:…`; leave it out of an update to keep the saved one. After changing the admin password, enter it again |
| `allow` | anyone | E-mail addresses and `@domains`, comma-separated |
| `paths`, `except` | whole route | As for the [bot check](BOT_CHECK.md) |
| `sessionHours` | `12` | 1 to 720 |

Requests it answered itself (redirects, the callback, refusals) have the outcome `sign_in` in request analytics.

## How it works, and its limits

- OpenID Connect authorization code flow with PKCE. ScaleGuard reads `<issuer>/.well-known/openid-configuration`, sends the browser to the
  provider, and exchanges the code at the provider's token endpoint over TLS. Of the ID token it checks issuer, audience, expiry and the
  nonce of this sign-in; the e-mail must not be marked unverified.
- The session is a signed cookie (`sg_user`, HttpOnly, SameSite=Lax, Secure on HTTPS routes), valid for that route only. Nothing is stored,
  so every node of a cluster accepts it, and it can't be ended from the server before it runs out: removing someone from **Who may come in**
  takes effect when their session ends. Use a short session for sensitive applications.
- Changing the admin password signs everyone out, as the key changes with it.
- ScaleGuard must be able to reach the provider. If it can't, visitors see "Sign-in isn't available right now" and nobody new gets in.
- Not included: group or role rules, SAML, signing out at the provider, and passing the provider's access token to the application.
