// The control agent: runs on a machine whose applications ScaleGuard may start, stop and restart. It connects out to
// ScaleGuard (nothing listens here), and only ever runs what its own configuration file names: ScaleGuard can ask for
// "restart billing", never for a command line. See docs/CONTROL_AGENT.md.
//
// It is a separate program from the load agent (agent/proxy) on purpose: the one that can start and stop applications is
// never the one that sits in their request path.
package main

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	mrand "math/rand"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

const version = "1.8"

var (
	nameRe   = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,62}$`)
	addrRe   = regexp.MustCompile(`^[A-Za-z0-9.-]{1,200}:\d{1,5}$`)
	hostRe   = regexp.MustCompile(`^[A-Za-z0-9.-]{1,200}(:\d{1,5})?$`)
	targetRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9@._:-]{0,127}$`) // a systemd unit or container: never starts with "-", so it can't be read as an option
	actions  = []string{"start", "stop", "restart", "status"}
)

// App is one application this machine lets ScaleGuard manage, as written in apps.json.
type App struct {
	Name    string   `json:"name"`
	Systemd string   `json:"systemd,omitempty"` // shorthand: a systemd unit
	Docker  string   `json:"docker,omitempty"`  // shorthand: a container
	Start   []string `json:"start,omitempty"`   // or the commands themselves, program first, no shell
	Stop    []string `json:"stop,omitempty"`
	Restart []string `json:"restart,omitempty"`
	Status  []string `json:"status,omitempty"`     // exit code 0 = running
	Address string   `json:"address,omitempty"`    // host:port where it serves, when ScaleGuard should send it requests
	Tunnel  bool     `json:"tunnel,omitempty"`     // ScaleGuard may reach address through this agent (for a machine it cannot connect to)
	HostHdr string   `json:"hostHeader,omitempty"` // with tunnel: the Host header the application wants, when not the visitor's
	Pidfile string   `json:"pidfile,omitempty"`    // where the application writes its process id: lets its CPU and memory be read
	Ports   []int    `json:"ports,omitempty"`      // several copies on this machine: one per port, {port} in the other values stands for it
	Dir     string   `json:"dir,omitempty"`
	Timeout int      `json:"timeoutSeconds,omitempty"`

	of string // a copy made from "ports": the name of the entry it came from
	mu sync.Mutex
}

// copies turns an entry with "ports" into one application per port, named name.port, with {port} filled in everywhere.
func copies(a *App) ([]*App, error) {
	if len(a.Ports) == 0 {
		return []*App{a}, nil
	}
	if !strings.Contains(strings.Join(a.Start, " ")+a.Systemd+a.Docker, "{port}") {
		return nil, fmt.Errorf("%s: with ports, {port} must appear in start (or in the systemd or docker name), or every copy would be the same", a.Name)
	}
	var out []*App
	for _, p := range a.Ports {
		if p < 1 || p > 65535 {
			return nil, fmt.Errorf("%s: %d is not a port", a.Name, p)
		}
		in := func(s string) string { return strings.ReplaceAll(s, "{port}", strconv.Itoa(p)) }
		all := func(l []string) []string {
			var o []string
			for _, x := range l {
				o = append(o, in(x))
			}
			return o
		}
		out = append(out, &App{Name: fmt.Sprintf("%s.%d", a.Name, p), of: a.Name, Systemd: in(a.Systemd), Docker: in(a.Docker), Start: all(a.Start), Stop: all(a.Stop),
			Restart: all(a.Restart), Status: all(a.Status), Address: in(a.Address), Tunnel: a.Tunnel, HostHdr: in(a.HostHdr), Pidfile: in(a.Pidfile), Dir: in(a.Dir), Timeout: a.Timeout})
	}
	return out, nil
}

func (a *App) command(action string) []string {
	switch action {
	case "start":
		return a.Start
	case "stop":
		return a.Stop
	case "restart":
		return a.Restart
	case "status":
		return a.Status
	}
	return nil
}

