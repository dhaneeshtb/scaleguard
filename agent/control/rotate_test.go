package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func TestAKeyChangeCanBeInterruptedAnywhereWithoutLosingAccess(t *testing.T) {
	pub, priv, _ := ed25519.GenerateKey(rand.Reader)
	fail := true
	var offered []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var env struct{ Payload, Sig string }
		b, _ := io.ReadAll(r.Body)
		json.Unmarshal(b, &env)
		sig, _ := base64.StdEncoding.DecodeString(env.Sig)
		if !ed25519.Verify(pub, []byte(env.Payload), sig) {
			t.Errorf("the offer must be signed with the key ScaleGuard knows")
		}
		var p struct{ NewKey, Proof string }
		json.Unmarshal([]byte(env.Payload), &p)
		offered = append(offered, p.NewKey)
		if fail {
			w.WriteHeader(500)
			return
		}
		w.Write([]byte(`{"ok":true}`))
	}))
	defer srv.Close()
	dir := t.TempDir()
	g := &agent{id: Identity{Server: srv.URL, AgentID: "ag_1", PrivateKey: base64.StdEncoding.EncodeToString(priv)}, key: priv, http: srv.Client(), dir: dir}
	onDisk := func() Identity {
		var id Identity
		b, _ := os.ReadFile(filepath.Join(dir, "identity.json"))
		json.Unmarshal(b, &id)
		return id
	}

	if g.rotate() == nil {
		t.Fatal("ScaleGuard did not take the key, yet the change reported success")
	}
	if d := onDisk(); d.NextPrivateKey == "" || d.PrivateKey != base64.StdEncoding.EncodeToString(priv) || !g.key.Equal(priv) {
		t.Fatalf("after a refused offer the old key must still be ours, with the new one kept for the next try: %+v", d)
	}

	fail = false
	if err := g.rotate(); err != nil {
		t.Fatal(err)
	}
	if len(offered) != 2 || offered[0] != offered[1] {
		t.Fatalf("the second try must offer the same key again, not a third one: %v", offered)
	}
	d := onDisk()
	newPub, _ := base64.StdEncoding.DecodeString(offered[0])
	if d.NextPrivateKey != "" || d.PrivateKey == base64.StdEncoding.EncodeToString(priv) || !g.key.Public().(ed25519.PublicKey).Equal(ed25519.PublicKey(newPub)) {
		t.Fatalf("after the change the offered key is ours, in memory and on disk: %+v", d)
	}
	if st, _ := os.Stat(filepath.Join(dir, "identity.json")); st.Mode().Perm() != 0o600 {
		t.Fatalf("identity.json must stay private, it is %o", st.Mode().Perm())
	}
}
