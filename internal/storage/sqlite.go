package storage

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/netip"
	"os"
	"path/filepath"
	"time"

	_ "modernc.org/sqlite"

	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

// Store manages persistence backed by SQLite (WAL mode, zero CGO) using
// PeerBanHelper v9.7.x snake_case schemas, with automatic zero-downtime upgrade
type Store struct {
	db *sql.DB
}

const initialSQLiteSchema = `
CREATE TABLE IF NOT EXISTS alert (
    id         INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    create_at  INTEGER NOT NULL,
    read_at    INTEGER NULL,
    level      TEXT NOT NULL,
    identifier TEXT NOT NULL,
    title      TEXT NOT NULL,
    content    TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS banlist (
    address  TEXT NOT NULL PRIMARY KEY,
    metadata TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS torrents (
    id              INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    info_hash       TEXT NOT NULL,
    name            TEXT NOT NULL,
    size            INTEGER NOT NULL,
    private_torrent INTEGER NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_torrents_info_hash ON torrents (info_hash);

CREATE TABLE IF NOT EXISTS history (
    id                  INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    ban_at              INTEGER NOT NULL,
    unban_at            INTEGER NOT NULL,
    ip                  TEXT NOT NULL,
    port                INTEGER NOT NULL,
    peer_id             TEXT NULL,
    peer_client_name    TEXT NULL,
    peer_uploaded       INTEGER NULL,
    peer_downloaded     INTEGER NULL,
    peer_progress       REAL NOT NULL,
    downloader_progress REAL NOT NULL,
    torrent_id          INTEGER NOT NULL,
    module_name         TEXT NOT NULL,
    rule_name           TEXT NOT NULL,
    description         TEXT NOT NULL,
    flags               TEXT NULL,
    downloader          TEXT NOT NULL,
    structured_data     TEXT NULL,
    peer_geoip          TEXT NULL
);
CREATE INDEX IF NOT EXISTS idx_history_view ON history (ban_at);
CREATE INDEX IF NOT EXISTS idx_history_ip ON history (ip);
CREATE INDEX IF NOT EXISTS idx_history_downloader ON history (downloader);

CREATE TABLE IF NOT EXISTS metadata (
    k TEXT NOT NULL PRIMARY KEY,
    v TEXT NULL
);

CREATE TABLE IF NOT EXISTS pcb_address (
    id                               INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    ip                               TEXT NOT NULL,
    port                             INTEGER NOT NULL,
    torrent_id                       TEXT NOT NULL,
    last_report_progress             REAL NOT NULL,
    last_report_uploaded             INTEGER NULL,
    tracking_uploaded_increase_total INTEGER NULL,
    rewind_counter                   INTEGER NOT NULL,
    progress_difference_counter      INTEGER NOT NULL,
    first_time_seen                  INTEGER NOT NULL,
    last_time_seen                   INTEGER NOT NULL,
    downloader                       TEXT NOT NULL,
    ban_delay_window_end_at          INTEGER NOT NULL,
    fast_pcb_test_execute_at         INTEGER NOT NULL,
    last_torrent_completed_size      INTEGER NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_pcb_address_unique ON pcb_address (ip, port, torrent_id, downloader);

CREATE TABLE IF NOT EXISTS rule_sub_info (
    rule_id     TEXT NOT NULL PRIMARY KEY,
    enabled     INTEGER NOT NULL,
    rule_name   TEXT NOT NULL,
    sub_url     TEXT NOT NULL,
    last_update INTEGER NULL,
    ent_count   INTEGER NULL
);

CREATE TABLE IF NOT EXISTS rule_sub_log (
    id          INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    rule_id     TEXT NOT NULL,
    update_time INTEGER NOT NULL,
    count       INTEGER NOT NULL,
    update_type TEXT NOT NULL
);
`

