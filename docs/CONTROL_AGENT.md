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

1. Download: `curl -fLo scaleguard-control-agent https://github.com/dhaneeshtb/scaleguard/releases/latest/download/scaleguard-control-agent-linux-amd64 && chmod +x scaleguard-control-agent` (or `-linux-arm64`).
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

3. Start it with the one-time key from the page: `./scaleguard-control-agent -server https://scaleguard.example.com -token <key>`

The key works once, for 15 minutes. After that the agent has its own identity in `~/.scaleguard-agent/identity.json`
and is started without a key: `./scaleguard-control-agent`. Run it as a service to keep it up after a reboot, as a user
that is allowed to run those commands (for `systemctl` of system units, usually root or a sudo-free polkit rule).

`./scaleguard-control-agent -check` reads the configuration, prints what it would offer and stops.

### apps.json

| Key | Meaning |
|---|---|
| `name` | What the application is called in ScaleGuard |
| `systemd` | Shorthand for a unit: start, stop, restart with `systemctl`, status with `systemctl is-active` |
| `docker` | Shorthand for a container: `docker start/stop/restart`, status from `docker inspect` |
| `start`, `stop`, `restart`, `status` | Or the commands themselves: the program by its **full path**, then its arguments. No shell is involved. `status` exits 0 when the application runs. Leave one out and that action is not offered |
| `dir`, `timeoutSeconds` | Where the command runs, and how long it may take (default 60 seconds) |

## How it is kept safe

- **Enrolment:** a one-time key, valid 15 minutes, of which ScaleGuard keeps only a hash. The agent makes its own key
  pair on the machine and hands over the public half; the private half never leaves the machine (`identity.json`, mode 600).
- **Every message is signed, both ways** (Ed25519). The agent signs what it sends, with the time and a number used once,
  so a copied message is refused when sent again or more than two minutes late. ScaleGuard signs every instruction with a
  key the agent pinned at enrolment, so not even something sitting in the middle of the connection can forge one.
- **An instruction** names one agent, one application and one action, expires after a minute and is carried out once.
  The agent refuses one that is altered, expired, meant for another agent, or repeated.
- **On the machine:** only what `apps.json` lists can run. Programs are started directly with a bare environment (never
  through a shell, never found through `PATH`), with a time limit and capped output. Names that could be read as command
  options are refused. The agent refuses a configuration file other users can change, and a key file others can read.
- **HTTPS only**, except to a ScaleGuard on the same machine. For a private certificate authority, pass `-ca file.pem`.
- **In ScaleGuard:** only a signed-in admin can send an instruction, only for an application and action the agent
  itself offers, and each one is recorded with who sent it, from where, and what the machine answered (Activity).
- **Switch off or remove** an agent on the page and its key stops working at once.

## Good to know

- Changing ScaleGuard's admin password makes its signing key unreadable; agents then have to be enrolled again.
- The agent asks ScaleGuard for work every 3 seconds, so an instruction starts within a few seconds.
- An agent that restarts could carry out an instruction a second time if it arrives again within its one minute.
- In a ScaleGuard cluster, point agents at one node; spreading one agent's calls over several nodes is not verified.
- Not there yet: opening a SafeExpose tunnel from the agent, running one application across several agents with
  autoscaling, Windows, and updating the agent from ScaleGuard.

Admin API: [API.md](API.md#control-agents).
