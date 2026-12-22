package config

import _ "embed"

// DefaultConfigYAML is the exact upstream Java PeerBanHelper default config.yml (preserving all comments & presets).
//
//go:embed default_config.yml
var DefaultConfigYAML []byte

// DefaultProfileYAML is the exact upstream Java PeerBanHelper default profile.yml (preserving all comments & presets).
//
//go:embed default_profile.yml
var DefaultProfileYAML []byte
