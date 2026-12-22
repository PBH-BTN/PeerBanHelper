package storage

import (
	"path/filepath"
)

// ResolveSQLitePath resolves the SQLite database path for Java PBH v9.7.x
// (persist/peerbanhelper-nt.db) without touching legacy camelCase databases.
func ResolveSQLitePath(dataDir, configuredPath string) string {
	if configuredPath != "" {
		return configuredPath
	}
	return filepath.Join(dataDir, "persist", "peerbanhelper-nt.db")
}
