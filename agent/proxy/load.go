package main

import (
	"fmt"
	"math"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// sampler measures the container when it has limits of its own, and the whole machine otherwise. Linux only; elsewhere
// there is nothing to read and no report is sent.
type sampler struct {
	root        string // "/", or a copy of the files in a test
	now         func() time.Time
	cpus        int
	busy, all   float64 // of the previous measurement
	limited     bool
	hasPrevious bool
}

func newSampler(root string) *sampler {
	return &sampler{root: root, now: time.Now, cpus: runtime.NumCPU()}
}

// report returns the header's value, or "" while there is nothing to say.
func (s *sampler) report() string {
	cpu, memory := s.cpu(), s.memory()
	if cpu < 0 {
		return ""
	}
	v := fmt.Sprintf("TEXT cpu_utilization=%.3f", cpu)
	if memory >= 0 {
		v += fmt.Sprintf(", mem_utilization=%.3f", memory)
	}
	return v
}

// cpu returns the share in use since the previous call, or -1.
func (s *sampler) cpu() float64 {
	busy, all, limited := s.cpuTimes()
	db, da := busy-s.busy, all-s.all
	ok := s.hasPrevious && limited == s.limited && da > 0 && db >= 0
	s.busy, s.all, s.limited, s.hasPrevious = busy, all, limited, all >= 0
	if !ok || all < 0 {
		return -1
	}
	return math.Min(1, db/da)
}

// cpuTimes returns the CPU time used and the CPU time there was, both counting up.
func (s *sampler) cpuTimes() (busy, all float64, limited bool) {
	quota, used := -1.0, -1.0                                                               // processors allowed, seconds used
	if f := strings.Fields(s.read("sys/fs/cgroup/cpu.max")); len(f) == 2 && f[0] != "max" { // cgroup 2
		quota = number(f[0]) / number(f[1])
		used = field(s.read("sys/fs/cgroup/cpu.stat"), "usage_usec") / 1e6
	} else if q := number(s.read("sys/fs/cgroup/cpu/cpu.cfs_quota_us")); q > 0 { // cgroup 1
		quota = q / number(s.read("sys/fs/cgroup/cpu/cpu.cfs_period_us"))
		used = number(s.read("sys/fs/cgroup/cpuacct/cpuacct.usage")) / 1e9
	}
	if quota > 0 && used >= 0 && quota < float64(s.cpus) {
		return used, float64(s.now().UnixNano()) / 1e9 * quota, true
	}
	line, _, _ := strings.Cut(s.read("proc/stat"), "\n") // cpu user nice system idle iowait irq softirq steal
	f := strings.Fields(line)
	if len(f) < 9 {
		return -1, -1, false
	}
	for i, v := range f[1:9] {
		n := number(v)
		all += n
		if i != 3 && i != 4 {
			busy += n
		}
	}
	return busy, all, false
}

// memory returns the share in use, or -1. Files the system only keeps in memory while there is room don't count.
func (s *sampler) memory() float64 {
	info := s.read("proc/meminfo")
	total := field(info, "MemTotal:") * 1024
	if total <= 0 {
		return -1
	}
	for _, f := range [][3]string{
		{"sys/fs/cgroup/memory.max", "sys/fs/cgroup/memory.current", "sys/fs/cgroup/memory.stat"},
		{"sys/fs/cgroup/memory/memory.limit_in_bytes", "sys/fs/cgroup/memory/memory.usage_in_bytes", "sys/fs/cgroup/memory/memory.stat"},
	} {
		limit, used := number(s.read(f[0])), number(s.read(f[1]))
		if limit <= 0 || used < 0 || limit >= total { // "max", or cgroup 1's huge number
			continue
		}
		stat := s.read(f[2])
		cache := math.Max(field(stat, "inactive_file"), field(stat, "total_inactive_file"))
		return math.Min(1, math.Max(0, used-math.Max(0, cache))/limit)
	}
	available := field(info, "MemAvailable:") * 1024
	if available < 0 {
		return -1
	}
	return math.Max(0, 1-available/total)
}

func (s *sampler) read(name string) string {
	b, err := os.ReadFile(filepath.Join(s.root, name))
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

// number is -1 for anything that isn't one.
func number(s string) float64 {
	v, err := strconv.ParseFloat(s, 64)
	if err != nil {
		return -1
	}
	return v
}

// field finds "name value" in a file of such lines, or returns -1.
func field(text, name string) float64 {
	for _, line := range strings.Split(text, "\n") {
		if f := strings.Fields(line); len(f) >= 2 && f[0] == name {
			return number(f[1])
		}
	}
	return -1
}
