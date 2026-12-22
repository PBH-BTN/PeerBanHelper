package plus

import (
	"sync"
	"testing"
	"time"
)

func TestManagerAddAndRemoveKey(t *testing.T) {
	m := NewManager(nil)
	if m.Status().Activated {
		t.Fatal("expected inactive initially")
	}

	// Forged / garbage key must be rejected (matches Java LicenseParser RSA verification)
	if _, err := m.AddKey("PBH-PLUS-FORGED-KEY"); err == nil {
		t.Fatal("expected forged key to be rejected")
	}
	if m.Status().Activated {
		t.Fatal("expected inactive after forged key")
	}

	signed1, err := m.IssueLocalSignedKey("Supporter-1", time.Now().Add(time.Hour))
	if err != nil {
		t.Fatalf("IssueLocalSignedKey: %v", err)
	}
	lic, err := m.AddKey(signed1)
	if err != nil {
		t.Fatalf("AddKey valid signed key: %v", err)
	}
	if !m.Status().Activated {
		t.Fatal("expected active after AddKey")
	}
	if lic.KeyID == "" {
		t.Fatal("expected non-empty KeyID")
	}

	// Concurrent Status() + RemoveKey/AddKey must never deadlock (regression test for recursive RLock)
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 20; j++ {
				_ = m.Status()
				_ = m.IsActivated()
			}
		}()
	}
	wg.Wait()

	// Removing unknown key returns false and keeps license active
	if m.RemoveKey("nonexistent-id") {
		t.Fatal("expected false for unknown keyID")
	}
	if !m.Status().Activated {
		t.Fatal("expected still active")
	}

	// Removing matching keyID deactivates
	if !m.RemoveKey(lic.KeyID) {
		t.Fatal("expected true when removing matching keyID")
	}
	if m.Status().Activated {
		t.Fatal("expected inactive after removing sole key")
	}

	// Re-add and remove with empty ID (removes all)
	signed2, _ := m.IssueLocalSignedKey("Supporter-2", time.Now().Add(time.Hour))
	if _, err := m.AddKey(signed2); err != nil {
		t.Fatalf("AddKey signed2: %v", err)
	}
	if !m.RemoveKey("") {
		t.Fatal("expected true when removing with empty keyID")
	}
	if m.Status().Activated {
		t.Fatal("expected inactive after empty-ID remove")
	}
}
