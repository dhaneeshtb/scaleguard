package main

import (
	"context"
	"strings"
	"testing"
	"time"
)

func TestReadingsAreParsedAsTheSystemPrintsThem(t *testing.T) {
	if busy, total := procStat("cpu  100 0 50 800 50 0 0 0 0 0\ncpu0 1 2 3 4\n"); busy != 150 || total != 1000 {
		t.Fatalf("procStat: %d of %d", busy, total)
	}
	if used, total := meminfo("MemTotal:       8000000 kB\nMemFree:  100 kB\nMemAvailable:   6000000 kB\n"); used != 2000000*1024 || total != 8000000*1024 {
		t.Fatalf("meminfo: %d of %d", used, total)
	}
	vm := "Mach Virtual Memory Statistics: (page size of 16384 bytes)\nPages free:  100.\nPages active:  10.\nPages wired down:  5.\nPages occupied by compressor:  1.\n"
	if got := vmStat(vm); got != 16*16384 {
		t.Fatalf("vmStat: %d", got)
	}
	for in, want := range map[string]uint64{"512B": 512, "1.5MiB": 1572864, "2GB": 2e9, "10kB": 10000} {
		if got, ok := parseSize(in); !ok || got != want {
			t.Fatalf("parseSize(%s) = %d", in, got)
		}
	}
	if _, ok := parseSize("lots"); ok {
		t.Fatal("parseSize took a word for a size")
	}
}

func TestCPUIsTheShareOfOneCoreSinceTheLastReading(t *testing.T) {
	u := &usage{cpuAt: map[string]cpuMark{}}
	t0 := time.Now()
	if _, ok := u.percent("a", 10, t0); ok {
		t.Fatal("one reading is not enough for a rate")
	}
	if p, ok := u.percent("a", 15, t0.Add(10*time.Second)); !ok || p != 50 {
		t.Fatalf("5 CPU seconds in 10 = 50%%, got %v", p)
	}
	if _, ok := u.percent("a", 1, t0.Add(20*time.Second)); ok {
		t.Fatal("a restarted application counts from zero again: no number that round")
	}
}

func TestATunnelNeedsAnAddressAndIsOffUnlessWritten(t *testing.T) {
	a := &App{Name: "x", Start: []string{"/bin/true"}, Tunnel: true}
	if expand(a) == nil {
		t.Fatal("a tunnel without an address was accepted")
	}
	g := &agent{apps: map[string]*App{"x": {Name: "x", Address: "127.0.0.1:1"}}, tunnels: map[string]context.CancelFunc{}, refused: map[string]bool{}}
	g.setTunnels(context.Background(), []string{"x", "unknown"})
	if len(g.tunnels) != 0 {
		t.Fatal("a tunnel was opened to an application whose apps.json entry does not allow it")
	}
}

func TestPortsMakeOneCopyPerPortWithThePortFilledIn(t *testing.T) {
	each, err := copies(&App{Name: "shop", Ports: []int{9001, 9002}, Start: []string{"/bin/run", "--port={port}"}, Address: "127.0.0.1:{port}", Pidfile: "/run/shop-{port}.pid"})
	if err != nil || len(each) != 2 {
		t.Fatalf("%v %v", each, err)
	}
	b := each[1]
	if b.Name != "shop.9002" || b.of != "shop" || b.Start[1] != "--port=9002" || b.Address != "127.0.0.1:9002" || b.Pidfile != "/run/shop-9002.pid" {
		t.Fatalf("%+v", b)
	}
	if expand(b) != nil {
		t.Fatal("a copy is an ordinary application")
	}
	if _, err := copies(&App{Name: "shop", Ports: []int{9001}, Start: []string{"/bin/run"}}); err == nil {
		t.Fatal("copies that would all be the same were accepted")
	}
}

func TestAnActionIsStoppedWhenScaleGuardWithdrawsIt(t *testing.T) {
	a := &App{Name: "x", Start: []string{"/bin/sleep", "30"}, Timeout: 60}
	stop, cancel := context.WithCancel(context.Background())
	go func() { time.Sleep(300 * time.Millisecond); cancel() }()
	began := time.Now()
	code, out := runUntil(stop, a, "start")
	if code != 130 || time.Since(began) > 10*time.Second || !strings.Contains(out, "cancelled") {
		t.Fatalf("exit %d after %s: %q", code, time.Since(began), out)
	}
	if code, _ := run(&App{Name: "y", Start: []string{"/usr/bin/true"}, Timeout: 5}, "start"); code != 0 {
		t.Fatalf("an action nobody stops runs as before, got %d", code)
	}
}

func TestTheServiceStartsThisAgentFromItsOwnFolderAsTheRightUser(t *testing.T) {
	s, err := serviceFor("linux", true, "/opt/sg/agent", "/home/ann/.scaleguard-agent", "/root", "ann", "0")
	if err != nil || s.path != "/etc/systemd/system/scaleguard-agent.service" || !strings.Contains(s.content, `ExecStart="/opt/sg/agent" -dir "/home/ann/.scaleguard-agent"`) ||
		!strings.Contains(s.content, "User=ann\n") || !strings.Contains(s.content, "Restart=always") || s.enable[1][1] != "enable" {
		t.Fatalf("%v %+v", err, s)
	}
	s, _ = serviceFor("linux", false, "/x/agent", "/home/bob/a b", "/home/bob", "bob", "1000")
	if s.path != "/home/bob/.config/systemd/user/scaleguard-agent.service" || strings.Contains(s.content, "User=") || s.enable[0][1] != "--user" || !strings.Contains(s.content, `-dir "/home/bob/a b"`) {
		t.Fatalf("without root it is the user's own service, with no User line: %+v", s)
	}
	s, _ = serviceFor("darwin", false, "/Users/a/agent & co", "/Users/a/.scaleguard-agent", "/Users/a", "a", "501")
	if !strings.HasSuffix(s.path, "Library/LaunchAgents/in.scaleguard.control-agent.plist") || !strings.Contains(s.content, "<string>/Users/a/agent &amp; co</string>") ||
		s.enable[0][2] != "gui/501" || s.disable[0][2] != "gui/501/in.scaleguard.control-agent" {
		t.Fatalf("%+v", s)
	}
	if _, err := serviceFor("windows", false, "a", "b", "c", "d", "1"); err == nil {
		t.Fatal("a system without support must say so, not pretend")
	}
}
