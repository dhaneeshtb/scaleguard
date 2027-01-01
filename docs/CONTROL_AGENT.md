# Control agents: start, stop and restart applications on other machines

In the admin UI: **Platform → Agents**.

A control agent is a small program (`scaleguard-control-agent`) you run on a machine whose applications you want to manage
from ScaleGuard. It is a separate program from the load agent (`scaleguard-proxy-agent`) on purpose: the one that can start
and stop applications is never the one that sits in their request path.

```
   ScaleGuard  <──── HTTPS, started by the agent ────  agent on the machine ──> systemctl / docker / your scripts
   "restart billing"                                    looks "billing" up in its own apps.json and runs that
```

- **The agent connects out.** Nothing listens on the machine, so it works the same on the ScaleGuard server itself, on
  the same network, or deep inside a private network.
- **ScaleGuard never sends a command.** It can only name an application and one of `start`, `stop`, `restart`, `status`.
  What that means is written in a file on the machine. If the ScaleGuard admin account were taken over, the attacker
  could restart the listed applications and nothing else.

## Add an agent

**Agents → Add agent** gives you three things to paste on the machine:

1. Download: `curl -fLo scaleguard-control-agent https://github.com/dhaneeshtb/scaleguard/releases/latest/download/scaleguard-control-agent-$(uname -s | tr A-Z a-z)-$(uname -m | sed 's/x86_64/amd64/;s/aarch64/arm64/') && chmod +x scaleguard-control-agent` (Linux and macOS, Intel and ARM; on macOS use `docker` or `start`/`stop`/`status` commands, there is no systemd).
2. Say what it may manage, in `~/.scaleguard-agent/apps.json`:

