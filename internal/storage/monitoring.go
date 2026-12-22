package storage

import (
	"context"
	"time"
)

const monitoringSQLiteSchema = `
CREATE TABLE IF NOT EXISTS traffic_journal_v3 (
    id                                   INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    timestamp                            INTEGER NOT NULL,
    downloader                           TEXT NOT NULL,
    data_overall_uploaded_at_start       INTEGER NOT NULL,
    data_overall_uploaded                INTEGER NOT NULL,
    data_overall_downloaded_at_start     INTEGER NOT NULL,
    data_overall_downloaded              INTEGER NOT NULL,
    protocol_overall_uploaded_at_start   INTEGER NOT NULL,
    protocol_overall_uploaded            INTEGER NOT NULL,
    protocol_overall_downloaded_at_start INTEGER NOT NULL,
    protocol_overall_downloaded          INTEGER NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_traffic_journal_v3_unique ON traffic_journal_v3 (timestamp, downloader);

CREATE TABLE IF NOT EXISTS peer_records (
    id                INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    address           TEXT NOT NULL,
    port              INTEGER NOT NULL,
    torrent_id        INTEGER NOT NULL,
    downloader        TEXT NOT NULL,
    peer_id           TEXT NULL,
    client_name       TEXT NULL,
    uploaded          INTEGER NOT NULL,
    uploaded_offset   INTEGER NOT NULL,
    upload_speed      INTEGER NOT NULL,
    downloaded        INTEGER NOT NULL,
    downloaded_offset INTEGER NOT NULL,
    download_speed    INTEGER NOT NULL,
    last_flags        TEXT NULL,
    first_time_seen   INTEGER NOT NULL,
    last_time_seen    INTEGER NOT NULL,
    peer_geoip        TEXT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_peer_records_unique ON peer_records (address, port, torrent_id, downloader);
`

type TrafficBucket struct {
	Timestamp      int64  `json:"timestamp"`
	Downloader     string `json:"downloader"`
	DataUploaded   int64  `json:"dataUploaded"`
	DataDownloaded int64  `json:"dataDownloaded"`
}

type AlertRecord struct {
	ID         int64  `json:"id"`
	CreateAt   int64  `json:"createAt"`
	ReadAt     *int64 `json:"readAt"`
	Level      string `json:"level"`
	Identifier string `json:"identifier"`
	Title      string `json:"title"`
	Content    string `json:"content"`
}

type BanRankItem struct {
	PeerIP string `json:"peerIp"`
	Count  int64  `json:"count"`
}

type BanTrendPoint struct {
	Timestamp int64 `json:"timestamp"`
	Count     int64 `json:"count"`
}

func (s *Store) EnsureMonitoringSchema(ctx context.Context) error {
	_, err := s.db.ExecContext(ctx, monitoringSQLiteSchema)
	return err
}

func (s *Store) RecordTrafficSample(ctx context.Context, downloaderID string, at time.Time, totalUploaded, totalDownloaded int64) error {
	hourBucket := at.UTC().Truncate(time.Hour).UnixMilli()
	var upStart, dlStart int64
	err := s.db.QueryRowContext(ctx, `
		SELECT data_overall_uploaded_at_start, data_overall_downloaded_at_start
		FROM traffic_journal_v3
		WHERE timestamp = ? AND downloader = ?`,
		hourBucket, downloaderID,
	).Scan(&upStart, &dlStart)

	if err != nil {
		_, insErr := s.db.ExecContext(ctx, `
			INSERT INTO traffic_journal_v3(
				timestamp, downloader,
				data_overall_uploaded_at_start, data_overall_uploaded,
				data_overall_downloaded_at_start, data_overall_downloaded,
				protocol_overall_uploaded_at_start, protocol_overall_uploaded,
				protocol_overall_downloaded_at_start, protocol_overall_downloaded
			) VALUES(?, ?, ?, ?, ?, ?, 0, 0, 0, 0)`,
			hourBucket, downloaderID,
			totalUploaded, totalUploaded,
			totalDownloaded, totalDownloaded,
		)
		return insErr
	}

	if totalUploaded < upStart {
		upStart = totalUploaded
	}
	if totalDownloaded < dlStart {
		dlStart = totalDownloaded
	}
	_, err = s.db.ExecContext(ctx, `
		UPDATE traffic_journal_v3
		SET data_overall_uploaded_at_start = ?,
		    data_overall_uploaded = ?,
		    data_overall_downloaded_at_start = ?,
		    data_overall_downloaded = ?
		WHERE timestamp = ? AND downloader = ?`,
		upStart, totalUploaded, dlStart, totalDownloaded, hourBucket, downloaderID,
	)
	return err
}

