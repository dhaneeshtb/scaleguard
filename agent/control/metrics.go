package main

// What this machine and its applications are using, sent with every check-in. Reading only: nothing here runs a
// command from apps.json, and the programs it does run are fixed system tools by their full path.

import (
	"context"
	"os"
	"os/exec"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

type usage struct {
	mu      sync.Mutex
	machine map[string]any
	apps    map[string]map[string]any

	busy, total uint64             // Linux: the last /proc/stat reading
	cpuAt       map[string]cpuMark // per application: CPU seconds used so far, and when that was read
}

type cpuMark struct {
	seconds float64
	at      time.Time
}

func tool(timeout time.Duration, name string, args ...string) string {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, name, args...)
	cmd.Env = []string{"LANG=C"}
	out, err := cmd.Output()
	if err != nil {
		return ""
	}
	return string(out)
}

// procStat reads the first line of /proc/stat: time spent working and time in all.
func procStat(text string) (busy, total uint64) {
	line, _, _ := strings.Cut(text, "\n")
	f := strings.Fields(line)
	if len(f) < 6 || f[0] != "cpu" {
		return 0, 0
	}
	for i, x := range f[1:] {
		n, _ := strconv.ParseUint(x, 10, 64)
		total += n
		if i != 3 && i != 4 { // not idle, not waiting for a disk
			busy += n
		}
	}
	return busy, total
}

// meminfo reads /proc/meminfo: memory in use (what is not available to new programs) and memory in all, in bytes.
func meminfo(text string) (used, total uint64) {
	var avail uint64
	for _, line := range strings.Split(text, "\n") {
		f := strings.Fields(line)
		if len(f) < 2 {
			continue
		}
		n, _ := strconv.ParseUint(f[1], 10, 64)
		switch f[0] {
		case "MemTotal:":
			total = n * 1024
		case "MemAvailable:":
			avail = n * 1024
		}
	}
	if avail > total {
		return 0, total
	}
	return total - avail, total
}

// vmStat reads macOS's vm_stat: memory that programs and the system hold (active, wired, compressed), in bytes.
func vmStat(text string) uint64 {
	page, pages := uint64(4096), uint64(0)
	for _, line := range strings.Split(text, "\n") {
		if i := strings.Index(line, "page size of "); i >= 0 {
			if n, err := strconv.ParseUint(strings.Fields(line[i+13:])[0], 10, 64); err == nil {
				page = n
			}
			continue
		}
		name, value, ok := strings.Cut(line, ":")
		if !ok || (name != "Pages active" && name != "Pages wired down" && name != "Pages occupied by compressor") {
			continue
		}
		n, _ := strconv.ParseUint(strings.TrimSuffix(strings.TrimSpace(value), "."), 10, 64)
		pages += n
	}
	return pages * page
}

// parseSize reads a size as docker prints it: "12.5MiB", "1.2GB", "512B".
func parseSize(s string) (uint64, bool) {
	s = strings.TrimSpace(s)
	i := strings.IndexFunc(s, func(r rune) bool { return (r < '0' || r > '9') && r != '.' })
	if i <= 0 {
		return 0, false
	}
	n, err := strconv.ParseFloat(s[:i], 64)
	mult, ok := map[string]float64{"B": 1, "kB": 1e3, "KB": 1e3, "MB": 1e6, "GB": 1e9, "TB": 1e12, "KiB": 1 << 10, "MiB": 1 << 20, "GiB": 1 << 30, "TiB": 1 << 40}[s[i:]]
	if err != nil || !ok {
		return 0, false
	}
	return uint64(n * mult), true
}

func round1(x float64) float64 { return float64(int64(x*10+0.5)) / 10 }

// readMachine fills in what could be read; a number that could not is left out, never guessed.
func (u *usage) readMachine() map[string]any {
	m := map[string]any{"cores": runtime.NumCPU()}
	switch runtime.GOOS {
	case "linux":
		if b, err := os.ReadFile("/proc/stat"); err == nil {
			busy, total := procStat(string(b))
			if u.total > 0 && total > u.total {
				m["cpu"] = round1(100 * float64(busy-u.busy) / float64(total-u.total))
			}
			u.busy, u.total = busy, total
		}
		if b, err := os.ReadFile("/proc/meminfo"); err == nil {
			if used, total := meminfo(string(b)); total > 0 {
				m["memUsed"], m["memTotal"] = used, total
			}
		}
	case "darwin":
		if out := tool(5*time.Second, "/bin/ps", "-A", "-o", "%cpu="); out != "" {
			sum := 0.0
			for _, f := range strings.Fields(out) {
				x, _ := strconv.ParseFloat(f, 64)
				sum += x
			}
			m["cpu"] = round1(min(100, sum/float64(runtime.NumCPU())))
		}
		total, _ := strconv.ParseUint(strings.TrimSpace(tool(5*time.Second, "/usr/sbin/sysctl", "-n", "hw.memsize")), 10, 64)
		if used := vmStat(tool(5*time.Second, "/usr/bin/vm_stat")); total > 0 && used > 0 {
			m["memUsed"], m["memTotal"] = min(used, total), total
		}
	}
	if used, total, ok := disk("/"); ok {
		m["diskUsed"], m["diskTotal"] = used, total
	}
	return m
}

