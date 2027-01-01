package main

// Changing this machine's key when ScaleGuard asks for it. The order is what makes it safe to interrupt at any point:
// the new key is written down first, then offered in a message signed with the current key (which keeps working), and
// only once ScaleGuard has accepted it and it is saved as ours is anything signed with it. A crash or a lost answer
// anywhere leaves a key that ScaleGuard still accepts; the change is simply tried again.

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"log"
	"os"
	"path/filepath"
)

// saveIdentity replaces identity.json through a temporary file, so there is never half a file.
func (g *agent) saveIdentity() error {
	b, _ := json.MarshalIndent(g.id, "", "  ")
	file := filepath.Join(g.dir, "identity.json")
	if err := os.WriteFile(file+".new", b, 0o600); err != nil {
		return err
	}
	return os.Rename(file+".new", file)
}

func (g *agent) rotate() error {
	if g.id.NextPrivateKey == "" {
		_, priv, err := ed25519.GenerateKey(rand.Reader)
		if err != nil {
			return err
		}
		g.id.NextPrivateKey = base64.StdEncoding.EncodeToString(priv)
		if err := g.saveIdentity(); err != nil {
			g.id.NextPrivateKey = ""
			return err
		}
	}
	raw, err := base64.StdEncoding.DecodeString(g.id.NextPrivateKey)
	if err != nil || len(raw) != ed25519.PrivateKeySize {
		g.id.NextPrivateKey = ""
		g.saveIdentity()
		return errors.New("the new key on disk was damaged; a fresh one is made on the next try")
	}
	next := ed25519.PrivateKey(raw)
	pub := base64.StdEncoding.EncodeToString(next.Public().(ed25519.PublicKey))
	proof := ed25519.Sign(next, []byte(g.id.AgentID+"\n"+pub)) // shows we hold the key we are offering
	if err := g.post("/agentlink/rotate", map[string]any{"newKey": pub, "proof": base64.StdEncoding.EncodeToString(proof)}, nil); err != nil {
		return err
	}
	old := g.id.PrivateKey
	g.id.PrivateKey, g.id.NextPrivateKey = g.id.NextPrivateKey, ""
	if err := g.saveIdentity(); err != nil {
		g.id.PrivateKey, g.id.NextPrivateKey = old, g.id.PrivateKey
		return err
	}
	g.mu.Lock()
	g.key = next
	g.mu.Unlock()
	log.Printf("this machine's key was changed at ScaleGuard's request; the old one stops working with the next message")
	g.audit(Instruction{ID: "key", Action: "new key"}, 0, "key changed at ScaleGuard's request")
	return nil
}