func (s *Store) QueryTraffic(ctx context.Context, startAt, endAt time.Time) ([]TrafficBucket, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT timestamp, downloader,
		       MAX(0, data_overall_uploaded - data_overall_uploaded_at_start),
		       MAX(0, data_overall_downloaded - data_overall_downloaded_at_start)
		FROM traffic_journal_v3
		WHERE timestamp >= ? AND timestamp <= ?
		ORDER BY timestamp ASC`,
		startAt.UnixMilli(), endAt.UnixMilli(),
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make([]TrafficBucket, 0)
	for rows.Next() {
		var b TrafficBucket
		if err := rows.Scan(&b.Timestamp, &b.Downloader, &b.DataUploaded, &b.DataDownloaded); err != nil {
			return nil, err
		}
		out = append(out, b)
	}
	return out, rows.Err()
}

func (s *Store) CreateAlert(ctx context.Context, level, identifier, title, content string) (int64, error) {
	res, err := s.db.ExecContext(ctx, `
		INSERT INTO alert(create_at, read_at, level, identifier, title, content)
		VALUES(?, NULL, ?, ?, ?, ?)`,
		time.Now().UnixMilli(), level, identifier, title, content,
	)
	if err != nil {
		return 0, err
	}
	return res.LastInsertId()
}

func (s *Store) ListAlerts(ctx context.Context, unreadOnly bool) ([]AlertRecord, error) {
	q := `SELECT id, create_at, read_at, level, identifier, title, content FROM alert`
	if unreadOnly {
		q += ` WHERE read_at IS NULL`
	}
	q += ` ORDER BY create_at DESC LIMIT 100`
	rows, err := s.db.QueryContext(ctx, q)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make([]AlertRecord, 0)
	for rows.Next() {
		var a AlertRecord
		if err := rows.Scan(&a.ID, &a.CreateAt, &a.ReadAt, &a.Level, &a.Identifier, &a.Title, &a.Content); err != nil {
			return nil, err
		}
		out = append(out, a)
	}
	return out, rows.Err()
}

func (s *Store) DismissAlert(ctx context.Context, id int64) error {
	_, err := s.db.ExecContext(ctx, `UPDATE alert SET read_at = ? WHERE id = ?`, time.Now().UnixMilli(), id)
	return err
}

func (s *Store) DeleteAlert(ctx context.Context, id int64) error {
	_, err := s.db.ExecContext(ctx, `DELETE FROM alert WHERE id = ?`, id)
	return err
}

func (s *Store) DismissAllAlerts(ctx context.Context) error {
	_, err := s.db.ExecContext(ctx, `UPDATE alert SET read_at = ? WHERE read_at IS NULL`, time.Now().UnixMilli())
	return err
}

func (s *Store) QueryBanRanks(ctx context.Context, page, pageSize int) ([]BanRankItem, int64, error) {
	if page < 1 {
		page = 1
	}
	if pageSize <= 0 || pageSize > 200 {
		pageSize = 50
	}
	var total int64
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(DISTINCT ip) FROM history`).Scan(&total); err != nil {
		return nil, 0, err
	}
	offset := (page - 1) * pageSize
	rows, err := s.db.QueryContext(ctx, `
		SELECT ip, COUNT(*) as cnt
		FROM history
		GROUP BY ip
		ORDER BY cnt DESC, ip ASC
		LIMIT ? OFFSET ?`, pageSize, offset)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()

	out := make([]BanRankItem, 0)
	for rows.Next() {
		var item BanRankItem
		if err := rows.Scan(&item.PeerIP, &item.Count); err != nil {
			return nil, 0, err
		}
		out = append(out, item)
	}
	return out, total, rows.Err()
}

func (s *Store) QueryBanTrends(ctx context.Context, startAt, endAt time.Time) ([]BanTrendPoint, error) {
	const dayMs = int64(24 * time.Hour / time.Millisecond)
	rows, err := s.db.QueryContext(ctx, `
		SELECT (ban_at / ?) * ? AS day_bucket, COUNT(*)
		FROM history
		WHERE ban_at >= ? AND ban_at <= ?
		GROUP BY day_bucket
		ORDER BY day_bucket ASC`,
		dayMs, dayMs, startAt.UnixMilli(), endAt.UnixMilli(),
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make([]BanTrendPoint, 0)
	for rows.Next() {
		var pt BanTrendPoint
		if err := rows.Scan(&pt.Timestamp, &pt.Count); err != nil {
			return nil, err
		}
		out = append(out, pt)
	}
	return out, rows.Err()
}
