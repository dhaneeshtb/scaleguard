# Routes from Docker labels

Label a container and ScaleGuard gives it a route: no console, no API call. Start a second container with the same label and both
share the traffic; stop them and the route goes. **Off by default**, and only containers that carry the label are ever touched.

```bash
docker run -d --label scaleguard.host=shop.example.com -p 3000 my-shop
```

## Turn it on

Start ScaleGuard with `-Dscaleguard.docker=true` (or the environment variable `SCALEGUARD_DOCKER=true`). It must be able to read
Docker's socket:

- **ScaleGuard as a jar on the Docker host:** the user it runs as needs access to `/var/run/docker.sock`. Publish the container's port
  (`-p 3000`, any host port): ScaleGuard uses the published one. On Linux an unpublished port works too, through the container's own address.
- **ScaleGuard in Docker:** mount the socket read-only, `-v /var/run/docker.sock:/var/run/docker.sock:ro`, and put ScaleGuard and the
  applications on the same Docker network. No ports need publishing.

Reading that socket shows everything about every container on the machine, and with write access it is as good as root there. Mount it
read-only, or put a socket proxy that allows only `GET /containers/json` in front and point `scaleguard.docker.host` at it.

## Labels

| Label | Default | Meaning |
|---|---|---|
| `scaleguard.host` | – | The public host name. This label is what opts a container in |
| `scaleguard.port` | the container's only port | Which port the application listens on. Required when it has several or none declared |
| `scaleguard.path` | `/` | Base path of the route, to put several applications under one host |
| `scaleguard.https` | `false` | `true` makes an HTTPS route and requests a free certificate, as for any route with automatic certificates. The name's DNS must point at ScaleGuard |
| `scaleguard.scheme` | `http` | `https` when the application itself speaks TLS |

## What it does

- Every 5 seconds it asks Docker for the running containers that carry `scaleguard.host`.
- Containers with the same host and path become the servers of one route, named `docker: <host>`. It appears in the console like any
  other route, and what you set on it there (firewall, rate limit, bot check, login protection) is kept.
- A container that stops leaves its route at once. When the last one is gone the route stays without servers for 10 minutes, so a
  restart or deploy doesn't lose its settings, and is then removed.
- **A route you made by hand is never changed.** If one already serves that host and path, the container is skipped and
  `GET /docker` says so. The same goes for a label that isn't a host name, or a container with several ports and no `scaleguard.port`.
- If Docker can't be reached, the routes stay as they are and the reason is logged once.
- In a cluster the master does this, and the other nodes get the routes like any other change. The addresses must be reachable from
  every node, so on several machines publish the ports and set `scaleguard.docker.publishedHost` to an address the others can reach.

`GET /docker?scaleguard=true` (with a token): `{"enabled", "checkedAt", "routes": [{"host", "path", "containers", "servers"}], "skipped": ["…"], "error"?}`.

| Setting | Default | |
|---|---|---|
| `scaleguard.docker` | `false` | Turns discovery on |
| `scaleguard.docker.host` | `unix:///var/run/docker.sock` | Or `tcp://host:2375`. Plain HTTP only: keep a TCP endpoint on a private network |
| `scaleguard.docker.pollSeconds` | `5` | How often the list is read |
| `scaleguard.docker.removeAfterMinutes` | `10` | How long a route without containers is kept |
| `scaleguard.docker.publishedHost` | `127.0.0.1` | Where published ports are reached from ScaleGuard |

Not yet: Docker's event stream (a new container shows after up to 5 seconds), Docker Swarm services, and TLS to a remote Docker daemon.
