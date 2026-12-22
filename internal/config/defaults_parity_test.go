package config

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
)

func TestDefaultConfigReleaseByteParityWithJava(t *testing.T) {
	dir := t.TempDir()
	mainCfg, err := LoadOrCreateMain(dir)
	if err != nil {
		t.Fatalf("LoadOrCreateMain: %v", err)
	}
	profCfg, err := LoadOrCreateProfile(dir)
	if err != nil {
		t.Fatalf("LoadOrCreateProfile: %v", err)
	}
	gotMain, err := os.ReadFile(filepath.Join(dir, "config", "config.yml"))
	if err != nil {
		t.Fatalf("read released config.yml: %v", err)
	}
	gotProf, err := os.ReadFile(filepath.Join(dir, "config", "profile.yml"))
	if err != nil {
		t.Fatalf("read released profile.yml: %v", err)
	}
	if !bytes.Equal(gotMain, DefaultConfigYAML) {
		t.Fatalf("released config.yml does not match embedded Java template byte-for-byte")
	}
	if !bytes.Equal(gotProf, DefaultProfileYAML) {
		t.Fatalf("released profile.yml does not match embedded Java template byte-for-byte")
	}
	if !bytes.Contains(gotMain, []byte("#")) || !bytes.Contains(gotProf, []byte("anti-vampire")) {
		t.Fatalf("released configs missing Java comments or preset sections")
	}
	if mainCfg.Server.HTTP == 0 || len(profCfg.Module.PeerIDBlacklist.BannedPeerID) == 0 {
		t.Fatalf("parsed defaults unexpectedly empty: port=%d peerIds=%d", mainCfg.Server.HTTP, len(profCfg.Module.PeerIDBlacklist.BannedPeerID))
	}
}