```json
{"apps": [
  {"name": "billing", "systemd": "billing.service"},
  {"name": "shop",    "docker": "shop-web"},
  {"name": "report",  "start": ["/opt/report/start.sh"], "stop": ["/opt/report/stop.sh"],
                      "restart": ["/opt/report/restart.sh"], "status": ["/opt/report/status.sh"],
                      "dir": "/opt/report", "timeoutSeconds": 120}
]}
```

   Every key is described under [apps.json](#appsjson) below.

3. Start it with the one-time key and the server's fingerprint, both in the command the page shows:
   `./scaleguard-control-agent -server https://scaleguard.example.com -token <key> -fingerprint sha256:…`

The key works once, for 15 minutes. After that the agent has its own identity in `~/.scaleguard-agent/identity.json`
and is started without a key: `./scaleguard-control-agent`. Run it as a service to keep it up after a reboot, as a user
that is allowed to run those commands (for `systemctl` of system units, usually root or a sudo-free polkit rule).

**As a service.** After it has enrolled, `./scaleguard-control-agent -install` (agent 1.8 or newer) makes it start with the
machine and restart if it stops: a systemd unit on Linux (system-wide when run with `sudo`, running as the user who
called `sudo`; otherwise that user's own unit), a launch agent on macOS. `-uninstall` stops and removes it. Neither
touches the agent's folder. Give `-dir` with both if the agent does not use the default folder.

`./scaleguard-control-agent -check` reads the configuration, prints what it would offer and stops.

### apps.json

Everything ScaleGuard may do with an application on this machine is written here, by whoever runs the machine. The file
is `apps.json` in the agent's folder (`~/.scaleguard-agent/`, or `-config <file>`). It must not be writable by other
users (`chmod 644`), a misspelt key is an error rather than ignored, and the agent reads it when it starts: restart the
agent after a change. `./scaleguard-control-agent -check` tells you what it understood.

```json
{"apps": [
  {"name": "billing", "systemd": "billing.service", "address": "10.0.0.5:8080"},
  {"name": "shop",    "docker": "shop-web", "address": "127.0.0.1:3000", "tunnel": true},
  {"name": "report",
   "start":   ["/opt/report/start.sh"],
   "stop":    ["/opt/report/stop.sh"],
   "restart": ["/opt/report/restart.sh"],
   "status":  ["/opt/report/status.sh"],
   "dir": "/opt/report", "timeoutSeconds": 120,
   "address": "127.0.0.1:9000", "tunnel": true, "pidfile": "/opt/report/report.pid"}
]}
```

| Key | Needed | Meaning |
|---|---|---|
| `name` | yes | What the application is called in ScaleGuard. Letters, digits and `. _ -`, up to 63, unique in the file |
| `systemd` | one of these three | Shorthand for a unit: start, stop, restart with `systemctl`, status with `systemctl is-active`. Linux only |
| `docker` | | Shorthand for a container: `docker start/stop/restart`, status from `docker inspect` |
| `start`, `stop`, `restart`, `status` | | Or the commands themselves, each a list: the program by its **full path**, then its arguments. No shell is involved (for one, write `["/bin/sh", "-c", "…"]`). `status` exits 0 when the application runs. Leave one out and that action is not offered. Not together with `systemd` or `docker` |
| `dir` | no | The folder the commands run in (full path) |
| `timeoutSeconds` | no | How long a command may take before it is stopped. Default 60, 1 to 3600 |
| `address` | no | `host:port` where the application listens. Offered on the Agents page when the application is put behind a route. Needed for `tunnel` |
| `tunnel` | no | `true` lets ScaleGuard reach `address` through this agent's own connection, for a machine it cannot connect to (see *Through the agent*). Default `false`: nothing is ever tunnelled unless this says so |
| `hostHeader` | no | With `tunnel`: the `Host` header the application should receive, e.g. `localhost:3000`, for one that only answers to a certain name (many development servers). Default: the host the visitor asked for |
| `ports` | no | Several copies of this application on the machine, one per port: `"ports": [9001, 9002]`. Each becomes its own application named `name.port` (`shop.9001`), and `{port}` in `start`, `stop`, `restart`, `status`, `systemd`, `docker`, `address`, `pidfile` and `dir` stands for its port. `{port}` must appear in `start` (or the `systemd`/`docker` name) |
| `pidfile` | no | Full path of a file holding the application's process id. Lets the agent report its CPU and memory when it is neither a systemd unit nor a container |

Several copies on one machine, each on its own port:

```json
{"name": "shop", "ports": [9001, 9002, 9003],
 "start":  ["/opt/shop/run.sh", "--port", "{port}"],
 "stop":   ["/opt/shop/stop.sh", "{port}"],
 "status": ["/opt/shop/status.sh", "{port}"],
 "address": "127.0.0.1:{port}", "pidfile": "/run/shop-{port}.pid", "tunnel": true}
```

A group (several machines, or scaling by load) needs `start`, `stop` and `status`. The commands run as the user the agent
runs as, with a bare environment (`PATH`, `HOME`, `LANG` only).

## How it is kept safe

- **Enrolment:** a one-time key, valid 15 minutes, for the one agent it was made for, of which ScaleGuard keeps only a
  hash. The agent makes its own key pair on the machine and hands over the public half; the private half never leaves
  the machine (`identity.json`, mode 600). The command also carries the **fingerprint** of ScaleGuard's own key: if the
  server that answers has another key, the agent stops and saves nothing, so it cannot be enrolled with a look-alike.
- **Every message is signed, both ways** (Ed25519). The agent signs what it sends, with the time and a number used once,
  so a copied message is refused when sent again or more than two minutes late. ScaleGuard signs every instruction with a
  key the agent pinned at enrolment, so not even something sitting in the middle of the connection can forge one.
- **An instruction** names one agent, one application and one action, expires after a minute and is carried out once.
  The agent refuses one that is altered, expired, meant for another agent, or repeated.
- **On the machine:** only what `apps.json` lists can run. Programs are started directly with a bare environment (never
  through a shell, never found through `PATH`), with a time limit and capped output. Names that could be read as command
  options are refused. The agent refuses a configuration file other users can change, and a key file others can read.
- **HTTPS only**, except to a ScaleGuard on the same machine. For a private certificate authority, pass `-ca file.pem`.
- **The machine keeps its own record:** every instruction carried out, refused or ignored is appended to
  `~/.scaleguard-agent/audit.log` (readable by the agent's user only), whatever ScaleGuard's own log says. Instructions
  already carried out are remembered across restarts of the agent (`seen.json`).
- **Refusals are logged on the server** (wrong signature, repeated message, clock too far off, unknown agent, bad
  enrolment key), at most ten a minute so the log can't be flooded.
- **In ScaleGuard:** only a signed-in admin can send an instruction, only for an application and action the agent
  itself offers, and each one is recorded with who sent it, from where, and what the machine answered (Activity).
- **Switch off or remove** an agent on the page and its key stops working at once.

## Changing a key, and taking access away

**A new key.** On an agent's card, **New key** asks the agent to replace its key (agent 1.6 or newer). Nothing is done on
the machine by hand. With its next call the agent makes a new key, writes it down, and offers it in a message signed
with its current key, with proof that it holds the new one. Both keys are accepted until the agent's first message
signed with the new one; from that message on the old key is refused, and the agent's tunnel connections are closed so
that they are opened again with the new key. The order makes it safe to interrupt: if the agent stops half-way, or an
answer is lost, it still holds a key ScaleGuard accepts and simply finishes the change on its next call.

**Taking access away.** Switching an agent off, or removing it, is immediate: its next message is refused whichever
endpoint it calls, and the tunnel connections it holds open are closed at once rather than when it next calls.
Switching it back on restores it with the same key; after **Remove** the machine has to be enrolled again.

**Approving new agents.** With **New agents need approval** switched on (Agents page, off by default), a machine that
enrols shows up as *Waiting for approval*: it can be seen, with what it offers, but nothing is sent to it, it is given no
tunnel and its copies get no requests until an admin presses **Approve**. Agents enrolled before the switch was turned
on are not affected.

**Stopping an action.** **Cancel** next to a waiting or running action in the Activity list. One the agent has not
collected is withdrawn. One it is carrying out is ended by the agent on its next call (the command is stopped, exit
code 130) and shown as *Cancelled*. For an application in a group, a cancelled action counts like a failed one: that
machine is left alone for a minute.

## What happens to an instruction

| Shown as | Meaning |
|---|---|
| Waiting for the agent | Queued; the agent collects it on its next call |
| Running | The agent said it started |
| Done / Failed (code) | The machine answered; the output is kept |
| Not collected | The agent did not call within a minute, so it was withdrawn and will not run later |
| Not started | Collected, but the agent never said it started (it was stopped at that moment) |
| No answer | Started, and no answer within the action's own time limit plus half a minute |

One action runs at a time per application. The record is kept for 90 days (the latest 300 entries).

## One application on several machines

On the Agents page, **Applications on several machines → New**: choose the application, how many copies to keep running, and
the machines it may run on (one copy per machine; every machine that offers it is ticked for you). From then on ScaleGuard
keeps that number true:

- a copy stops, or its machine goes away → a copy is started on another machine of the group;
- you lower the number → one copy is taken out of the load balancer, its requests finish (up to 15 seconds), then it is stopped;
- **Rolling restart** → the running copies are restarted one machine at a time, each taken out first and put back when it runs again;
- the switch pauses all of this, for maintenance by hand.

To have requests follow the copies, choose the route's backends under **Send requests through** and confirm each machine's
address (an application can say where it listens with `"address": "10.0.0.5:8080"` in apps.json; what you confirm on the
page is what is used). A copy gets requests only while it runs, is not being taken out, and passes ScaleGuard's own health check.

**Healing.** Three things are put right without anyone asking:

- a copy that stops is started again, on the same machine or, if that fails, on another of the group;
- a machine that goes away has its copy started elsewhere;
- with *Restart a copy that stops answering* (on for a new group with a route; set per group), a copy that is still
  running but has not answered for the set number of seconds is restarted (with its `restart` command, or stopped and
  started again when it has none). "Not answered" means: it fails the health check set on its backend under Routes, if
  there is one; otherwise ScaleGuard tries a connection to its address every few seconds and it refuses. A copy behind
  a tunnel can't be tried that way, so there it goes by the health check, or by requests that failed.

Healing is careful in the same way as the rest: nothing while another action runs or most machines are unreachable,
one copy at a time, the same copy at most once in five minutes and a group at most once a minute, so copies that all
fail because of something they share are not restarted in a loop. A tunnel whose agent connections are gone is not
taken for a broken application. Each restart is in the Activity list, by "group … (healing)". A health check with a
path on the route (Routes → the target) notices a hung application that a plain connection test would not.

**A new address.** Under **Send requests through**, *A new address…* makes the route for you: give the address people will
use (`https://shop.example.com`) and a route named after the application is made, with the copies as its only backends.
Everything else about it (certificate, firewall, sign-in) is changed under Routes like any route.

**Several copies on one machine.** An application listed with `"ports"` in apps.json shows as one line per copy
(`shop.9001`, `shop.9002`); tick the ones the group may use.

**Where copies go.** Give each machine a **Place** on its card (an office, a network, a region). A new copy goes to the
place with the fewest copies, then to the machine with the fewest, then to the least busy machine (by CPU, in steps of
20%); the copy that is taken out comes from the other end. With no places named and nothing measured, the order of the
list decides, as before.

**By CPU and memory.** Next to requests in progress, a group can keep the CPU or the memory of the machines that run a
copy under a percentage. As Kubernetes does it: with 2 copies at 90% CPU and 60% wanted, 3 are asked for. The largest of
the three measurements decides. CPU and memory work without a route.

**Down to none.** With *Fewest copies* 0 and a route, the application is stopped when no request was answered for the
quiet time. The next request starts a copy and is held until it serves (up to 30 seconds, then 503 with `Retry-After`).
Applies to ordinary and WebSocket requests, not gRPC. In a cluster a request reaching any node wakes it.

**By load.** Tick *Change the number of copies with the load* and give the fewest and most copies and how many requests
in progress one copy should have at most. ScaleGuard counts the requests it has in progress to the group's copies
(smoothed over about ten seconds) and keeps enough copies for that: more as soon as the load asks for it, fewer only
after three quiet minutes (`-Dscaleguard.agents.scaleDownSeconds`), one at a time. The plus and minus are then off; the
pause switch stops this too. In a cluster every node tells the node that manages the groups what its own proxy sees, every three seconds,
so the figure is for the whole cluster.

It is careful on purpose: one change at a time per application; a machine where a start just failed is left alone for a
minute and another is tried; and when most of a group's machines stop answering at once nothing is changed at all, because
that is far more often the network than all of them failing together. The application needs `start`, `stop` and `status`
in apps.json. ScaleGuard still only ever sends those action names: a group adds no new power over the machine.

## Through the agent: a machine ScaleGuard cannot connect to

A laptop, or a server in a private network, can be reached by nothing from outside, but its agent already connects out to
ScaleGuard. With `"tunnel": true` and an `address` in apps.json, that connection can carry the requests too:

1. In apps.json on the machine: `{"name": "shop", …, "address": "127.0.0.1:3000", "tunnel": true}`. Restart the agent.
2. On the Agents page, **Applications on several machines → New** (or **Change**): choose the application, the route's
   backends under **Send requests through**, tick the machine, and tick **Through the agent** (ticked for you when the
   machine allows it).

The agent then keeps a few connections to ScaleGuard waiting. ScaleGuard listens on a port of its own loopback address for
that application and makes it the route's backend; a request sent there travels down one waiting connection, and the
agent passes it to `address`. Nothing listens on the machine, no port is opened in its network, and there is no separate
tunnel program to run.

- **What it can reach:** only the `address` written in apps.json, and only for applications that say `"tunnel": true`.
  ScaleGuard names the application, never an address, and an application without the flag is refused by the agent.
- **Who can open one:** each connection starts with a message signed by the agent's key (as every agent message is), for
  an application an admin has put behind the tunnel; anything else is refused.
- **Host name:** the application receives the host the visitor asked for (`shop.example.com`) in the `Host` header,
  as with other tunnels, so the addresses it builds are the public ones. An application that only answers to its own
  name can ask for it with `"hostHeader": "localhost:3000"` in apps.json.
- **Redirects:** when the application redirects to its own address (`http://localhost:3000/login`), the visitor gets the
  same path at the public address. Links the application writes into its pages are its own: give it its public address
  in its settings (often called base URL or site URL) if it has one.
- **Limits:** each connection carries one of ScaleGuard's connections to the application at a time, so a very busy
  application is better reached directly. An agent behind an outgoing HTTP proxy cannot open a tunnel yet.

**In a cluster** the agents' connections end on one node (the master), but the route works on every node: each node
listens on the same loopback port and passes a connection on to the master, node to node, and an agent that happens to
call another node has its tunnel connections passed on the same way. The loopback port is kept with the group, so it is
the same on every node and after a restart.

## What the machine and its applications use

Every 15 seconds the agent reads, and sends with its next call: the machine's CPU (percent of all cores), memory and
disk (of the root file system); and for each application its CPU (percent of one core) and memory, where they can be
read: a systemd unit (from systemd's own accounting), a container (`docker stats`), or any application with a `pidfile`
(that one process, not its children). The Agents page shows the latest values; they are not kept over time. Linux and
macOS. What an agent reports is shown, never acted on.

## Good to know

- **Pace:** ScaleGuard tells each agent when to call next: every 3 seconds for a few agents, more slowly as there are
  more (up to 30 seconds), and every second while something is running. Agents add a random fifth, and back off up to a
  minute when ScaleGuard can't be reached, so a restart of ScaleGuard is not met by all of them at once.
- **Cluster:** agents can call any node. One node, the master, keeps who is connected and what is queued; the others pass
  agents' calls on to it. After a master change the new master signs with the same key and agents carry on (they retry
  for the few seconds of the election). Verified in ledger mode with three nodes; with a Postgres-backed cluster point
  agents at one node.
- Changing ScaleGuard's admin password makes its signing key unreadable; agents then have to be enrolled again.
- If the agent is killed while an action runs, the command it started may still finish on the machine; ScaleGuard shows
  "No answer" because nothing reported back.
- Not there yet: opening a SafeExpose tunnel from the agent, changing the number of copies by load (autoscaling),
  Windows. Updating the agent from ScaleGuard is left out on purpose: it would let the server run new code
  on the machine, which is exactly what this design rules out.

Admin API: [API.md](API.md#control-agents).
