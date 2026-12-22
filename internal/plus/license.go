package plus

import (
	"crypto/sha256"
	"encoding/hex"
	"strings"
	"sync"
	"time"
)

type LicenseInfo struct {
	KeyID      string    `json:"keyId"`
	Type       string    `json:"type"` // LOCAL_FREE, DONATION
	Holder     string    `json:"holder"`
	Activated  bool      `json:"activated"`
	ExpiresAt  time.Time `json:"expiresAt,omitempty"`
}

type Status struct {
	Activated bool          `json:"activated"`
	Licenses  []LicenseInfo `json:"licenses"`
}

// Manager handles PBH Plus local free licenses and donation key status.
type Manager struct {
	mu       sync.RWMutex
	licenses []LicenseInfo
}

func NewManager(keys []string) *Manager {
	m := &Manager{}
	for _, k := range keys {
		k = strings.TrimSpace(k)
		if k == "" {
			continue
		}
		sum := sha256.Sum256([]byte(k))
		m.licenses = append(m.licenses, LicenseInfo{
			KeyID:     hex.EncodeToString(sum[:8]),
			Type:      "DONATION",
			Holder:    "Supporter",
			Activated: true,
		})
	}
	return m
}

// ActivateLocalLicense issues a local free PBH Plus license (matching upstream PBH policy).
func (m *Manager) ActivateLocalLicense(holder string) LicenseInfo {
	if strings.TrimSpace(holder) == "" {
		holder = "Local User"
	}
	sum := sha256.Sum256([]byte("local:" + holder))
	lic := LicenseInfo{
		KeyID:     "local-" + hex.EncodeToString(sum[:6]),
		Type:      "LOCAL_FREE",
		Holder:    holder,
		Activated: true,
		ExpiresAt: time.Now().AddDate(10, 0, 0),
	}
	m.mu.Lock()
	m.licenses = append(m.licenses, lic)
	m.mu.Unlock()
	return lic
}

func (m *Manager) IsActivated() bool {
	m.mu.RLock()
	defer m.mu.RUnlock()
	for _, l := range m.licenses {
		if l.Activated && (l.ExpiresAt.IsZero() || l.ExpiresAt.After(time.Now())) {
			return true
		}
	}
	return false
}

func (m *Manager) Status() Status {
	m.mu.RLock()
	defer m.mu.RUnlock()
	copied := make([]LicenseInfo, len(m.licenses))
	copy(copied, m.licenses)
	return Status{
		Activated: m.IsActivated(),
		Licenses:  copied,
	}
}
