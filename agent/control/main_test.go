package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func signed(priv ed25519.PrivateKey, i Instruction) Instruction {
	i.Sig = base64.StdEncoding.EncodeToString(ed25519.Sign(priv, []byte(fmt.Sprintf("%s\n%s\n%s\n%s\n%d", i.ID, i.AgentID, i.App, i.Action, i.Expires))))
	return i
}

func TestInstructionsAreAcceptedOnlyWhenGenuineCurrentAndNew(t *testing.T) {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	_, other, _ := ed25519.GenerateKey(rand.Reader)
	id := Identity{AgentID: "ag_1", ServerKey: base64.StdEncoding.EncodeToString(pub)}
	now := time.Now()
	good := Instruction{ID: "in_1", AgentID: "ag_1", App: "billing", Action: "restart", Expires: now.Add(time.Minute).UnixMilli()}
	seen := map[string]int64{}
	if err := accept(signed(priv, good), id, now, seen); err != nil {
		t.Fatalf("a genuine instruction: %v", err)
	}
	changed := signed(priv, good)
	changed.Action = "stop" // signed for restart
	cases := map[string]Instruction{
		"signed by someone else": signed(other, good),
		"changed after signing":  changed,
		"for another agent":      signed(priv, Instruction{ID: "in_2", AgentID: "ag_2", App: "billing", Action: "restart", Expires: good.Expires}),
		"expired":                signed(priv, Instruction{ID: "in_3", AgentID: "ag_1", App: "billing", Action: "restart", Expires: now.Add(-time.Second).UnixMilli()}),
		"valid far too long":     signed(priv, Instruction{ID: "in_4", AgentID: "ag_1", App: "billing", Action: "restart", Expires: now.Add(24 * time.Hour).UnixMilli()}),
		"no signature":           good,
	}
	for name, i := range cases {
		if accept(i, id, now, seen) == nil {
			t.Errorf("%s was accepted", name)
		}
	}
	seen["in_1"] = good.Expires
	if accept(signed(priv, good), id, now, seen) == nil {
		t.Error("the same instruction was accepted twice")
	}
}

func TestConfigurationRefusesWhatCouldRunSomethingElse(t *testing.T) {
	bad := []*App{
		{Name: "../x", Start: []string{"/bin/true"}},
		{Name: "a", Start: []string{"true"}}, // found through PATH
		{Name: "a", Start: []string{"sh", "-c", "true"}},
		{Name: "a", Systemd: "-rf"}, // would be read as an option
		{Name: "a", Systemd: "x; rm -rf /"},
		{Name: "a", Docker: "c", Start: []string{"/bin/true"}}, // both
		{Name: "a"}, // nothing
		{Name: "a", Start: []string{"/bin/true"}, Dir: "relative"},
	}
	for _, a := range bad {
		if expand(a) == nil {
			t.Errorf("accepted %+v", a)
		}
	}
	ok := &App{Name: "report", Start: []string{"/bin/echo", "started"}, Status: []string{"/bin/sh", "-c", "exit 3"}}
	if err := expand(ok); err != nil {
		t.Fatal(err)
	}
	if got := strings.Join(ok.offered(), ","); got != "start,status" {
		t.Errorf("offers %s", got)
	}
	if code, out := run(ok, "start"); code != 0 || out != "started" {
		t.Errorf("start: %d %q", code, out)
	}
	if code, _ := run(ok, "status"); code != 3 {
		t.Errorf("status exit %d", code)
	}
	if code, _ := run(ok, "restart"); code != 126 { // not configured
		t.Errorf("an action that is not configured ran: %d", code)
	}
}

func TestActionsAreStoppedAndTheirOutputCapped(t *testing.T) {
	slow := &App{Name: "slow", Start: []string{"/bin/sleep", "30"}, Timeout: 1}
	started := time.Now()
	if code, out := run(slow, "start"); code != 124 || time.Since(started) > 10*time.Second || !strings.Contains(out, "took longer") {
		t.Errorf("slow: %d %q after %s", code, out, time.Since(started))
	}
	loud := &App{Name: "loud", Start: []string{"/bin/sh", "-c", "yes 0123456789 | head -c 200000"}, Timeout: 10}
	if _, out := run(loud, "start"); len(out) > maxOutput {
		t.Errorf("kept %d bytes of output", len(out))
	}
	env := &App{Name: "env", Start: []string{"/usr/bin/env"}, Timeout: 10}
	os.Setenv("SECRET_OF_THE_AGENT", "x")
	if _, out := run(env, "start"); strings.Contains(out, "SECRET_OF_THE_AGENT") {
		t.Error("the agent's own environment reached the application's command")
	}
}

func TestInstructionsAreRememberedAcrossRestartsAndWrittenToTheAuditLog(t *testing.T) {
	d := t.TempDir()
	g := &agent{dir: d, seen: map[string]int64{"in_1": time.Now().Add(time.Minute).UnixMilli()}, running: map[string]bool{}}
	g.saveSeen()
	g.audit(Instruction{ID: "in_1", App: "billing", Action: "restart"}, 0, "carried out")
	again := map[string]int64{}
	b, _ := os.ReadFile(filepath.Join(d, "seen.json"))
	if json.Unmarshal(b, &again); again["in_1"] == 0 {
		t.Error("an instruction carried out before the restart was forgotten")
	}
	for _, f := range []string{"seen.json", "audit.log"} {
		st, err := os.Stat(filepath.Join(d, f))
		if err != nil || st.Mode().Perm()&0o077 != 0 {
			t.Errorf("%s: %v, mode %v", f, err, st.Mode().Perm())
		}
	}
	log, _ := os.ReadFile(filepath.Join(d, "audit.log"))
	if !strings.Contains(string(log), `"instruction":"in_1"`) || !strings.Contains(string(log), `"exit":0`) {
		t.Errorf("audit log: %s", log)
	}
	if a, b := fingerprint("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="), fingerprint("AQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="); a == b || !strings.HasPrefix(a, "sha256:") {
		t.Errorf("fingerprints %s %s", a, b)
	}
}

func TestFilesOpenToOthersAreRefused(t *testing.T) {
	d := t.TempDir()
	cfg := filepath.Join(d, "apps.json")
	os.WriteFile(cfg, []byte(`{"apps":[{"name":"a","start":["/bin/true"]}]}`), 0o666)
	os.Chmod(cfg, 0o666)
	if _, err := loadApps(cfg); err == nil {
		t.Error("a configuration anyone can change was used")
	}
	os.Chmod(cfg, 0o644)
	if _, err := loadApps(cfg); err != nil {
		t.Error(err)
	}
	os.WriteFile(cfg, []byte(`{"apps":[{"name":"a","strat":["/bin/true"]}]}`), 0o644)
	if _, err := loadApps(cfg); err == nil {
		t.Error("a misspelt key was ignored")
	}
	id := filepath.Join(d, "identity.json")
	os.WriteFile(id, []byte("{}"), 0o644)
	os.Chmod(id, 0o644)
	if private(id, true) == nil {
		t.Error("a key file others can read was accepted")
	}
	if _, err := client("http://scaleguard.example.com", ""); err == nil {
		t.Error("plain HTTP to another machine was accepted")
	}
}

func TestACommandThatLeavesSomethingRunningStillReportsItsOwnResult(t *testing.T) {
	a := App{Name: "web", Start: []string{"/bin/sh", "-c", "sleep 30 & echo started"}, Timeout: 20}
	code, out := run(&a, "start")
	if code != 0 || out != "started" {
		t.Fatalf("got %d %q", code, out)
	}
}
