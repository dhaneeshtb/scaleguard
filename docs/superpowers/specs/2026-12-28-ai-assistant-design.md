# AI assistant — design (approved 2026-12-28)

**Why.** Let an admin run ScaleGuard by asking for what they want in plain words, with their own Claude, ChatGPT or
Gemini key.

**Goals.** Put a site online with HTTPS; add, drain, weight and remove servers; balancing; rate limits, firewall and
IP blocking; explain health, traffic and certificate problems.
**Non-goals (v1).** Creating cloud servers, deleting whole routes, DNS edits, unattended changes.
**It has failed if** something changes without an admin pressing Apply, a key or certificate reaches the AI provider or
the browser, or a provider outage touches traffic.

## Approaches
| | Trade-off |
|---|---|
| **LangChain4j (chosen)** | One API for three providers, about 2 MB plus small dependencies |
| Official SDKs | 58 MB + 49 MB for two of the three providers |
| Own HTTP clients | No dependency, but three wire formats to maintain |

## How it works
- `assistant/` package: settings, conversation loop, tools, change log; `/assistant/*` admin API; Assistant page.
- **Read tools run at once; change tools never do.** They add steps to a pending change. The card is built by the server
  from the validated steps, not from the model's words. **Apply** runs the steps through the same code as the admin API.
- Before applying, each edited value must still be what the card showed; otherwise nothing runs. If a step fails, the
  steps already done are rolled back. Undo does the same check in the other direction.
- The log row is written before the first step runs: no log, no change.
- Log lines and paths come from strangers and may hold instructions for the model. The worst they can cause is a
  misleading proposal, which an admin still has to approve. Query strings, headers and secrets are never sent.
- Keys: AES-256-GCM, key derived (PBKDF2) from the admin credentials, so every cluster node can read them. Changing the
  admin password means entering the AI key again. Only the last 4 characters are ever returned.
- Each provider requires its earlier output back unchanged (reasoning signatures). LangChain4j merges those blocks, so
  `ExactReplay` puts the original JSON back into each request.
- OpenAI goes through the Responses API with `store: false`: its newer models can't use tools on Chat Completions.
- Conversations live in memory on one node and end on restart. The change log and token count are in the config database.
- Off until a key is saved. All work is on virtual threads, away from traffic.
