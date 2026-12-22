package plus

import (
	"encoding/base64"
	"encoding/json"
	"testing"
	"time"
)

func TestPlusLicenseManager(t *testing.T) {
	// Invalid/unsigned keys passed to NewManager must NOT activate PBH Plus.
	m := NewManager([]string{"", "   ", "DONATION-KEY-1234567890"})
	if m.IsActivated() {
		t.Fatal("expected unactivated with invalid unsigned key")
	}

	// Valid RSA-signed key activates PBH Plus.
	signedKey, err := m.IssueLocalSignedKey("Supporter", time.Now().Add(24*time.Hour))
	if err != nil {
		t.Fatalf("IssueLocalSignedKey: %v", err)
	}
	if _, err := m.AddKey(signedKey); err != nil {
		t.Fatalf("AddKey valid key: %v", err)
	}
	st := m.Status()
	if !st.Activated || len(st.Licenses) != 1 || st.Licenses[0].Holder != "Supporter" {
		t.Fatalf("unexpected status: %+v", st)
	}

	// Verify bad verifyMagic and unsupported version are rejected.
	badMagicRaw, _ := json.Marshal(map[string]any{"verifyMagic": "WrongMagic", "licenseVersion": 2})
	badMagicEnc, _ := encryptByPrivateKey(badMagicRaw, m.localKey)
	if _, err := m.ParseAndVerifyKey(base64.StdEncoding.EncodeToString(badMagicEnc)); err == nil {
		t.Fatal("expected error for invalid verifyMagic")
	}
	badVerRaw, _ := json.Marshal(map[string]any{"verifyMagic": "PeerBanHelper", "licenseVersion": 99})
	badVerEnc, _ := encryptByPrivateKey(badVerRaw, m.localKey)
	if _, err := m.ParseAndVerifyKey(base64.StdEncoding.EncodeToString(badVerEnc)); err == nil {
		t.Fatal("expected error for unsupported licenseVersion")
	}

	// Verify bundled revocation check detects revoked CSV entries.
	if len(revokedEntries) == 0 {
		t.Fatal("expected bundled revoked-licenses.csv entries to load")
	}
	if isRevokedPayload(rawLicensePayload{LicenseTo: "non-revoked-user"}) {
		t.Fatal("non-revoked user should not match revoked list")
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
