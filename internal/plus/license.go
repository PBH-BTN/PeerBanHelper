package plus

import (
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	_ "embed"
	"encoding/base64"
	"encoding/csv"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"strings"
	"sync"
	"time"
)

//go:embed revoked-licenses.csv
var revokedLicensesCSV string

// OfficialPublicKeyBase64 matches Java LicenseParser.OFFICIAL_PUBLIC_KEY.
const OfficialPublicKeyBase64 = "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQCHxgRTk+Zx/pkN8rpK+Lbr1/f1meapIRDJIgBiSfFy4xdbmDF8wE9PJhdM+3peThz9dJQlt6dkeduIVp65rGS9oZdj7gO5YKtUCDir4NgGQGe1p2C41Xv6RiOXObLmF+ubAJILsimwtDyJT8IysEh9hgaZWnvRXT8JX9wB0Ti2rwIDAQAB"

type LicenseInfo struct {
	KeyID          string    `json:"keyId"`
	Type           string    `json:"type"` // LOCAL_FREE, DONATION
	Holder         string    `json:"holder"`
	Description    string    `json:"description,omitempty"`
	OrderID        string    `json:"orderId,omitempty"`
	PaymentOrderID string    `json:"paymentOrderId,omitempty"`
	Email          string    `json:"email,omitempty"`
	Activated      bool      `json:"activated"`
	Revoked        bool      `json:"revoked,omitempty"`
	ExpiresAt      time.Time `json:"expiresAt,omitempty"`
}

type Status struct {
	Activated bool          `json:"activated"`
	Licenses  []LicenseInfo `json:"licenses"`
}

type rawLicensePayload struct {
	VerifyMagic    string   `json:"verifyMagic"`
	LicenseVersion int      `json:"licenseVersion"`
	Type           string   `json:"type"`
	LicenseTo      string   `json:"licenseTo"`
	Description    string   `json:"description"`
	OrderID        string   `json:"orderId"`
	PaymentOrderID string   `json:"paymentOrderId"`
	Email          string   `json:"email"`
	ExpireAt       int64    `json:"expireAt"`
	Features       []string `json:"features"`
}

type revokedEntry struct {
	licenseToHash      string
	descriptionHash    string
	orderIDHash        string
	paymentOrderIDHash string
	emailHash          string
}

var (
	officialPubKey *rsa.PublicKey
	revokedEntries []revokedEntry
)

func init() {
	if der, err := base64.StdEncoding.DecodeString(OfficialPublicKeyBase64); err == nil {
		if pub, err := x509.ParsePKIXPublicKey(der); err == nil {
			if rsaPub, ok := pub.(*rsa.PublicKey); ok {
				officialPubKey = rsaPub
			}
		}
	}
	revokedEntries = parseRevokedCSV(revokedLicensesCSV)
}

func parseRevokedCSV(raw string) []revokedEntry {
	r := csv.NewReader(strings.NewReader(raw))
	records, err := r.ReadAll()
	if err != nil || len(records) < 2 {
		return nil
	}
	idx := map[string]int{}
	for i, h := range records[0] {
		idx[strings.TrimSpace(h)] = i
	}
	get := func(row []string, col string) string {
		if p, ok := idx[col]; ok && p < len(row) {
			return strings.TrimSpace(row[p])
		}
		return ""
	}
	var out []revokedEntry
	for _, row := range records[1:] {
		if len(row) == 0 {
			continue
		}
		out = append(out, revokedEntry{
			licenseToHash:      get(row, "license_to_hash"),
			descriptionHash:    get(row, "description_hash"),
			orderIDHash:        get(row, "order_id_hash"),
			paymentOrderIDHash: get(row, "payment_order_id_hash"),
			emailHash:          get(row, "email_hash"),
		})
	}
	return out
}

func sha256Hex(s string) string {
	if s == "" {
		return ""
	}
	sum := sha256.Sum256([]byte(s))
	return hex.EncodeToString(sum[:])
}

func isRevokedPayload(p rawLicensePayload) bool {
	lt := sha256Hex(p.LicenseTo)
	desc := sha256Hex(p.Description)
	oid := sha256Hex(p.OrderID)
	poid := sha256Hex(p.PaymentOrderID)
	em := sha256Hex(p.Email)
	match := func(actual, expected string) bool {
		if expected == "" || strings.EqualFold(expected, "NA") {
			return false
		}
		return strings.EqualFold(actual, expected)
	}
	for _, e := range revokedEntries {
		if match(lt, e.licenseToHash) ||
			match(desc, e.descriptionHash) ||
			match(oid, e.orderIDHash) ||
			match(poid, e.paymentOrderIDHash) ||
			match(em, e.emailHash) {
			return true
		}
	}
	return false
}

