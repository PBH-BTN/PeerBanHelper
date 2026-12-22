package plus

import "testing"

func TestManagerAddAndRemoveKey(t *testing.T) {
	m := NewManager(nil)
	if m.Status().Activated {
		t.Fatal("expected inactive initially")
	}

	lic := m.AddKey("PBH-PLUS-TEST-KEY-001")
	if !m.Status().Activated {
		t.Fatal("expected active after AddKey")
	}
	if lic.KeyID == "" {
		t.Fatal("expected non-empty KeyID")
	}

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

	// Re-add and remove with empty ID (removes last/all)
	m.AddKey("PBH-PLUS-TEST-KEY-002")
	if !m.RemoveKey("") {
		t.Fatal("expected true when removing with empty keyID")
	}
	if m.Status().Activated {
		t.Fatal("expected inactive after empty-ID remove")
	}
}
