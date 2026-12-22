package lab

import "testing"

func TestLaboratoryParity(t *testing.T) {
	l := NewLaboratory("install-uuid-1", true)
	if !l.Enabled() || l.Group() < 0 || l.Group() > 4 {
		t.Fatalf("unexpected initial state: enabled=%v group=%d", l.Enabled(), l.Group())
	}
	if !l.IsActivated("sqlite_vacuum") {
		t.Fatalf("sqlite_vacuum should be active for all groups")
	}
	if l.IsActivated("unknown_exp") {
		t.Fatalf("unknown experiment should not be active")
	}
	off := false
	l.SetOverride("sqlite_vacuum", &off)
	if l.IsActivated("sqlite_vacuum") {
		t.Fatalf("override false should disable sqlite_vacuum")
	}
	recs := l.ListRecords()
	if len(recs) != 2 || recs[0].Activated {
		t.Fatalf("unexpected records: %+v", recs)
	}
	l.SetOverride("sqlite_vacuum", nil)
	if !l.IsActivated("sqlite_vacuum") {
		t.Fatalf("clearing override should restore default activation")
	}
	l.SetEnabled(false)
	if l.IsActivated("sqlite_vacuum") {
		t.Fatalf("disabled lab should return false")
	}
	if len(l.ListRecords()) != 2 {
		t.Fatalf("expected 2 records even when disabled")
	}
}
