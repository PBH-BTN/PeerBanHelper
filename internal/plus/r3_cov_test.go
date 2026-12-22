package plus

import (
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"math/big"
	"testing"
	"time"
)

func TestPlusCryptoAndValidationEdgeCases(t *testing.T) {
	m := NewManager(nil)

	// Empty & bad base64
	if _, err := m.ParseAndVerifyKey("   "); err == nil {
		t.Fatal("expected error for empty key")
	}
	if _, err := m.ParseAndVerifyKey("!!!not-base64!!!"); err == nil {
		t.Fatal("expected error for invalid base64")
	}

	// Nil key / invalid length errors in crypto helpers
	if _, err := decryptByPublicKey([]byte("abc"), nil); err == nil {
		t.Fatal("expected error for nil pubkey")
	}
	if _, err := decryptByPublicKey(nil, &m.localKey.PublicKey); err == nil {
		t.Fatal("expected error for empty ciphertext")
	}
	if _, err := encryptByPrivateKey([]byte("abc"), nil); err == nil {
		t.Fatal("expected error for nil privkey")
	}
	tinyKey := &rsa.PrivateKey{PublicKey: rsa.PublicKey{N: big.NewInt(15), E: 3}, D: big.NewInt(3)}
	if _, err := encryptByPrivateKey([]byte("abc"), tinyKey); err == nil {
		t.Fatal("expected error for tiny RSA key")
	}
	if _, err := decryptByPublicKey([]byte{0xff, 0xff}, &tinyKey.PublicKey); err == nil {
		t.Fatal("expected error for tiny pubkey")
	}

	// Non-JSON decrypted payload
	nonJSON, _ := encryptByPrivateKey([]byte("not-json-at-all"), m.localKey)
	if _, err := m.ParseAndVerifyKey(base64.StdEncoding.EncodeToString(nonJSON)); err == nil {
		t.Fatal("expected error for non-JSON payload")
	}

	// Revoked license check (inject test revoked entry temporarily)
	origRevoked := revokedEntries
	revokedEntries = append(revokedEntries, revokedEntry{
		emailHash: sha256Hex("revoked@example.com"),
	})
	defer func() { revokedEntries = origRevoked }()

	revPayload, _ := json.Marshal(rawLicensePayload{
		VerifyMagic:    "PeerBanHelper",
		LicenseVersion: 2,
		LicenseTo:      "BadUser",
		Email:          "revoked@example.com",
	})
	revEnc, _ := encryptByPrivateKey(revPayload, m.localKey)
	if _, err := m.ParseAndVerifyKey(base64.StdEncoding.EncodeToString(revEnc)); err == nil {
		t.Fatal("expected revoked license to be rejected")
	}

	// Default type & holder + expired license
	expPayload, _ := json.Marshal(rawLicensePayload{
		VerifyMagic:    "PeerBanHelper",
		LicenseVersion: 1,
		ExpireAt:       time.Now().Add(-time.Hour).UnixMilli(),
	})
	expEnc, _ := encryptByPrivateKey(expPayload, m.localKey)
	info, err := m.ParseAndVerifyKey(base64.StdEncoding.EncodeToString(expEnc))
	if err != nil {
		t.Fatalf("expected expired key to parse, got err: %v", err)
	}
	if info.Activated || info.Type != "DONATION" || info.Holder != "Supporter" {
		t.Fatalf("unexpected expired license info: %+v", info)
	}

	// parseRevokedCSV edge cases
	if entries := parseRevokedCSV("only-header\n"); len(entries) != 0 {
		t.Fatalf("expected 0 entries, got %d", len(entries))
	}

	// Manager with nil localKey falls back gracefully in IssueLocalSignedKey and ActivateLocalLicense
	mNoKey := &Manager{}
	if _, err := mNoKey.IssueLocalSignedKey("Bob", time.Now().Add(time.Hour)); err == nil {
		t.Fatal("expected error when localKey is nil")
	}
	lic := mNoKey.ActivateLocalLicense("Bob")
	if !lic.Activated || lic.Holder != "Bob" {
		t.Fatalf("unexpected fallback local license: %+v", lic)
	}
}

func TestDecryptByPublicKeyPaddingErrors(t *testing.T) {
	m := NewManager(nil)
	// Block >= N
	huge := make([]byte, m.localKey.PublicKey.Size())
	for i := range huge {
		huge[i] = 0xff
	}
	if _, err := decryptByPublicKey(huge, &m.localKey.PublicKey); err == nil {
		t.Fatal("expected out-of-range ciphertext error")
	}
	// Valid modexp but bad padding header (0x00 0x00 ...)
	zeros := make([]byte, m.localKey.PublicKey.Size())
	if _, err := decryptByPublicKey(zeros, &m.localKey.PublicKey); err == nil {
		t.Fatal("expected invalid padding header error")
	}
}