// decryptByPublicKey mirrors Java RSAUtils.decryptByPublicKey (128-byte blocks, PKCS#1 v1.5 type 1).
func decryptByPublicKey(ciphertext []byte, pub *rsa.PublicKey) ([]byte, error) {
	if pub == nil {
		return nil, errors.New("missing public key")
	}
	k := pub.Size()
	if k <= 11 || len(ciphertext) == 0 {
		return nil, errors.New("invalid ciphertext length")
	}
	e := big.NewInt(int64(pub.E))
	var out []byte
	for off := 0; off < len(ciphertext); off += k {
		end := off + k
		if end > len(ciphertext) {
			end = len(ciphertext)
		}
		block := ciphertext[off:end]
		c := new(big.Int).SetBytes(block)
		if c.Cmp(pub.N) >= 0 {
			return nil, errors.New("ciphertext block out of range")
		}
		m := new(big.Int).Exp(c, e, pub.N)
		em := make([]byte, k)
		m.FillBytes(em)
		// Unpad PKCS#1 v1.5 type 1: 0x00 0x01 [0xff...] 0x00 [data]
		if em[0] != 0x00 || (em[1] != 0x01 && em[1] != 0x02) {
			return nil, errors.New("invalid PKCS#1 padding header")
		}
		sep := -1
		for i := 2; i < len(em); i++ {
			if em[i] == 0x00 {
				sep = i
				break
			}
			if em[1] == 0x01 && em[i] != 0xff {
				return nil, errors.New("invalid PKCS#1 type 1 padding byte")
			}
		}
		if sep < 10 {
			return nil, errors.New("invalid PKCS#1 separator")
		}
		out = append(out, em[sep+1:]...)
	}
	return out, nil
}

// encryptByPrivateKey mirrors Java RSAUtils.encryptByPrivateKey (chunked PKCS#1 v1.5 type 1).
func encryptByPrivateKey(plaintext []byte, priv *rsa.PrivateKey) ([]byte, error) {
	if priv == nil {
		return nil, errors.New("missing private key")
	}
	k := priv.Size()
	maxChunk := k - 11
	if maxChunk <= 0 {
		return nil, errors.New("RSA key too small")
	}
	var out []byte
	for off := 0; off < len(plaintext); off += maxChunk {
		end := off + maxChunk
		if end > len(plaintext) {
			end = len(plaintext)
		}
		chunk := plaintext[off:end]
		em := make([]byte, k)
		em[0] = 0x00
		em[1] = 0x01
		padLen := k - len(chunk) - 3
		for i := 0; i < padLen; i++ {
			em[2+i] = 0xff
		}
		em[2+padLen] = 0x00
		copy(em[3+padLen:], chunk)
		m := new(big.Int).SetBytes(em)
		c := new(big.Int).Exp(m, priv.D, priv.N)
		block := make([]byte, k)
		c.FillBytes(block)
		out = append(out, block...)
	}
	return out, nil
}

// Manager handles PBH Plus local free licenses and cryptographically verified donation keys.
type Manager struct {
	mu       sync.RWMutex
	localKey *rsa.PrivateKey
	licenses []LicenseInfo
}

func NewManager(keys []string) *Manager {
	m := &Manager{}
	if priv, err := rsa.GenerateKey(rand.Reader, 1024); err == nil {
		m.localKey = priv
	}
	for _, k := range keys {
		k = strings.TrimSpace(k)
		if k == "" {
			continue
		}
		_, _ = m.AddKey(k)
	}
	return m
}

// IssueLocalSignedKey signs a PBH Plus license payload with this manager's local RSA keypair.
func (m *Manager) IssueLocalSignedKey(holder string, expiresAt time.Time) (string, error) {
	m.mu.RLock()
	priv := m.localKey
	m.mu.RUnlock()
	if priv == nil {
		return "", errors.New("local key unavailable")
	}
	if strings.TrimSpace(holder) == "" {
		holder = "Local User"
	}
	payload := rawLicensePayload{
		VerifyMagic:    "PeerBanHelper",
		LicenseVersion: 2,
		Type:           "LOCAL_FREE",
		LicenseTo:      holder,
		Description:    "Local Free License",
		ExpireAt:       expiresAt.UnixMilli(),
		Features:       []string{"basic"},
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return "", err
	}
	enc, err := encryptByPrivateKey(raw, priv)
	if err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(enc), nil
}

