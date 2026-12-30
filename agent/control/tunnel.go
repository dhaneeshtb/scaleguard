package main

// The optional tunnel: for an application whose apps.json entry says "tunnel": true, and only while ScaleGuard asks
// for it, this agent keeps a few connections open to ScaleGuard. ScaleGuard sends a visitor's request down one of
// them and the agent passes it to the application's own "address". Nothing listens on this machine, and the only
// place a tunnel ever leads is the address written in apps.json here: the server names the application, never an address.

import (
	"bufio"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"sort"
	"sync/atomic"
	"time"
)

// connections kept waiting per application. shortcut: one connection carries one of ScaleGuard's backend connections
// (no multiplexing) and each new one is a signed request; share one connection if a busy application needs more.
const tunnelWaiting = 4

type buffered struct {
	net.Conn
	r *bufio.Reader
}

func (b buffered) Read(p []byte) (int, error) { return b.r.Read(p) }

// openTunnel connects to ScaleGuard and proves, with this agent's signature, which application the connection is for.
func (g *agent) openTunnel(ctx context.Context, app string) (net.Conn, error) {
	u, err := url.Parse(g.id.Server)
	if err != nil {
		return nil, err
	}
	addr := u.Host
	if u.Port() == "" {
		addr = net.JoinHostPort(u.Hostname(), map[bool]string{true: "443", false: "80"}[u.Scheme == "https"])
	}
	d := &net.Dialer{Timeout: 10 * time.Second, KeepAlive: 15 * time.Second}
	var c net.Conn
	if u.Scheme == "https" {
		cfg := g.http.Transport.(*http.Transport).TLSClientConfig.Clone() // the same trust as every other call
		cfg.NextProtos = []string{"http/1.1"}
		c, err = (&tls.Dialer{NetDialer: d, Config: cfg}).DialContext(ctx, "tcp", addr)
	} else {
		c, err = d.DialContext(ctx, "tcp", addr)
	}
	if err != nil {
		return nil, err
	}
	body := g.envelope(map[string]any{"app": app})
	c.SetDeadline(time.Now().Add(15 * time.Second))
	fmt.Fprintf(c, "POST /agentlink/tunnel?scaleguard=true HTTP/1.1\r\nHost: %s\r\nConnection: Upgrade\r\nUpgrade: sg-tunnel\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n%s", u.Host, len(body), body)
	r := bufio.NewReader(c)
	resp, err := http.ReadResponse(r, nil)
	if err == nil && resp.StatusCode != http.StatusSwitchingProtocols {
		err = fmt.Errorf("server answered %d", resp.StatusCode)
	}
	if err != nil {
		c.Close()
		return nil, err
	}
	c.SetDeadline(time.Time{})
	return buffered{c, r}, nil
}

// tunnel keeps tunnelWaiting connections ready for one application until ctx ends.
func (g *agent) tunnel(ctx context.Context, a *App) {
	waiting := make(chan struct{}, tunnelWaiting)
	var lastErr atomic.Int64
	for {
		select {
		case <-ctx.Done():
			return
		case waiting <- struct{}{}:
		}
		go func() {
			pause := func() { // never a tight loop against a server that refuses or drops
				select {
				case <-ctx.Done():
				case <-time.After(5 * time.Second):
				}
				<-waiting
			}
			c, err := g.openTunnel(ctx, a.Name)
			if err != nil {
				if now := time.Now().Unix(); now-lastErr.Swap(now) > 60 {
					log.Printf("tunnel for %s: %v (trying again)", a.Name, err)
				}
				pause()
				return
			}
			defer c.Close()
			defer context.AfterFunc(ctx, func() { c.Close() })()
			first := make([]byte, 32*1024)
			n, err := c.Read(first) // waits here until ScaleGuard has a request for the application
			if err != nil {
				pause()
				return
			}
			<-waiting // in use: the loop opens another to wait in its place
			local, err := net.DialTimeout("tcp", a.Address, 5*time.Second)
			if err != nil {
				return
			}
			defer local.Close()
			if _, err := local.Write(first[:n]); err != nil {
				return
			}
			done := make(chan struct{}, 2)
			go func() { io.Copy(local, c); done <- struct{}{} }()
			go func() { io.Copy(c, local); done <- struct{}{} }()
			<-done // either side finished: the deferred closes end the other
		}()
	}
}

// setTunnels brings the running tunnels in line with what ScaleGuard asked for in its last answer. An application
// is tunnelled only if this machine's apps.json allows it.
func (g *agent) setTunnels(ctx context.Context, names []string) {
	sort.Strings(names)
	want := map[string]bool{}
	for _, n := range names {
		if a := g.apps[n]; a != nil && a.Tunnel && a.Address != "" {
			want[n] = true
		} else if !g.refused[n] {
			g.refused[n] = true
			log.Printf("refused a tunnel to %s: apps.json here does not say \"tunnel\": true for it", n)
		}
	}
	for n, stop := range g.tunnels {
		if !want[n] {
			stop()
			delete(g.tunnels, n)
			log.Printf("tunnel for %s closed", n)
		}
	}
	for n := range want {
		if g.tunnels[n] == nil {
			c, stop := context.WithCancel(ctx)
			g.tunnels[n] = stop
			log.Printf("tunnel for %s open: requests go to %s", n, g.apps[n].Address)
			go g.tunnel(c, g.apps[n])
		}
	}
}