func OpenSQLite(dbPath string) (*Store, error) {
	if dbPath != ":memory:" {
		if err := os.MkdirAll(filepath.Dir(dbPath), 0o755); err != nil {
			return nil, fmt.Errorf("mkdir db dir: %w", err)
		}
	}
	dsn := dbPath
	if dbPath != ":memory:" {
		dsn = fmt.Sprintf("file:%s?_pragma=journal_mode(WAL)&_pragma=busy_timeout(5000)&_pragma=synchronous(NORMAL)", dbPath)
	}
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)

	s := &Store{db: db}
	if err := s.migrate(context.Background()); err != nil {
		_ = db.Close()
		return nil, err
	}
	return s, nil
}

func (s *Store) Close() error {
	return s.db.Close()
}

func (s *Store) migrate(ctx context.Context) error {
	var flywayTable string
	err := s.db.QueryRowContext(ctx,
		`SELECT name FROM sqlite_master WHERE type='table' AND name='flyway_schema_history'`,
	).Scan(&flywayTable)
	hasFlyway := err == nil && flywayTable == "flyway_schema_history"

	if _, err := s.db.ExecContext(ctx, initialSQLiteSchema); err != nil {
		return fmt.Errorf("apply sqlite schema: %w", err)
	}
	if err := s.EnsureMonitoringSchema(ctx); err != nil {
		return fmt.Errorf("apply monitoring schema: %w", err)
	}
	if err := s.EnsureExtendedSchema(ctx); err != nil {
		return fmt.Errorf("apply extended schema: %w", err)
	}
	if hasFlyway {
		_, _ = s.db.ExecContext(ctx,
			`INSERT OR REPLACE INTO metadata(k, v) VALUES('go_migration_flyway_adopted', ?)`,
			time.Now().UTC().Format(time.RFC3339),
		)
	}
	return nil
}

