# Connect your application servers for load-based routing

How to set up an application on another machine so that ScaleGuard knows how busy it is and sends more requests to the
servers with more room.

**Java applications need no code change:** add the [Java agent](#2-report-the-load-from-the-application) to the start command.
**Every other language** can use the [proxy agent](#2-report-the-load-from-the-application), a small program beside the application, or one of the small pieces of code below.

## How the two talk

```mermaid
sequenceDiagram
    participant C as Client
    participant S as ScaleGuard
    participant A as Your app (remote server)
    C->>S: request
    S->>A: request (the app's normal port)
    A-->>S: response + endpoint-load-metrics header
    Note over S: notes the load, removes the header
    S-->>C: response
```

- The load travels **on the responses the app already sends**. The app never connects to ScaleGuard.
- So on the remote server there is **no extra port, address, token or outgoing firewall rule** to set up.
- ScaleGuard needs what it needs anyway: to reach the app's port. Allow that port from ScaleGuard's address only, so that
  nobody can go around ScaleGuard.

## Setup

### 1. Add the servers in ScaleGuard

Add **each server on its own** to one host group. A name that stands for several servers, such as another load balancer or a
Kubernetes service, doesn't work here: ScaleGuard couldn't tell which one reported.

```bash
curl -X POST "http://localhost/config/hostgroups?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"groupId":"orders-hosts","scheme":"http","host":"10.0.0.11","port":"8080"}'
curl -X POST "http://localhost/config/hostgroups?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"groupId":"orders-hosts","scheme":"http","host":"10.0.0.12","port":"8080"}'
```

### 2. Report the load from the application

Do this on every server in the group.

<details open><summary><b>Java agent</b>: no code change (Java 8 or newer, Spring MVC or any other servlet application)</summary>

Build it from this repository (the build itself needs Java 17 or newer), then copy `agent/target/scaleguard-agent.jar` (140 KB) to the server:

```bash
mvn -f agent/pom.xml package
```

Add it to the start command, **before** `-jar`:

```bash
java -javaagent:/opt/scaleguard-agent.jar -jar app.jar
```

- **Can't change the command** (Docker, Kubernetes, Tomcat's own scripts): set the environment variable
  `JAVA_TOOL_OPTIONS=-javaagent:/opt/scaleguard-agent.jar`. It applies to every Java program started with that variable.
- **It worked when** the application's log says `ScaleGuard agent: reporting load on HTTP responses`. The line comes when the
  servlet classes load, for some servers only with the first request.
- **It reports** the CPU of the machine, or of the container against its limit; heap still in use after a garbage collection; time paused
  for garbage collection; and, on Java 14 or newer, threads waiting for locks. CPU and pauses together make the load used for routing. Locks are only
  shown in Backend health.
- **It opens no connection, and no port** unless you [allow profiles](#record-a-profile-from-the-console). If something in it fails, it says so in the log and the application runs on without it.
- **Java 8 to 13:** everything but the lock figures, which come from Java Flight Recorder's event streaming. In a container with a CPU limit,
  older Java updates may measure the whole machine instead of the limit. If a busy container shows a low CPU, update Java.
- **Read-only containers:** Flight Recorder needs a writable temporary folder. Without one, the lock figures are missing.
- **What it costs**, measured with a Spring Boot 4.1 application on Java 25: about 1 µs of CPU per request (41 → 42 µs), about
  8 MB of memory, 0.4% of one core when idle, and no measurable change in start time. One laptop and a tiny application, so
  measure yours.
- **Not covered:** Spring WebFlux and other applications without servlets, and responses a filter sends itself before
  a servlet is reached, such as a login rejection.
</details>

<details><summary><b>Proxy agent</b>: no code change (Node.js, Python, PHP, Ruby, Go, .NET: anything that speaks HTTP, on Linux)</summary>

One program of 6 MB without dependencies. It takes the requests from ScaleGuard, passes them on to the application unchanged and
adds the header to the answers. Build it from this repository with [Go](https://go.dev/dl/) (`GOARCH=arm64` for ARM servers):

```bash
cd agent/proxy && CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -o scaleguard-proxy-agent .
```

Run it **beside the application, in the same container**:

```bash
scaleguard-proxy-agent -listen :9000 -app http://127.0.0.1:3000
```

In a Dockerfile, for an application that listens on 3000:

```dockerfile
COPY scaleguard-proxy-agent /usr/local/bin/
CMD ["sh", "-c", "node server.js & exec scaleguard-proxy-agent -app http://127.0.0.1:3000"]
```

Then enter port **9000** in ScaleGuard instead of 3000, and let the application listen on `127.0.0.1` only.

- **It reports** CPU and memory of the container against its own limits, or of the whole machine when it has none. Memory that Linux only
  uses as cache doesn't count.
- **In Kubernetes** put it in the application's image. As a sidecar it would measure its own container, not the application's.
- **When the application is down** it answers `502`, so set a health URL in ScaleGuard as usual. If the application ends in the
  example above, the container keeps running and answers `502`; a process manager or a health check has to restart it.
- **It passes on** the host name, the visitor's address (`X-Forwarded-For`), WebSockets and streams. For gRPC let ScaleGuard connect to
  the application directly.
- **Node.js** runs your code on one thread, which can be full while the CPU shows 12%. There the piece of code below tells more; if the
  application sends the header itself, the agent leaves it as it is.
- **macOS and Windows:** it runs and passes requests on, but reports nothing.
</details>

<details><summary><b>Java without the agent</b> (Spring Boot 3, Tomcat 10 or newer, Jetty 11 or newer)</summary>

```java
import com.sun.management.OperatingSystemMXBean;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.management.ManagementFactory;

// Spring Boot: add @org.springframework.stereotype.Component. Other servers: register it for /*.
public class LoadReportFilter implements Filter {
    private final OperatingSystemMXBean os = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private volatile long next;
    private volatile String load;

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain) throws IOException, ServletException {
        long now = System.nanoTime();
        if (load == null || now - next >= 0) {        // measure twice a second, not on every request
            next = now + 500_000_000L;
            load = "TEXT cpu_utilization=" + os.getCpuLoad();
        }
        ((HttpServletResponse) res).setHeader("endpoint-load-metrics", load);
        chain.doFilter(req, res);
    }
}
```

In a container it measures against the container's CPU limit. On older servers use `javax.servlet` in place of `jakarta.servlet`.
</details>

<details><summary><b>Node.js</b> (Express, or anything that takes the same kind of middleware)</summary>

`load-report.js`:

```js
const { performance } = require("node:perf_hooks");

let last = performance.eventLoopUtilization(), busy = 0;
setInterval(() => {
  const now = performance.eventLoopUtilization();
  busy = performance.eventLoopUtilization(now, last).utilization;   // 0 = idle, 1 = no room left
  last = now;
}, 500).unref();

module.exports = (req, res, next) => {
  res.setHeader("endpoint-load-metrics", `TEXT application_utilization=${busy.toFixed(3)}`);
  next();
};
```

Then, before your routes: `app.use(require("./load-report"));`

It reports how full the event loop is, not CPU. Node runs your code on one thread, so on an 8-core server it can be
completely busy while the CPU shows 12%.
</details>

<details><summary><b>Python</b> on Linux (Flask, Django, any WSGI app)</summary>

`load_report.py`:

```python
import time


def _cpu():
    with open("/proc/stat") as f:
        v = [int(x) for x in f.readline().split()[1:9]]
    return sum(v) - v[3] - v[4], sum(v)          # busy, total


class LoadReport:
    def __init__(self, app):
        self.app, self.last, self.at, self.busy = app, _cpu(), time.monotonic(), 0.0

    def __call__(self, environ, start_response):
        if time.monotonic() - self.at > 0.5:     # measure twice a second, not on every request
            now = _cpu()
            if now[1] > self.last[1]:
                self.busy = (now[0] - self.last[0]) / (now[1] - self.last[1])
            self.last, self.at = now, time.monotonic()

        def start(status, headers, exc_info=None):
            return start_response(status, headers + [("endpoint-load-metrics", f"TEXT cpu_utilization={self.busy:.3f}")], exc_info)

        return self.app(environ, start)
```

Flask: `app.wsgi_app = LoadReport(app.wsgi_app)`. Django, in `wsgi.py`: `application = LoadReport(get_wsgi_application())`.

It reads the CPU of the whole machine, also inside a container. With a container CPU limit lower than the machine's, use
`cpu.stat` and `cpu.max` in `/sys/fs/cgroup` instead.
</details>

<details><summary><b>Any other language</b></summary>

Add this header to every response, with a share from 0 (idle) to 1 (full):

```
endpoint-load-metrics: TEXT cpu_utilization=0.42
```

- Measure once or twice a second in the background or on demand, not on every request.
- Send `application_utilization` instead when CPU doesn't show how busy the app is, for example busy workers divided by all
  workers. It is used in place of CPU.
- `mem_utilization` is optional and only counts from 0.9 up. **Don't send "used" memory from the operating system:** Linux
  fills spare memory with cache, so a healthy server would look nearly full.
</details>

### 3. Turn it on

Open the target in the admin console and set **Load balancing** to **Least loaded**, or:

```bash
curl -X POST "http://localhost/config/targetsystems?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"id":"TARGET_ID","lbStrategy":"LEAST_LOADED"}'
```

You can do steps 2 and 3 in any order, one server at a time. Until both servers being compared report, open connections decide.

### 4. Check that it works

1. On the app itself, from the ScaleGuard machine: `curl -si http://10.0.0.11:8080/ | grep endpoint-load` shows the header.
2. **Backend health** in the console shows "35% busy" next to each server.
3. Through ScaleGuard, the header is gone.

## When something looks wrong

| You see | Why |
|---|---|
| No "busy" figure for a server | It had no request in the last 10 seconds, the header is missing, or the value isn't between 0 and 1 (`42` instead of `0.42`) |
| Nearly all requests go to one server while traffic is low | Expected: with nothing else to tell them apart, even 1% less load decides. It evens out as requests overlap |
| A busy server still gets a few | Also expected. That is how ScaleGuard hears when it has room again |
| Clients see the header | The target isn't on **Least loaded**. Other strategies pass it on |
| Everything goes to a broken server | A server that fails quickly looks idle. Set a health URL, and keep passive health checks on ([Backend health](API.md#backend-health)) |

## Record a profile from the console

For servers with the Java agent, **Backend health → Profile** records up to 60 seconds of Java Flight Recorder and downloads the file. Open
it with [JDK Mission Control](https://www.oracle.com/java/technologies/jdk-mission-control.html) or your IDE to see which methods use the CPU, what
allocates memory and where threads wait. Needs Java 11 or newer on the server.

It is **off until whoever runs that server allows it**, with a port and a secret of at least 16 characters:

```bash
export SCALEGUARD_PROFILE_SECRET="$(openssl rand -hex 24)"
java -javaagent:/opt/scaleguard-agent.jar=profile=9911 -jar app.jar
```

- **Open the port to ScaleGuard's address only.** The recording travels unencrypted, like the requests to an `http` server, so keep it on a private network.
- **A recording can contain** class names, file paths, SQL and host names. Environment variables, system properties and the command lines
  of programs are left out. Share the file with care.
- **The secret isn't stored in ScaleGuard**; it is asked for each time. It signs the request and is never sent. The two
  servers' clocks may differ by up to 5 minutes.
- One recording at a time, at most about 50 MB. Both sides write to their log when one is made, ScaleGuard with the name of the admin who asked.

## Be told when a server is nearly full

Add a channel on the **Alerts** page. **Server under pressure** then tells you when a server that reports its load has had its processor or
memory 90% full for 5 minutes. It works with every load-balancing strategy. A server without requests doesn't report, so it can't raise it.
In a cluster the master judges by the requests that go through it.