func (a *App) offered() []string {
	var out []string
	for _, x := range actions {
		if len(a.command(x)) > 0 {
			out = append(out, x)
		}
	}
	return out
}

// expand turns the shorthands into commands and refuses anything that could run something unintended.
func expand(a *App) error {
	if !nameRe.MatchString(a.Name) {
		return fmt.Errorf("app name %q: use letters, digits and . _ -", a.Name)
	}
	if a.Systemd != "" && a.Docker != "" {
		return fmt.Errorf("%s: give systemd or docker, not both", a.Name)
	}
	for kind, target := range map[string]string{"systemctl": a.Systemd, "docker": a.Docker} {
		if target == "" {
			continue
		}
		if !targetRe.MatchString(target) {
			return fmt.Errorf("%s: %q is not a valid name", a.Name, target)
		}
		if len(a.Start)+len(a.Stop)+len(a.Restart)+len(a.Status) > 0 {
			return fmt.Errorf("%s: give either the shorthand or the commands", a.Name)
		}
		bin, err := exec.LookPath(kind)
		if err != nil {
			return fmt.Errorf("%s: %s is not installed here", a.Name, kind)
		}
		a.Start, a.Stop, a.Restart = []string{bin, "start", target}, []string{bin, "stop", target}, []string{bin, "restart", target}
		if kind == "systemctl" {
			a.Status = []string{bin, "is-active", target}
		} else {
			a.Status = []string{bin, "inspect", "-f", "{{.State.Running}}", target}
		}
	}
	if len(a.offered()) == 0 {
		return fmt.Errorf("%s: nothing to run (give systemd, docker, or start/stop/restart/status)", a.Name)
	}
	for _, x := range actions {
		c := a.command(x)
		// the program by its full path: what runs must not depend on a PATH someone else can change
		if len(c) > 0 && !filepath.IsAbs(c[0]) {
			return fmt.Errorf("%s %s: give the program's full path, not %q", a.Name, x, c[0])
		}
	}
	if a.Address != "" && !addrRe.MatchString(a.Address) {
		return fmt.Errorf("%s: address looks like 10.0.0.5:8080", a.Name)
	}
	if a.Tunnel && a.Address == "" {
		return fmt.Errorf("%s: a tunnel needs the address the application listens on, e.g. \"address\": \"127.0.0.1:8080\"", a.Name)
	}
	if a.HostHdr != "" && !hostRe.MatchString(a.HostHdr) {
		return fmt.Errorf("%s: hostHeader looks like localhost:3000", a.Name)
	}
	if a.Pidfile != "" && !filepath.IsAbs(a.Pidfile) {
		return fmt.Errorf("%s: give pidfile as a full path", a.Name)
	}
	if a.Dir != "" && !filepath.IsAbs(a.Dir) {
		return fmt.Errorf("%s: dir must be a full path", a.Name)
	}
	if a.Timeout <= 0 || a.Timeout > 3600 {
		a.Timeout = 60
	}
	return nil
}

// private refuses a file other users of the machine could change (or, for a secret, read).
func private(path string, secret bool) error {
	st, err := os.Stat(path)
	if err != nil {
		return err
	}
	bad := os.FileMode(0o022)
	if secret {
		bad = 0o077
	}
	if runtime.GOOS != "windows" && st.Mode().Perm()&bad != 0 {
		return fmt.Errorf("%s is open to other users (mode %o); run: chmod %s %s", path, st.Mode().Perm(), map[bool]string{true: "600", false: "644"}[secret], path)
	}
	return nil
}