func (s *Store) SaveBanList(ctx context.Context, bans map[netip.Prefix]domain.BanMetadata) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback() }()

	if _, err := tx.ExecContext(ctx, `DELETE FROM banlist`); err != nil {
		return err
	}
	stmt, err := tx.PrepareContext(ctx, `INSERT INTO banlist(address, metadata) VALUES(?, ?)`)
	if err != nil {
		return err
	}
	defer stmt.Close()

	for prefix, meta := range bans {
		raw, err := json.Marshal(meta)
		if err != nil {
			return err
		}
		addrKey := prefix.String()
		if prefix.IsSingleIP() {
			addrKey = prefix.Addr().String()
		}
		if _, err := stmt.ExecContext(ctx, addrKey, string(raw)); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func (s *Store) LoadBanList(ctx context.Context, now time.Time) (map[netip.Prefix]domain.BanMetadata, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT address, metadata FROM banlist`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	result := make(map[netip.Prefix]domain.BanMetadata)
	for rows.Next() {
		var addrStr, metaStr string
		if err := rows.Scan(&addrStr, &metaStr); err != nil {
			return nil, err
		}
		prefix, err := parsePrefixOrAddr(addrStr)
		if err != nil {
			continue
		}
		var meta domain.BanMetadata
		if err := json.Unmarshal([]byte(metaStr), &meta); err != nil {
			continue
		}
		if !meta.UnbanAt.IsZero() && meta.UnbanAt.Time().Before(now) {
			continue
		}
		result[prefix] = meta
	}
	return result, rows.Err()
}

func parsePrefixOrAddr(s string) (netip.Prefix, error) {
	if p, err := netip.ParsePrefix(s); err == nil {
		return p.Masked(), nil
	}
	a, err := netip.ParseAddr(s)
	if err != nil {
		return netip.Prefix{}, err
	}
	a = a.Unmap()
	return netip.PrefixFrom(a, a.BitLen()), nil
}

func (s *Store) RecordBanHistory(ctx context.Context, meta domain.BanMetadata) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback() }()

	var torrentID int64
	err = tx.QueryRowContext(ctx, `SELECT id FROM torrents WHERE info_hash = ?`, meta.Torrent.Hash).Scan(&torrentID)
	if err == sql.ErrNoRows {
		priv := 0
		if meta.Torrent.Private {
			priv = 1
		}
		res, err := tx.ExecContext(ctx,
			`INSERT INTO torrents(info_hash, name, size, private_torrent) VALUES(?, ?, ?, ?)`,
			meta.Torrent.Hash, meta.Torrent.Name, meta.Torrent.Size, priv,
		)
		if err != nil {
			return err
		}
		torrentID, err = res.LastInsertId()
		if err != nil {
			return err
		}
	} else if err != nil {
		return err
	}

	var structuredJSON *string
	if len(meta.StructuredData) > 0 {
		b, err := json.Marshal(meta.StructuredData)
		if err == nil {
			str := string(b)
			structuredJSON = &str
		}
	}

	_, err = tx.ExecContext(ctx, `
		INSERT INTO history(
			ban_at, unban_at, ip, port, peer_id, peer_client_name,
			peer_uploaded, peer_downloaded, peer_progress, downloader_progress,
			torrent_id, module_name, rule_name, description, flags, downloader, structured_data
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
		meta.BanAt.Time().UnixMilli(),
		meta.UnbanAt.Time().UnixMilli(),
		meta.Peer.EffectiveIP(),
		meta.Peer.EffectivePort(),
		meta.Peer.PeerID,
		meta.Peer.ClientName,
		meta.Peer.Uploaded,
		meta.Peer.Downloaded,
		meta.Peer.Progress,
		meta.Torrent.Progress,
		torrentID,
		meta.Context,
		meta.RuleName.String(),
		meta.Description.String(),
		meta.Peer.Flags,
		meta.Downloader.ID,
		structuredJSON,
	)
	if err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Store) QueryBanLogs(ctx context.Context, page, pageSize int) ([]domain.BanLogEntry, int64, error) {
	if page < 1 {
		page = 1
	}
	if pageSize <= 0 || pageSize > 500 {
		pageSize = 20
	}
	var total int64
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM history`).Scan(&total); err != nil {
		return nil, 0, err
	}

	offset := (page - 1) * pageSize
	rows, err := s.db.QueryContext(ctx, `
		SELECT h.ban_at, h.unban_at, h.ip, h.port,
		       COALESCE(h.peer_id, ''), COALESCE(h.peer_client_name, ''),
		       COALESCE(h.peer_uploaded, 0), COALESCE(h.peer_downloaded, 0),
		       h.peer_progress, h.downloader_progress,
		       COALESCE(t.info_hash, ''), COALESCE(t.name, ''), COALESCE(t.size, 0),
		       h.module_name, h.rule_name, h.description, COALESCE(h.flags, ''), h.downloader
		FROM history h
		LEFT JOIN torrents t ON h.torrent_id = t.id
		ORDER BY h.ban_at DESC
		LIMIT ? OFFSET ?`, pageSize, offset)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()

	entries := make([]domain.BanLogEntry, 0)
	for rows.Next() {
		var e domain.BanLogEntry
		var dlID string
		if err := rows.Scan(
			&e.BanAt, &e.UnbanAt, &e.IP, &e.Port,
			&e.PeerID, &e.PeerClientName,
			&e.PeerUploaded, &e.PeerDownloaded,
			&e.PeerProgress, &e.DownloaderProgress,
			&e.TorrentInfoHash, &e.TorrentName, &e.TorrentSize,
			&e.ModuleName, &e.RuleName, &e.Description, &e.Flags, &dlID,
		); err != nil {
			return nil, 0, err
		}
		e.Downloader = domain.DownloaderRef{ID: dlID, Name: dlID}
		entries = append(entries, e)
	}
	return entries, total, rows.Err()
}

func (s *Store) TotalBanHistoryCount(ctx context.Context) (int64, error) {
	var total int64
	err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM history`).Scan(&total)
	return total, err
}