// ParseAndVerifyKey decodes, decrypts, validates, and checks revocation for an encrypted PBH Plus key.
func (m *Manager) ParseAndVerifyKey(key string) (LicenseInfo, error) {
	k := strings.TrimSpace(key)
	if k == "" {
		return LicenseInfo{}, errors.New("empty license key")
	}
	encrypted, err := base64.StdEncoding.DecodeString(k)
	if err != nil {
		return LicenseInfo{}, fmt.Errorf("invalid base64 license: %w", err)
	}
	var decrypted []byte
	m.mu.RLock()
	localKey := m.localKey
	m.mu.RUnlock()
	if localKey != nil {
		if plain, err := decryptByPublicKey(encrypted, &localKey.PublicKey); err == nil {
			decrypted = plain
		}
	}
	if decrypted == nil {
		plain, err := decryptByPublicKey(encrypted, officialPubKey)
		if err != nil {
			return LicenseInfo{}, fmt.Errorf("license signature verification failed: %w", err)
		}
		decrypted = plain
	}
	var payload rawLicensePayload
	if err := json.Unmarshal(decrypted, &payload); err != nil {
		return LicenseInfo{}, fmt.Errorf("invalid license JSON: %w", err)
	}
	if payload.VerifyMagic != "PeerBanHelper" {
		return LicenseInfo{}, fmt.Errorf("invalid verifyMagic: %q", payload.VerifyMagic)
	}
	if payload.LicenseVersion != 0 && payload.LicenseVersion != 1 && payload.LicenseVersion != 2 {
		return LicenseInfo{}, fmt.Errorf("unsupported licenseVersion: %d", payload.LicenseVersion)
	}
	if isRevokedPayload(payload) {
		return LicenseInfo{}, errors.New("license has been revoked")
	}
	licType := payload.Type
	if licType == "" {
		licType = "DONATION"
	}
	holder := payload.LicenseTo
	if holder == "" {
		holder = "Supporter"
	}
	var exp time.Time
	if payload.ExpireAt > 0 {
		exp = time.UnixMilli(payload.ExpireAt)
	}
	sum := sha256.Sum256([]byte(k))
	return LicenseInfo{
		KeyID:          hex.EncodeToString(sum[:8]),
		Type:           licType,
		Holder:         holder,
		Description:    payload.Description,
		OrderID:        payload.OrderID,
		PaymentOrderID: payload.PaymentOrderID,
		Email:          payload.Email,
		Activated:      exp.IsZero() || exp.After(time.Now()),
		ExpiresAt:      exp,
	}, nil
}

// ActivateLocalLicense issues a cryptographically signed local free PBH Plus license.
func (m *Manager) ActivateLocalLicense(holder string) LicenseInfo {
	if strings.TrimSpace(holder) == "" {
		holder = "Local User"
	}
	exp := time.Now().AddDate(10, 0, 0)
	if signedKey, err := m.IssueLocalSignedKey(holder, exp); err == nil {
		if lic, err := m.AddKey(signedKey); err == nil {
			return lic
		}
	}
	sum := sha256.Sum256([]byte("local:" + holder))
	lic := LicenseInfo{
		KeyID:     "local-" + hex.EncodeToString(sum[:6]),
		Type:      "LOCAL_FREE",
		Holder:    holder,
		Activated: true,
		ExpiresAt: exp,
	}
	m.mu.Lock()
	m.licenses = append(m.licenses, lic)
	m.mu.Unlock()
	return lic
}

func (m *Manager) isActivatedLocked() bool {
	now := time.Now()
	for _, l := range m.licenses {
		if l.Activated && !l.Revoked && (l.ExpiresAt.IsZero() || l.ExpiresAt.After(now)) {
			return true
		}
	}
	return false
}

func (m *Manager) IsActivated() bool {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.isActivatedLocked()
}

func (m *Manager) Status() Status {
	m.mu.RLock()
	defer m.mu.RUnlock()
	copied := make([]LicenseInfo, len(m.licenses))
	copy(copied, m.licenses)
	return Status{
		Activated: m.isActivatedLocked(),
		Licenses:  copied,
	}
}

// AddKey validates and adds an encrypted PBH Plus license key to the manager.
func (m *Manager) AddKey(key string) (LicenseInfo, error) {
	lic, err := m.ParseAndVerifyKey(key)
	if err != nil {
		return LicenseInfo{}, err
	}
	m.mu.Lock()
	m.licenses = append(m.licenses, lic)
	m.mu.Unlock()
	return lic, nil
}

// RemoveKey removes a license by keyId (or removes all keys if keyID is empty).
func (m *Manager) RemoveKey(keyID string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	if strings.TrimSpace(keyID) == "" {
		if len(m.licenses) == 0 {
			return false
		}
		m.licenses = nil
		return true
	}
	for i, l := range m.licenses {
		if l.KeyID == keyID {
			m.licenses = append(m.licenses[:i], m.licenses[i+1:]...)
			return true
		}
	}
	return false
}
