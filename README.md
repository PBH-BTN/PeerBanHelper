# PeerBanHelper-Go

A zero-CGO, single-binary Golang migration of [PBH-BTN/PeerBanHelper](https://github.com/PBH-BTN/PeerBanHelper), designed for low-memory NAS, router, and container deployments while preserving compatibility with the PeerBanHelper Vue 3 WebUI, YAML configs, and SQLite database schema.

## Quick Start

```bash
# Build static binary (zero CGO)
CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o bin/peerbanhelper ./cmd/pbh

# Run with data directory (auto-generates config.yml, profile.yml, and SQLite DB)
./bin/peerbanhelper -data ./data

# Optional: serve an externally built PeerBanHelper Vue 3 webui/dist/
./bin/peerbanhelper -data ./data -webui ../reference-pbh/webui/dist
```

## Run Tests

```bash
go test -v -race ./...
```

## Docker Deployment

```bash
docker compose up -d --build
```

See `GOLANG-MIGRATE.md` for the full architecture, technology mapping, and completed migration roadmap.
