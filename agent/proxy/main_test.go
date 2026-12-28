package main

import (
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func files(t *testing.T, root string, m map[string]string) {
	for name, text := range m {
		p := filepath.Join(root, name)
		os.MkdirAll(filepath.Dir(p), 0o755)
		if err := os.WriteFile(p, []byte(text), 0o644); err != nil {
			t.Fatal(err)
		}
	}
}

const meminfo = "MemTotal: 1000 kB\nMemFree: 100 kB\nMemAvailable: 400 kB\n"

func TestLoad(t *testing.T) {
	cases := []struct {
		name          string
		before, after map[string]string
		want          string
	}{
		{"machine", map[string]string{"proc/meminfo": meminfo, "proc/stat": "cpu 10 0 10 80 0 0 0 0 0 0\ncpu0 1"},
			map[string]string{"proc/stat": "cpu 30 0 20 140 10 0 0 0 0 0\ncpu0 1"}, "TEXT cpu_utilization=0.300, mem_utilization=0.600"},
		// half a processor allowed, a quarter used, on a machine that is otherwise full
		{"container", map[string]string{"proc/meminfo": meminfo, "proc/stat": "cpu 1 0 0 0 0 0 0 0", "sys/fs/cgroup/cpu.max": "50000 100000", "sys/fs/cgroup/cpu.stat": "usage_usec 1000000\nuser_usec 5",
			"sys/fs/cgroup/memory.max": "102400", "sys/fs/cgroup/memory.current": "81920", "sys/fs/cgroup/memory.stat": "anon 5\ninactive_file 30720"},
			map[string]string{"sys/fs/cgroup/cpu.stat": "usage_usec 1250000"}, "TEXT cpu_utilization=0.500, mem_utilization=0.500"},
		{"older container", map[string]string{"proc/meminfo": meminfo, "sys/fs/cgroup/cpu/cpu.cfs_quota_us": "100000", "sys/fs/cgroup/cpu/cpu.cfs_period_us": "100000",
			"sys/fs/cgroup/cpuacct/cpuacct.usage": "0", "sys/fs/cgroup/memory/memory.limit_in_bytes": "9223372036854771712", "sys/fs/cgroup/memory/memory.usage_in_bytes": "5"},
			map[string]string{"sys/fs/cgroup/cpuacct/cpuacct.usage": "900000000"}, "TEXT cpu_utilization=0.900, mem_utilization=0.600"},
		{"no limits", map[string]string{"proc/meminfo": meminfo, "sys/fs/cgroup/cpu.max": "max 100000", "sys/fs/cgroup/memory.max": "max", "sys/fs/cgroup/memory.current": "5", "proc/stat": "cpu 0 0 0 0 0 0 0 0"},
			map[string]string{"proc/stat": "cpu 1 0 0 1 0 0 0 0"}, "TEXT cpu_utilization=0.500, mem_utilization=0.600"},
		{"nothing to read", nil, nil, ""},
	}
	for _, c := range cases {
		root, clock := t.TempDir(), time.Unix(1000, 0)
		s := &sampler{root: root, cpus: 4, now: func() time.Time { return clock }}
		files(t, root, c.before)
		if r := s.report(); r != "" {
			t.Errorf("%s: a first measurement says nothing, got %q", c.name, r)
		}
		files(t, root, c.after)
		clock = clock.Add(time.Second)
		if r := s.report(); r != c.want {
			t.Errorf("%s: got %q, want %q", c.name, r, c.want)
		}
	}
}

func TestProxy(t *testing.T) {
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/own" {
			w.Header().Set(header, "TEXT cpu=0.9")
		}
		body, _ := io.ReadAll(r.Body)
		fmt.Fprintf(w, "%s %s %s %s %s", r.Method, r.URL, r.Host, r.Header["X-Forwarded-For"], body)
	}))
	defer app.Close()
	u, _ := url.Parse(app.URL)
	front := httptest.NewServer(proxy(u, func() string { return "TEXT cpu=0.1" }))
	defer front.Close()
	for path, load := range map[string]string{"/a%2Fb?q=1;2": "TEXT cpu=0.1", "/own": "TEXT cpu=0.9"} {
		req, _ := http.NewRequest("POST", front.URL+path, http.NoBody)
		req.Host = "shop.example.com"
		req.Header.Set("X-Forwarded-For", "203.0.113.5")
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		got, _ := io.ReadAll(res.Body)
		if want := "POST " + path + " shop.example.com [203.0.113.5] "; string(got) != want {
			t.Errorf("the application must see the request unchanged: got %q, want %q", got, want)
		}
		if v := res.Header.Values(header); len(v) != 1 || v[0] != load {
			t.Errorf("%s: load %q, want %q", path, v, load)
		}
	}
	app.Close()
	if res, err := http.Get(front.URL); err != nil || res.StatusCode != 502 {
		t.Errorf("without the application: %v %v", res, err)
	}
}
