package downloader

import (
	"testing"

	"github.com/PBH-BTN/peerbanhelper-go/internal/config"
)

func TestManagerExtraBranches(t *testing.T) {
	m := NewManager()
	m.RegisterFactory("mock", func(cfg config.DownloaderSettings) (Downloader, error) {
		return &stubDL{id: cfg.ID, name: cfg.Name}, nil
	})

	// Empty ID defaults to Name
	if err := m.Add(config.DownloaderSettings{Name: "by-name", Type: "mock"}); err != nil {
		t.Fatal(err)
	}
	if _, ok := m.Get("by-name"); !ok {
		t.Fatal("expected downloader registered under Name when ID is empty")
	}

	// Reloading LoadFromConfig closes old downloaders
	if err := m.LoadFromConfig([]config.DownloaderSettings{
		{ID: "d1", Name: "D1", Type: "mock"},
	}); err != nil {
		t.Fatal(err)
	}

	// UpdateStatus on unknown ID is a no-op; ERROR -> HEALTHY sets NeedsFullSync
	m.UpdateStatus("non-existent", "HEALTHY", "", 0, 0, false)
	m.UpdateStatus("d1", "ERROR", "down", 0, 0, false)
	m.UpdateStatus("d1", "HEALTHY", "", 1, 2, false)
	if !m.ConsumeNeedsFullSync("d1") {
		t.Fatal("expected NeedsFullSync=true after ERROR -> HEALTHY transition")
	}
	if m.ConsumeNeedsFullSync("non-existent") {
		t.Fatal("expected false for unknown downloader")
	}
}
