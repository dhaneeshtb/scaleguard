#!/bin/bash
# NGINX vs ScaleGuard on Linux in Docker (works on a Mac with Docker Desktop). The proxy gets PROXY_CPUS; the Go backend
# and load generator get LOAD_CPUS; all share one network namespace. Each run prints req/s, p50/p99, the proxy's CPU time
# per request, and context switches / core migrations per second of its I/O threads (ScaleGuard) or workers (NGINX).
#
#   (cd ../.. && mvn -q -DskipTests package)          # ScaleGuard jar with -Dscaleguard.pinThreads
#   ./docker-bench.sh setup                            # builds the Go tools, compiles LbHarness, starts the bench container
#   ./docker-bench.sh run nginx|nginx-pinned|sg|sg-pinned [/|/16k]
#   ./docker-bench.sh matrix [rounds]                  # alternating runs of all four for / and /16k (default 3 rounds)
#   ./docker-bench.sh down
#
# Env: PROXY_CPUS (2-9), LOAD_CPUS (0-1), C connections (16 per proxy core), DUR seconds (15), SG_HEAP (2g),
#      SG_JAR (../../target/scaleguard-1.0-SNAPSHOT.jar), IMG (eclipse-temurin:25-jdk; any JDK 25 image with taskset).
# With few LOAD_CPUS the load generator caps req/s for both proxies: compare cpu_us/req then. Take medians of the rounds.
set -eu
HERE=$(cd "$(dirname "$0")" && pwd); W=$HERE/run-docker
PROXY_CPUS=${PROXY_CPUS:-2-9}; LOAD_CPUS=${LOAD_CPUS:-0-1}; DUR=${DUR:-15}; SG_HEAP=${SG_HEAP:-2g}
IMG=${IMG:-eclipse-temurin:25-jdk}; SG_JAR=${SG_JAR:-$HERE/../../target/scaleguard-1.0-SNAPSHOT.jar}

cpus() { local out=() a b; IFS=, read -ra parts <<< "$1"; for p in "${parts[@]}"; do a=${p%-*}; b=${p#*-}; for ((c=a; c<=b; c++)); do out+=($c); done; done; echo "${out[@]}"; }
CORES=($(cpus "$PROXY_CPUS")); N=${#CORES[@]}; C=${C:-$((N * 16))}

setup() {
  mkdir -p "$W/cls" "$W/home"
  local arch; arch=$(docker run --rm --entrypoint uname "$IMG" -m); case $arch in aarch64|arm64) arch=arm64;; *) arch=amd64;; esac
  cat > "$W/backend.go" <<'EOF'
// bench upstream: / = 12 bytes, /16k = 16 KB, keep-alive
package main

import ("net/http"; "os"; "strings")

func main() {
	small, big := []byte("hello world\n"), []byte(strings.Repeat("x", 16*1024))
	http.HandleFunc("/16k", func(w http.ResponseWriter, r *http.Request) { w.Header().Set("Content-Type", "text/plain"); w.Write(big) })
	http.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) { w.Header().Set("Content-Type", "text/plain"); w.Write(small) })
	http.ListenAndServe(os.Args[1], nil)
}
EOF
  (cd "$W" && GOOS=linux GOARCH=$arch CGO_ENABLED=0 go build -o be backend.go && GOOS=linux GOARCH=$arch CGO_ENABLED=0 go build -o load "$HERE/../go/load.go")
  javac -nowarn -d "$W/cls" -cp "$SG_JAR" "$HERE/../java/LbHarness.java"
  # sums the I/O threads of a JVM (sg <pid>) or the NGINX workers (nginx): forced voluntary migrations
  cat > "$W/stat.sh" <<'EOF'
