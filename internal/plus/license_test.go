package plus

import (
	"testing"
)

func TestPlusLicenseManager(t *testing.T) {
	m := NewManager([]string{"", "   ", "DONATION-KEY-1234567890"})
	if !m.IsActivated() {
		t.Fatal("expected activated with key")
	}
	st := m.Status()
	if !st.Activated || len(st.Licenses) != 1 || st.Licenses[0].Type != "DONATION" {
		t.Fatalf("unexpected status: %+v", st)
	}

	mEmpty := NewManager(nil)
	if mEmpty.IsActivated() {
		t.Fatal("expected unactivated when empty")
	}
	lic := mEmpty.ActivateLocalLicense("Alice")
	if lic.Holder != "Alice" || lic.Type != "LOCAL_FREE" || !mEmpty.IsActivated() {
		t.Fatalf("ActivateLocalLicense failed: %+v", lic)
	}
	licDefault := mEmpty.ActivateLocalLicense("")
	if licDefault.Holder == "" {
		t.Fatal("expected default holder name")
	}
}
