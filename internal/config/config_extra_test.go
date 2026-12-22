package config

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	"gopkg.in/yaml.v3"
)

func TestConfigExtraBranches(t *testing.T) {
	// ParseDurationOrDefault with Go duration string and invalid string
	if d := ParseDurationOrDefault("30s", time.Hour); d != 30*time.Second {
		t.Fatalf("expected 30s, got %v", d)
	}
	if d := ParseDurationOrDefault("invalid", 5*time.Minute); d != 5*time.Minute {
		t.Fatalf("expected fallback 5m, got %v", d)
	}

	// IPRuleSubscriptionList scalar returns empty; invalid map/seq element returns error
	var list IPRuleSubscriptionList
	_ = yaml.Unmarshal([]byte("not-a-list-or-map"), &list)
	if err := yaml.Unmarshal([]byte("a: [1, 2]"), &list); err == nil {
		t.Fatal("expected error unmarshaling bad map into IPRuleSubscriptionList")
	}

	// SaveYAML & LoadOrCreateMain/Profile error when parent is a regular file
	tmp := t.TempDir()
	regFile := filepath.Join(tmp, "file")
	_ = os.WriteFile(regFile, []byte("x"), 0o644)
	if _, err := LoadOrCreateMain(regFile); err == nil {
		t.Fatal("expected LoadOrCreateMain error when dataDir is a file")
	}
	if _, err := LoadOrCreateProfile(regFile); err == nil {
		t.Fatal("expected LoadOrCreateProfile error when dataDir is a file")
	}
	if err := SaveYAML(filepath.Join(regFile, "a.yml"), map[string]string{"a": "b"}); err == nil {
		t.Fatal("expected SaveYAML mkdir error")
	}
}
