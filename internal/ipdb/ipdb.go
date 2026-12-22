package ipdb

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"sync"
	"time"

	"github.com/oschwald/maxminddb-golang"
)

// GeoInfo contains resolved geographic and ASN metadata for an IP address.
type GeoInfo struct {
	CountryISO string `json:"countryIso,omitempty"`
	Country    string `json:"country,omitempty"`
	Province   string `json:"province,omitempty"`
	City       string `json:"city,omitempty"`
	ASN        uint   `json:"asn,omitempty"`
	ASOrg      string `json:"asOrg,omitempty"`
	ISP        string `json:"isp,omitempty"`
	NetType    string `json:"netType,omitempty"`
}

// Manager manages GeoIP2 City, ASN, and GeoCN MMDB readers with thread-safe hot-reloading.
type Manager struct {
	mu      sync.RWMutex
	cityDB  *maxminddb.Reader
	asnDB   *maxminddb.Reader
	geoCN   *GeoCN
	dataDir string
}

// LoadGeoCN opens and attaches an optional GeoCN.mmdb reader to the manager.
func (m *Manager) LoadGeoCN(path string) error {
	if path == "" {
		return nil
	}
	g, err := OpenGeoCN(path)
	if err != nil {
		return err
	}
	m.mu.Lock()
	if m.geoCN != nil {
		_ = m.geoCN.Close()
	}
	m.geoCN = g
	m.mu.Unlock()
	return nil
}

func NewManager(dataDir string) *Manager {
	return &Manager{dataDir: dataDir}
}

func (m *Manager) Load(cityPath, asnPath string) error {
	m.mu.Lock()
	defer m.mu.Unlock()

	if cityPath != "" {
		if r, err := maxminddb.Open(cityPath); err == nil {
			if m.cityDB != nil {
				_ = m.cityDB.Close()
			}
			m.cityDB = r
		}
	}
	if asnPath != "" {
		if r, err := maxminddb.Open(asnPath); err == nil {
			if m.asnDB != nil {
				_ = m.asnDB.Close()
			}
			m.asnDB = r
		}
	}
	return nil
}

func (m *Manager) Lookup(addr netip.Addr) *GeoInfo {
	if !addr.IsValid() {
		return nil
	}
	m.mu.RLock()
	cityDB := m.cityDB
	asnDB := m.asnDB
	geoCN := m.geoCN
	m.mu.RUnlock()

	if cityDB == nil && asnDB == nil && geoCN == nil {
		return nil
	}
	ip := addr.Unmap().AsSlice()
	info := &GeoInfo{}
	found := false

	if cityDB != nil {
		var rec struct {
			Country struct {
				ISOCode string            `maxminddb:"iso_code"`
				Names   map[string]string `maxminddb:"names"`
			} `maxminddb:"country"`
			City struct {
				Names map[string]string `maxminddb:"names"`
			} `maxminddb:"city"`
		}
		if err := cityDB.Lookup(ip, &rec); err == nil && rec.Country.ISOCode != "" {
			info.CountryISO = rec.Country.ISOCode
			info.Country = rec.Country.Names["en"]
			info.City = rec.City.Names["en"]
			found = true
		}
	}

	if asnDB != nil {
		var rec struct {
			ASN uint   `maxminddb:"autonomous_system_number"`
			Org string `maxminddb:"autonomous_system_organization"`
		}
		if err := asnDB.Lookup(ip, &rec); err == nil && rec.ASN != 0 {
			info.ASN = rec.ASN
			info.ASOrg = rec.Org
			found = true
		}
	}

	if geoCN != nil {
		if cn, ok := geoCN.Lookup(addr); ok {
			if cn.Province != "" {
				info.Province = cn.Province
			}
			if cn.City != "" && info.City == "" {
				info.City = cn.City
			}
			if cn.ISP != "" {
				info.ISP = cn.ISP
			}
			if cn.Net != "" {
				info.NetType = cn.Net
			}
			found = true
		}
	}
	if !found {
		return nil
	}
	return info
}

// DownloadFile atomically downloads an MMDB database file via a temporary file.
func (m *Manager) DownloadFile(ctx context.Context, url, destName string) (string, error) {
	if err := os.MkdirAll(m.dataDir, 0o755); err != nil {
		return "", err
	}
	dest := filepath.Join(m.dataDir, destName)
	tmp := dest + ".tmp"

	client := &http.Client{Timeout: 2 * time.Minute}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return "", err
	}
	req.Header.Set("User-Agent", "PeerBanHelper-Go/9.7.0")
	resp, err := client.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", fmt.Errorf("download %s: status %d", destName, resp.StatusCode)
	}

	f, err := os.Create(tmp)
	if err != nil {
		return "", err
	}
	if _, err := io.Copy(f, resp.Body); err != nil {
		_ = f.Close()
		_ = os.Remove(tmp)
		return "", err
	}
	if err := f.Close(); err != nil {
		_ = os.Remove(tmp)
		return "", err
	}
	if err := os.Rename(tmp, dest); err != nil {
		_ = os.Remove(tmp)
		return "", err
	}
	return dest, nil
}

func (m *Manager) Close() {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.cityDB != nil {
		_ = m.cityDB.Close()
		m.cityDB = nil
	}
	if m.asnDB != nil {
		_ = m.asnDB.Close()
		m.asnDB = nil
	}
	if m.geoCN != nil {
		_ = m.geoCN.Close()
		m.geoCN = nil
	}
}