func loadApps(path string) (map[string]*App, error) {
	if err := private(path, false); err != nil {
		return nil, err
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var f struct {
		Apps []*App `json:"apps"`
	}
	d := json.NewDecoder(bytes.NewReader(b))
	d.DisallowUnknownFields() // a misspelt key must not silently mean "nothing"
	if err := d.Decode(&f); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	apps := map[string]*App{}
	for _, entry := range f.Apps {
		if !nameRe.MatchString(entry.Name) {
			return nil, fmt.Errorf("app name %q: use letters, digits and . _ -", entry.Name)
		}
		each, err := copies(entry)
		if err != nil {
			return nil, err
		}
		for _, a := range each {
			if err := expand(a); err != nil {
				return nil, err
			}
			if apps[a.Name] != nil {
				return nil, fmt.Errorf("app %s is listed twice", a.Name)
			}
			apps[a.Name] = a
		}
	}
	if len(apps) == 0 {
		return nil, fmt.Errorf("%s lists no apps", path)
	}
	return apps, nil
}

const maxOutput = 8000

// run carries out one configured action: the program directly (no shell), a bare environment, a time limit, capped output.
func run(a *App, action string) (int, string) {
	return runUntil(context.Background(), a, action)
}

// runUntil is run, ended early when stop is cancelled (ScaleGuard withdrew the action): exit code 130.
func runUntil(stop context.Context, a *App, action string) (int, string) {
	c := a.command(action)
	if len(c) == 0 {
		return 126, "not offered here"
	}
	ctx, cancel := context.WithTimeout(stop, time.Duration(a.Timeout)*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, c[0], c[1:]...)
	cmd.Dir = a.Dir
	cmd.Env = []string{"PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "HOME=" + os.Getenv("HOME"), "LANG=C"}
	cmd.WaitDelay = 5 * time.Second
	var out capped
	cmd.Stdout, cmd.Stderr = &out, &out
	err := cmd.Run()
	text := strings.TrimSpace(out.b.String())
	if stop.Err() != nil {
		return 130, strings.TrimSpace(text + "\n(stopped: cancelled from ScaleGuard)")
	}
	if ctx.Err() != nil {
		return 124, text + "\n(stopped: took longer than " + fmt.Sprint(a.Timeout) + " seconds)"
	}
	var ee *exec.ExitError
	if errors.As(err, &ee) {
		return ee.ExitCode(), text
	}
	// a start command that leaves the application running in the background keeps our output open: the command itself is done
	if errors.Is(err, exec.ErrWaitDelay) && cmd.ProcessState != nil {
		return cmd.ProcessState.ExitCode(), text
	}
	if err != nil {
		return 127, err.Error()
	}
	return 0, text
}

type capped struct{ b bytes.Buffer }

func (c *capped) Write(p []byte) (int, error) {
	if room := maxOutput - c.b.Len(); room > 0 {
		c.b.Write(p[:min(room, len(p))])
	}
	return len(p), nil
}

// Identity is what enrolment leaves on this machine. The private key never leaves it.
type Identity struct {
	Server     string `json:"server"`
	AgentID    string `json:"agentId"`
	PrivateKey string `json:"privateKey"`
	ServerKey  string `json:"serverKey"` // the only key instructions are accepted from
	// a key change under way: made and saved, not yet ours (see rotate.go)
	NextPrivateKey string `json:"nextPrivateKey,omitempty"`
}

// Instruction is one request from ScaleGuard: which app, which of its configured actions.
type Instruction struct {
	ID      string `json:"id"`
	AgentID string `json:"agentId"`
	App     string `json:"app"`
	Action  string `json:"action"`
	Expires int64  `json:"expires"`
	Sig     string `json:"sig"`
}

// accept says whether an instruction is genuine, meant for this agent, still valid and new.
func accept(i Instruction, id Identity, now time.Time, seen map[string]int64) error {
	key, err := base64.StdEncoding.DecodeString(id.ServerKey)
	if err != nil || len(key) != ed25519.PublicKeySize {
		return errors.New("no server key")
	}
	sig, err := base64.StdEncoding.DecodeString(i.Sig)
	if err != nil || !ed25519.Verify(key, []byte(fmt.Sprintf("%s\n%s\n%s\n%s\n%d", i.ID, i.AgentID, i.App, i.Action, i.Expires)), sig) {
		return errors.New("signature is not the server's")
	}
	if i.AgentID != id.AgentID {
		return errors.New("meant for another agent")
	}
	if i.Expires < now.UnixMilli() || i.Expires > now.Add(10*time.Minute).UnixMilli() {
		return errors.New("expired")
	}
	if _, dup := seen[i.ID]; dup {
		return errors.New("already carried out")
	}
	return nil
}

type agent struct {
	id   Identity
	key  ed25519.PrivateKey
	apps map[string]*App
	http *http.Client
	dir  string

	mu      sync.Mutex
	seen    map[string]int64 // instruction id → when it expires; kept in seen.json so a restart does not forget
	running map[string]bool  // started here, answer not sent yet: told to ScaleGuard with every poll
	status  map[string][2]string

	cancels   map[string]context.CancelFunc // actions being carried out, by instruction id
	cancelled map[string]bool               // asked to stop before they began
	usage     *usage
	tunnels   map[string]context.CancelFunc // only touched by the check-in loop
	refused   map[string]bool
}

// fingerprint is how a server key is written in the join command: "sha256:" and the hash of the key.
func fingerprint(serverKey string) string {
	raw, _ := base64.StdEncoding.DecodeString(serverKey)
	sum := sha256.Sum256(raw)
	return "sha256:" + base64.RawURLEncoding.EncodeToString(sum[:])
}

func (g *agent) saveSeen() {
	b, _ := json.Marshal(g.seen)
	if err := os.WriteFile(filepath.Join(g.dir, "seen.json"), b, 0o600); err != nil {
		log.Printf("could not remember instructions across restarts: %v", err)
	}
}

// audit keeps this machine's own record of what it was asked and what it did, whatever ScaleGuard's log says.
func (g *agent) audit(i Instruction, exit int, note string) {
	line, _ := json.Marshal(map[string]any{"time": time.Now().UTC().Format(time.RFC3339), "instruction": i.ID, "app": i.App, "action": i.Action, "exit": exit, "note": note})
	f, err := os.OpenFile(filepath.Join(g.dir, "audit.log"), os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		log.Printf("audit log: %v", err)
		return
	}
	defer f.Close()
	f.Write(append(line, '\n'))
}

func nonce() string {
	b := make([]byte, 18)
	rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

// post sends a signed message; ScaleGuard accepts it only with this agent's signature, a current time and a fresh nonce.
func (g *agent) post(path string, msg map[string]any, into any) error {
	return call(g.http, g.id.Server+path, g.envelope(msg), into)
}

func (g *agent) envelope(msg map[string]any) []byte {
	msg["agentId"], msg["ts"], msg["nonce"] = g.id.AgentID, time.Now().UnixMilli(), nonce()
	payload, _ := json.Marshal(msg)
	g.mu.Lock()
	key := g.key
	g.mu.Unlock()
	body, _ := json.Marshal(map[string]string{"payload": string(payload), "sig": base64.StdEncoding.EncodeToString(ed25519.Sign(key, payload))})
	return body
}

func call(c *http.Client, u string, body []byte, into any) error {
	r, err := c.Post(u+"?scaleguard=true", "application/json", bytes.NewReader(body))
	if err != nil {
		return err
	}
	defer r.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if r.StatusCode != 200 {
		var e struct{ Message string }
		json.Unmarshal(b, &e)
		return fmt.Errorf("server answered %d %s", r.StatusCode, e.Message)
	}
	if into != nil {
		return json.Unmarshal(b, into)
	}
	return nil
}

func (g *agent) report() []map[string]any {
	g.mu.Lock()
	defer g.mu.Unlock()
	var out []map[string]any
	for name, a := range g.apps {
		m := map[string]any{"name": name, "actions": a.offered(), "timeout": a.Timeout, "address": a.Address, "tunnel": a.Tunnel}
		if a.of != "" {
			m["of"] = a.of
		}
		if a.HostHdr != "" {
			m["hostHeader"] = a.HostHdr
		}
		g.usage.mu.Lock()
		for k, v := range g.usage.apps[name] {
			m[k] = v
		}
		g.usage.mu.Unlock()
		if s, ok := g.status[name]; ok {
			m["status"], m["running"] = s[0], s[1] == "1"
		}
		out = append(out, m)
	}
	return out
}

func (g *agent) refreshStatus() {
	for name, a := range g.apps {
		if len(a.Status) == 0 {
			continue
		}
		a.mu.Lock()
		code, out := run(a, "status")
		a.mu.Unlock()
		line, _, _ := strings.Cut(out, "\n")
		g.mu.Lock()
		g.status[name] = [2]string{line, map[bool]string{true: "1", false: "0"}[code == 0]}
		g.mu.Unlock()
	}
}

func (g *agent) carryOut(i Instruction) {
	a := g.apps[i.App]
	code, out := 126, "this machine does not offer "+i.Action+" for "+i.App
	if a != nil && len(a.command(i.Action)) > 0 {
		a.mu.Lock() // one action at a time per application
		started := time.Now()
		stop, cancel := context.WithCancel(context.Background())
		g.mu.Lock()
		g.cancels[i.ID] = cancel
		withdrawn := g.cancelled[i.ID] // asked to stop while it waited for the application's previous action
		g.mu.Unlock()
		if withdrawn {
			cancel()
		}
		code, out = runUntil(stop, a, i.Action)
		cancel()
		a.mu.Unlock()
		log.Printf("%s %s: exit %d in %s (instruction %s)", i.Action, i.App, code, time.Since(started).Round(time.Millisecond), i.ID)
		g.audit(i, code, "carried out")
	} else {
		log.Printf("refused %s %s: not in this machine's configuration (instruction %s)", i.Action, i.App, i.ID)
		g.audit(i, code, "refused: not in this machine's configuration")
	}
	defer func() {
		g.mu.Lock()
		delete(g.running, i.ID)
		delete(g.cancels, i.ID)
		delete(g.cancelled, i.ID)
		g.mu.Unlock()
	}()
	for try := 0; try < 5; try++ {
		if err := g.post("/agentlink/result", map[string]any{"id": i.ID, "exitCode": code, "output": out}, nil); err == nil {
			break
		}
		time.Sleep(2 * time.Second)
	}
	go g.refreshStatus()
}

func (g *agent) loop(ctx context.Context) {
	wait, lastStatus := 3*time.Second, time.Time{}
	for ctx.Err() == nil {
		if time.Since(lastStatus) > 15*time.Second {
			g.refreshStatus()
			lastStatus = time.Now()
		}
		var resp struct {
			Instructions []Instruction `json:"instructions"`
			Next         int           `json:"next"`
			Tunnels      []string      `json:"tunnels"`
			Rotate       bool          `json:"rotate"`
			Cancel       []string      `json:"cancel"`
		}
		if g.id.NextPrivateKey != "" { // a key change that was interrupted: finish it before anything else
			if err := g.rotate(); err != nil {
				log.Printf("key change not finished yet: %v", err)
			}
		}
		g.mu.Lock()
		started := make([]string, 0, len(g.running))
		for id := range g.running {
			started = append(started, id)
		}
		g.mu.Unlock()
		g.usage.mu.Lock()
		machine := g.usage.machine
		g.usage.mu.Unlock()
		if err := g.post("/agentlink/poll", map[string]any{"apps": g.report(), "version": version, "running": started, "metrics": machine}, &resp); err != nil {
			log.Printf("ScaleGuard not reached: %v (trying again in %s)", err, wait)
			wait = min(wait*2, time.Minute)
		} else {
			// ScaleGuard sets the pace (faster while something is running, slower when there are many agents);
			// a random fifth either way keeps agents from all asking in the same instant
			next := time.Duration(min(max(resp.Next, 500), 60_000)) * time.Millisecond
			if resp.Next == 0 {
				next = 3 * time.Second
			}
			wait = next*4/5 + time.Duration(mrand.Int63n(int64(next)*2/5+1))
			g.setTunnels(ctx, resp.Tunnels) // only on an answer: a server that can't be reached changes nothing
			if resp.Rotate {
				if err := g.rotate(); err != nil {
					log.Printf("key change not finished yet: %v", err)
				}
			}
		}
		now := time.Now()
		g.mu.Lock()
		changed := false
		for id, exp := range g.seen {
			if exp < now.Add(-time.Hour).UnixMilli() {
				delete(g.seen, id)
				changed = true
			}
		}
		for _, id := range resp.Cancel { // only what this agent was given and has not finished
			if g.running[id] {
				g.cancelled[id] = true
				if stop := g.cancels[id]; stop != nil {
					stop()
				}
			}
		}
		for _, i := range resp.Instructions {
			if err := accept(i, g.id, now, g.seen); err != nil {
				if err.Error() != "already carried out" {
					log.Printf("ignored instruction %s: %v", i.ID, err)
					g.audit(i, -1, "ignored: "+err.Error())
				}
				continue
			}
			// written down before it runs: if this agent is restarted now, the instruction is not carried out twice
			g.seen[i.ID] = i.Expires
			g.running[i.ID] = true
			changed = true
			go g.carryOut(i)
		}
		if changed {
			g.saveSeen()
		}
		g.mu.Unlock()
		select {
		case <-ctx.Done():
		case <-time.After(wait):
		}
	}
}

// client talks to ScaleGuard over HTTPS only (plain HTTP is allowed for a server on this same machine, for trying it out).
func client(server, ca string) (*http.Client, error) {
	u, err := url.Parse(server)
	if err != nil || u.Host == "" {
		return nil, fmt.Errorf("server must look like https://scaleguard.example.com")
	}
	local := u.Hostname() == "localhost" || u.Hostname() == "127.0.0.1" || u.Hostname() == "::1"
	if u.Scheme != "https" && !(u.Scheme == "http" && local) {
		return nil, fmt.Errorf("server must be https:// (signatures protect the instructions, but only TLS keeps them private)")
	}
	cfg := &tls.Config{MinVersion: tls.VersionTLS12}
	if ca != "" {
		pem, err := os.ReadFile(ca)
		if err != nil {
			return nil, err
		}
		cfg.RootCAs = x509.NewCertPool()
		if !cfg.RootCAs.AppendCertsFromPEM(pem) {
			return nil, fmt.Errorf("%s holds no certificate", ca)
		}
	}
	return &http.Client{Timeout: 25 * time.Second, Transport: &http.Transport{TLSClientConfig: cfg, Proxy: http.ProxyFromEnvironment}}, nil
}

// enrol makes this machine's key pair and registers the public half with the one-time token.
func enrol(c *http.Client, server, token, want, file string) (Identity, error) {
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return Identity{}, err
	}
	host, _ := os.Hostname()
	body, _ := json.Marshal(map[string]string{"token": token, "publicKey": base64.StdEncoding.EncodeToString(pub), "hostname": host, "os": runtime.GOOS + "/" + runtime.GOARCH, "version": version})
	var resp struct{ AgentID, ServerKey string }
	if err := call(c, server+"/agentlink/enroll", body, &resp); err != nil {
		return Identity{}, err
	}
	// the join command says which key this server must have: a look-alike server, or something in between, is not enrolled with
	if got := fingerprint(resp.ServerKey); got != want {
		return Identity{}, fmt.Errorf("this is not the ScaleGuard the key was made for (its fingerprint is %s, the command said %s). Nothing was saved", got, want)
	}
	id := Identity{Server: server, AgentID: resp.AgentID, PrivateKey: base64.StdEncoding.EncodeToString(priv), ServerKey: resp.ServerKey}
	b, _ := json.MarshalIndent(id, "", "  ")
	return id, os.WriteFile(file, b, 0o600)
}

func main() {
	home, _ := os.UserHomeDir()
	server := flag.String("server", "", "ScaleGuard's address, e.g. https://scaleguard.example.com (first start only)")
	token := flag.String("token", "", "the one-time enrolment token from the Agents page (first start only)")
	want := flag.String("fingerprint", "", "the server's key fingerprint from the Agents page, sha256:… (first start only)")
	dir := flag.String("dir", filepath.Join(home, ".scaleguard-agent"), "where this agent keeps its identity")
	config := flag.String("config", "", "the applications this machine offers (default: apps.json in -dir)")
	ca := flag.String("ca", "", "a certificate file to trust for ScaleGuard, when it uses a private certificate authority")
	check := flag.Bool("check", false, "read the configuration, print what would be offered, and stop")
	install := flag.Bool("install", false, "keep this agent running as a service of this machine (after it has enrolled), and stop")
	uninstall := flag.Bool("uninstall", false, "remove that service, and stop")
	flag.Parse()
	log.SetFlags(log.LstdFlags | log.LUTC)
	if *install || *uninstall {
		said, err := manageService(*install, *dir)
		if err != nil {
			log.Fatalf("service: %v", err)
		}
		fmt.Println(said)
		return
	}
	if *config == "" {
		*config = filepath.Join(*dir, "apps.json")
	}
	apps, err := loadApps(*config)
	if err != nil {
		log.Fatalf("configuration: %v", err)
	}
	for name, a := range apps {
		log.Printf("offers %s: %s", name, strings.Join(a.offered(), ", "))
	}
	if *check {
		return
	}
	if err := os.MkdirAll(*dir, 0o700); err != nil {
		log.Fatal(err)
	}
	file := filepath.Join(*dir, "identity.json")
	var id Identity
	if b, err := os.ReadFile(file); err == nil {
		if err := private(file, true); err != nil {
			log.Fatal(err)
		}
		if err := json.Unmarshal(b, &id); err != nil {
			log.Fatalf("%s: %v", file, err)
		}
	} else {
		if *server == "" || *token == "" || !strings.HasPrefix(*want, "sha256:") {
			log.Fatal("first start: give -server, -token and -fingerprint (copy the command from the Agents page in ScaleGuard)")
		}
		c, err := client(strings.TrimRight(*server, "/"), *ca)
		if err != nil {
			log.Fatal(err)
		}
		if id, err = enrol(c, strings.TrimRight(*server, "/"), *token, *want, file); err != nil {
			log.Fatalf("enrolment: %v", err)
		}
		log.Printf("enrolled as %s", id.AgentID)
	}
	c, err := client(id.Server, *ca)
	if err != nil {
		log.Fatal(err)
	}
	key, err := base64.StdEncoding.DecodeString(id.PrivateKey)
	if err != nil || len(key) != ed25519.PrivateKeySize {
		log.Fatalf("%s is damaged; delete it and enrol again", file)
	}
	g := &agent{id: id, key: key, apps: apps, http: c, dir: *dir, seen: map[string]int64{}, running: map[string]bool{}, status: map[string][2]string{},
		usage: &usage{cpuAt: map[string]cpuMark{}}, tunnels: map[string]context.CancelFunc{}, refused: map[string]bool{},
		cancels: map[string]context.CancelFunc{}, cancelled: map[string]bool{}}
	if b, err := os.ReadFile(filepath.Join(*dir, "seen.json")); err == nil {
		json.Unmarshal(b, &g.seen)
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	log.Printf("connected to %s as %s", id.Server, id.AgentID)
	go g.collect(ctx)
	g.loop(ctx)
}