// percent turns CPU seconds used so far into a share of one core since the last reading.
func (u *usage) percent(name string, seconds float64, now time.Time) (float64, bool) {
	last, had := u.cpuAt[name]
	u.cpuAt[name] = cpuMark{seconds, now}
	if !had || seconds < last.seconds || now.Sub(last.at) < time.Second {
		return 0, false
	}
	return round1(100 * (seconds - last.seconds) / now.Sub(last.at).Seconds()), true
}

// readApp gives one application's CPU (percent of one core) and memory (bytes), where its kind lets them be read:
// a systemd unit, a container, or any application that writes its process id to the "pidfile" named in apps.json.
func (u *usage) readApp(a *App) map[string]any {
	m := map[string]any{}
	now := time.Now()
	switch {
	case a.Systemd != "" && len(a.Status) > 0:
		for _, line := range strings.Split(tool(5*time.Second, a.Status[0], "show", a.Systemd, "-p", "MemoryCurrent", "-p", "CPUUsageNSec"), "\n") {
			k, v, _ := strings.Cut(strings.TrimSpace(line), "=")
			n, err := strconv.ParseUint(v, 10, 64)
			if err != nil || n == 1<<64-1 { // "[not set]" or "infinity": accounting is off for this unit
				continue
			}
			if k == "MemoryCurrent" {
				m["mem"] = n
			} else if p, ok := u.percent(a.Name, float64(n)/1e9, now); k == "CPUUsageNSec" && ok {
				m["cpu"] = p
			}
		}
	case a.Docker != "" && len(a.Status) > 0:
		cpu, mem, _ := strings.Cut(strings.TrimSpace(tool(10*time.Second, a.Status[0], "stats", "--no-stream", "--format", "{{.CPUPerc}};{{.MemUsage}}", a.Docker)), ";")
		if p, err := strconv.ParseFloat(strings.TrimSuffix(cpu, "%"), 64); err == nil {
			m["cpu"] = round1(p)
		}
		used, _, _ := strings.Cut(mem, " / ")
		if n, ok := parseSize(used); ok {
			m["mem"] = n
		}
	case a.Pidfile != "":
		b, err := os.ReadFile(a.Pidfile)
		pid, bad := strconv.Atoi(strings.TrimSpace(string(b)))
		if err != nil || bad != nil || pid <= 1 {
			break
		}
		if runtime.GOOS == "linux" {
			// /proc/<pid>/stat: after the name in brackets, fields 12 and 13 are user and system time in 1/100 s
			if st, err := os.ReadFile("/proc/" + strconv.Itoa(pid) + "/stat"); err == nil {
				if i := strings.LastIndex(string(st), ")"); i > 0 {
					if f := strings.Fields(string(st)[i+1:]); len(f) > 13 {
						ut, _ := strconv.ParseFloat(f[11], 64)
						st, _ := strconv.ParseFloat(f[12], 64)
						if p, ok := u.percent(a.Name, (ut+st)/100, now); ok {
							m["cpu"] = p
						}
					}
				}
			}
			if sm, err := os.ReadFile("/proc/" + strconv.Itoa(pid) + "/statm"); err == nil {
				if f := strings.Fields(string(sm)); len(f) > 1 {
					n, _ := strconv.ParseUint(f[1], 10, 64)
					m["mem"] = n * uint64(os.Getpagesize())
				}
			}
		} else if f := strings.Fields(tool(5*time.Second, "/bin/ps", "-o", "%cpu=,rss=", "-p", strconv.Itoa(pid))); len(f) == 2 {
			if p, err := strconv.ParseFloat(f[0], 64); err == nil {
				m["cpu"] = round1(p)
			}
			if kb, err := strconv.ParseUint(f[1], 10, 64); err == nil {
				m["mem"] = kb * 1024
			}
		}
	}
	return m
}

// collect reads everything every 15 seconds, away from the check-in loop: a slow tool never delays an instruction.
func (g *agent) collect(ctx context.Context) {
	u := g.usage
	for ctx.Err() == nil {
		machine, apps := u.readMachine(), map[string]map[string]any{}
		for name, a := range g.apps {
			apps[name] = u.readApp(a)
		}
		u.mu.Lock()
		u.machine, u.apps = machine, apps
		u.mu.Unlock()
		select {
		case <-ctx.Done():
		case <-time.After(15 * time.Second):
		}
	}
}