#!/bin/sh
f=0; v=0; m=0
if [ "$1" = sg ]; then list=$(for t in /proc/$2/task/*; do case $(cat $t/comm 2>/dev/null) in sg-io*) echo $t;; esac; done)
else list=$(for p in /proc/[0-9]*; do grep -q "worker process" $p/cmdline 2>/dev/null && echo $p; done); fi
for t in $list; do [ -r $t/status ] || continue
  f=$((f + $(awk '/^nonvoluntary_ctxt_switches/{print $2}' $t/status))); v=$((v + $(awk '/^voluntary_ctxt_switches/{print $2}' $t/status)))
  m=$((m + $(awk '/nr_migrations/{print $3}' $t/sched 2>/dev/null || echo 0)))
done
echo "$f $v $m"
EOF
  chmod +x "$W/stat.sh"
  local masks="" c
  for c in "${CORES[@]}"; do masks="$masks 1$(printf '0%.0s' $(seq 1 $c))"; done
  for pin in "" -pinned; do
    { echo "worker_processes $N;"; [ -n "$pin" ] && echo "worker_cpu_affinity$masks;"
      cat <<'EOF'
error_log /dev/stderr warn;
events { worker_connections 8192; }
http {
  access_log off; keepalive_requests 100000000;
  upstream b { server 127.0.0.1:9200; keepalive 256; keepalive_requests 100000000; }
  server { listen 8180 backlog=4096; location / { proxy_pass http://b; proxy_http_version 1.1; proxy_set_header Connection ""; proxy_buffering on; } }
}
EOF
    } > "$W/nginx$pin.conf"
  done
  docker rm -f sgbench >/dev/null 2>&1 || true
  docker run -d --name sgbench -v "$W:/b" -v "$(cd "$(dirname "$SG_JAR")" && pwd)/$(basename "$SG_JAR"):/sg.jar:ro" --entrypoint sleep "$IMG" infinity >/dev/null
  echo "ready: proxy on CPUs $PROXY_CPUS ($N), load + backend on $LOAD_CPUS, $C connections"
}

run() {
  local k=$1 path=${2:-/} port warm pid u0 u1 f0 v0 m0 f1 v1 m1 out n us
  docker rm -f nginxb >/dev/null 2>&1 || true
  docker exec -d sgbench taskset -c "$LOAD_CPUS" /b/be 127.0.0.1:9200
  case $k in
    sg|sg-pinned)
      local pin=""; [ "$k" = sg-pinned ] && pin="-Dscaleguard.pinThreads=true"
      docker exec -d -e SCALEGUARD_IO_THREADS=$N sgbench sh -c "exec taskset -c $PROXY_CPUS java --enable-native-access=ALL-UNNAMED -Xms$SG_HEAP -Xmx$SG_HEAP -XX:+UseParallelGC -XX:ParallelGCThreads=2 $pin \
        -Duser.home=/b/home -Dport=8085 -Dsport=8445 -Dscaleguard.http3=false -Dscaleguard.rateLimit=2000000000 -Dscaleguard.analytics=false \
        -DadminUser=admin -DadminPassword=TestPass123 -Dhost.health.interval.seconds=3600 -cp /b/cls:/sg.jar LbHarness 127.0.0.1:9200 > /b/sg.log 2>&1"
      port=8080; warm=20; sleep 2; pid=$(docker exec sgbench pgrep -f LbHarness | head -1)
      for _ in $(seq 60); do docker exec sgbench /b/load "http://localhost:8080$path" 1 1 | grep -q "ok=[1-9]" && break; sleep 0.5; done
      cpu() { docker exec sgbench awk '{print ($14+$15)*10000}' /proc/$pid/stat; }      # µs (100 Hz ticks)
      st() { docker exec sgbench /b/stat.sh sg "$pid"; } ;;
    nginx|nginx-pinned)
      local conf=nginx.conf; [ "$k" = nginx-pinned ] && conf=nginx-pinned.conf
      docker run -d --name nginxb --network container:sgbench --cpuset-cpus="$PROXY_CPUS" -v "$W:/b" -v "$W/$conf:/etc/nginx/nginx.conf:ro" nginx:alpine >/dev/null
      port=8180; warm=8; sleep 2
      cpu() { docker exec nginxb awk '/^usage_usec/{print $2}' /sys/fs/cgroup/cpu.stat; }
      st() { docker exec nginxb /b/stat.sh nginx; } ;;
    *) echo "unknown proxy: $k" >&2; exit 2 ;;
  esac
  docker exec sgbench taskset -c "$LOAD_CPUS" /b/load "http://localhost:$port$path" "$C" $warm > /dev/null
  u0=$(cpu); read -r f0 v0 m0 <<< "$(st)"
  out=$(docker exec sgbench taskset -c "$LOAD_CPUS" /b/load "http://localhost:$port$path" "$C" "$DUR")
  u1=$(cpu); read -r f1 v1 m1 <<< "$(st)"
  n=$(echo "$out" | sed -E 's/.*ok=([0-9]+).*/\1/')
  us=$(awk -v a="$u0" -v b="$u1" -v n="$n" 'BEGIN{printf "%.2f", (b-a)/n}')
  printf "%-12s %-4s | %s | cpu_us/req=%s | switches/s forced=%d voluntary=%d migrations=%d\n" "$k" "$path" \
    "$(echo "$out" | sed -E 's/c=[0-9]+ +//; s/ok=[0-9]+ errors=([0-9]+) +/err=\1 /')" "$us" $(( (f1-f0)/DUR )) $(( (v1-v0)/DUR )) $(( (m1-m0)/DUR ))
  docker rm -f nginxb >/dev/null 2>&1 || true
  docker exec sgbench pkill -f LbHarness || true; docker exec sgbench pkill -f /b/be || true; sleep 2
}

case ${1:-} in
  setup) setup ;;
  run) shift; run "$@" ;;
  matrix) for _ in $(seq "${2:-3}"); do for p in / /16k; do for k in nginx nginx-pinned sg sg-pinned; do run $k $p; done; done; done ;;
  down) docker rm -f nginxb sgbench >/dev/null 2>&1 || true ;;
  *) sed -n '2,16p' "$0"; exit 1 ;;
esac
