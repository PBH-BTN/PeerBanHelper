package config

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	"gopkg.in/yaml.v3"
)

func TestDefaultsAndDurations(t *testing.T) {
	m := DefaultMainConfig()
	if m.Server.HTTP != 9898 || m.Language == "" || !m.Persist.BanList {
		t.Fatalf("unexpected DefaultMainConfig: %+v", m)
	}

	p := DefaultProfileConfig()
	if p.CheckInterval() != 5*time.Second || p.GlobalBanDuration() != 14*24*time.Hour {
		t.Fatalf("unexpected default durations: %v %v", p.CheckInterval(), p.GlobalBanDuration())
	}
	pZero := &ProfileConfig{}
	if pZero.CheckInterval() != 5*time.Second || pZero.GlobalBanDuration() != 14*24*time.Hour {
		t.Fatalf("zero fallback failed: %v %v", pZero.CheckInterval(), pZero.GlobalBanDuration())
	}
}

func TestEffectiveDownloadersAndBasicAuth(t *testing.T) {
	cfg := &MainConfig{
		Downloaders: []DownloaderSettings{
			{ID: "d1", Name: "qb1", Type: "qbittorrent", Endpoint: "http://127.0.0.1:8080"},
		},
	}
	if got := cfg.EffectiveDownloaders(); len(got) != 1 || got[0].ID != "d1" {
		t.Fatalf("expected slice downloaders, got %+v", got)
	}

	// Java map format
	javaYAML := `
client:
  uuid-1:
    type: qbittorrent
    name: my-qb
    endpoint: http://127.0.0.1:8080
    basic-auth:
      user: admin
      pass: secret
  uuid-2:
    type: transmission
    endpoint: http://127.0.0.1:9091/transmission/rpc
`
	var m MainConfig
	if err := yaml.Unmarshal([]byte(javaYAML), &m); err != nil {
		t.Fatalf("unmarshal java client map: %v", err)
	}
	eff := m.EffectiveDownloaders()
	if len(eff) != 2 {
		t.Fatalf("expected 2 downloaders, got %d", len(eff))
	}
	if eff[0].ID != "uuid-1" || eff[0].BasicAuthUser != "admin" || eff[0].BasicAuthPass != "secret" {
		t.Fatalf("unexpected eff[0]: %+v", eff[0])
	}
	if eff[1].ID != "uuid-2" || eff[1].Name != "uuid-2" {
		t.Fatalf("unexpected eff[1]: %+v", eff[1])
	}
}

func TestIPRuleSubscriptionListFormats(t *testing.T) {
	// Map format (Java profile.yml)
	mapYAML := `
rules:
  all-in-one:
    enabled: true
    name: all-in-one
    url: https://example.com/all.txt
`
	var c1 IPBlackRuleListConfig
	if err := yaml.Unmarshal([]byte(mapYAML), &c1); err != nil || len(c1.Rules) != 1 || c1.Rules[0].ID != "all-in-one" {
		t.Fatalf("map unmarshal failed: %+v err=%v", c1, err)
	}

	// Sequence format (Go/JSON)
	seqYAML := `
rules:
  - id: r1
    enabled: true
    name: Custom
    url: https://example.com/r1.txt
`
	var c2 IPBlackRuleListConfig
	if err := yaml.Unmarshal([]byte(seqYAML), &c2); err != nil || len(c2.Rules) != 1 || c2.Rules[0].ID != "r1" {
		t.Fatalf("seq unmarshal failed: %+v err=%v", c2, err)
	}

	// Empty / scalar node
	var c3 IPBlackRuleListConfig
	if err := yaml.Unmarshal([]byte("rules: null\n"), &c3); err != nil || len(c3.Rules) != 0 {
		t.Fatalf("null unmarshal failed: %+v err=%v", c3, err)
	}

	// Invalid entries
	var c4 IPBlackRuleListConfig
	if err := yaml.Unmarshal([]byte("rules:\n  - 123\n"), &c4); err == nil {
		t.Fatalf("expected error on invalid sequence item")
	}
	if err := yaml.Unmarshal([]byte("rules:\n  k: 123\n"), &c4); err == nil {
		t.Fatalf("expected error on invalid map value")
	}
}

func TestLoadOrCreateAndResolveConfigPath(t *testing.T) {
	dir := t.TempDir()

	// Fresh dir creates under config/config.yml and config/profile.yml
	m, err := LoadOrCreateMain(dir)
	if err != nil || m.Server.HTTP != 9898 {
		t.Fatalf("LoadOrCreateMain fresh failed: %v", err)
	}
	p, err := LoadOrCreateProfile(dir)
	if err != nil || p.CheckIntervalMillis != 5000 {
		t.Fatalf("LoadOrCreateProfile fresh failed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "config", "config.yml")); err != nil {
		t.Fatalf("expected config/config.yml created: %v", err)
	}

	// Reload existing
	m2, err := LoadOrCreateMain(dir)
	if err != nil || m2.Server.HTTP != 9898 {
		t.Fatalf("LoadOrCreateMain reload failed: %v", err)
	}
	p2, err := LoadOrCreateProfile(dir)
	if err != nil || p2.CheckIntervalMillis != 5000 {
		t.Fatalf("LoadOrCreateProfile reload failed: %v", err)
	}

	// Legacy flat layout fallback (<dir>/config.yml)
	flatDir := t.TempDir()
	if err := SaveYAML(filepath.Join(flatDir, "config.yml"), DefaultMainConfig()); err != nil {
		t.Fatal(err)
	}
	if got := resolveConfigPath(flatDir, "config.yml"); got != filepath.Join(flatDir, "config.yml") {
		t.Fatalf("expected flat fallback, got %s", got)
	}

	// Corrupt YAML errors
	badDir := t.TempDir()
	_ = os.MkdirAll(filepath.Join(badDir, "config"), 0o755)
	_ = os.WriteFile(filepath.Join(badDir, "config", "config.yml"), []byte(":::bad"), 0o644)
	_ = os.WriteFile(filepath.Join(badDir, "config", "profile.yml"), []byte(":::bad"), 0o644)
	if _, err := LoadOrCreateMain(badDir); err == nil {
		t.Fatalf("expected parse error for bad config.yml")
	}
	if _, err := LoadOrCreateProfile(badDir); err == nil {
		t.Fatalf("expected parse error for bad profile.yml")
	}

	// Unreadable directory error (config.yml is a directory)
	dirErr := t.TempDir()
	_ = os.MkdirAll(filepath.Join(dirErr, "config", "config.yml"), 0o755)
	_ = os.MkdirAll(filepath.Join(dirErr, "config", "profile.yml"), 0o755)
	if _, err := LoadOrCreateMain(dirErr); err == nil {
		t.Fatalf("expected read error when config.yml is a dir")
	}
	if _, err := LoadOrCreateProfile(dirErr); err == nil {
		t.Fatalf("expected read error when profile.yml is a dir")
	}
}
