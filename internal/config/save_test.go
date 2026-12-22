package config

import (
	"path/filepath"
	"testing"
)

func TestSaveMainAndProfileConfig(t *testing.T) {
	dir := t.TempDir()
	mainPath := filepath.Join(dir, "config", "config.yml")
	profPath := filepath.Join(dir, "config", "profile.yml")

	if err := SaveMainConfig("", nil); err != nil {
		t.Fatalf("empty SaveMainConfig: %v", err)
	}
	if err := SaveProfileConfig("", nil); err != nil {
		t.Fatalf("empty SaveProfileConfig: %v", err)
	}

	m := DefaultMainConfig()
	m.Server.Token = "saved-token"
	if err := SaveMainConfig(mainPath, m); err != nil {
		t.Fatalf("SaveMainConfig: %v", err)
	}
	p := DefaultProfileConfig()
	p.BanDurationMillis = 123456
	if err := SaveProfileConfig(profPath, p); err != nil {
		t.Fatalf("SaveProfileConfig: %v", err)
	}

	loadedM, err := LoadOrCreateMain(dir)
	if err != nil || loadedM.Server.Token != "saved-token" {
		t.Fatalf("reload main failed: cfg=%+v err=%v", loadedM, err)
	}
	loadedP, err := LoadOrCreateProfile(dir)
	if err != nil || loadedP.BanDurationMillis != 123456 {
		t.Fatalf("reload profile failed: cfg=%+v err=%v", loadedP, err)
	}
}

func TestSaveConfigWriteErrors(t *testing.T) {
	// Writing to a path where parent is a file must fail
	fPath := filepath.Join(t.TempDir(), "not-a-dir")
	if err := SaveMainConfig(fPath, DefaultMainConfig()); err != nil {
		t.Fatalf("setup file: %v", err)
	}
	if err := SaveMainConfig(filepath.Join(fPath, "config.yml"), DefaultMainConfig()); err == nil {
		t.Fatal("expected SaveMainConfig error when parent is a file")
	}
	if err := SaveProfileConfig(filepath.Join(fPath, "profile.yml"), DefaultProfileConfig()); err == nil {
		t.Fatal("expected SaveProfileConfig error when parent is a file")
	}
}
