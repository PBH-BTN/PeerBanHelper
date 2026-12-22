package storage

import (
	"context"
	"database/sql"
	"time"

	"github.com/PBH-BTN/peerbanhelper-go/internal/domain"
)

const extendedSchemaDDL = `
CREATE TABLE IF NOT EXISTS peer_connection_metrics (
	id                               INTEGER PRIMARY KEY AUTOINCREMENT,
	timeframe_at                     INTEGER NOT NULL,
	downloader                       TEXT NOT NULL,
	total_connections                INTEGER NOT NULL DEFAULT 0,
	incoming_connections             INTEGER NOT NULL DEFAULT 0,
	remote_refuse_transfer_to_client INTEGER NOT NULL DEFAULT 0,
	remote_accept_transfer_to_client INTEGER NOT NULL DEFAULT 0,
	local_refuse_transfer_to_peer    INTEGER NOT NULL DEFAULT 0,
	local_accept_transfer_to_peer    INTEGER NOT NULL DEFAULT 0,
	local_not_interested             INTEGER NOT NULL DEFAULT 0,
	question_status                  INTEGER NOT NULL DEFAULT 0,
	optimistic_unchoke               INTEGER NOT NULL DEFAULT 0,
	from_dht                         INTEGER NOT NULL DEFAULT 0,
	from_pex                         INTEGER NOT NULL DEFAULT 0,
	from_lsd                         INTEGER NOT NULL DEFAULT 0,
	from_tracker_or_other            INTEGER NOT NULL DEFAULT 0,
	rc4_encrypted                    INTEGER NOT NULL DEFAULT 0,
	plain_text_encrypted             INTEGER NOT NULL DEFAULT 0,
	utp_socket                       INTEGER NOT NULL DEFAULT 0,
	tcp_socket                       INTEGER NOT NULL DEFAULT 0,
	UNIQUE(timeframe_at, downloader)
);

CREATE TABLE IF NOT EXISTS tracked_swarm (
	id                  INTEGER PRIMARY KEY AUTOINCREMENT,
	ip                  TEXT NOT NULL,
	port                INTEGER NOT NULL DEFAULT 0,
	info_hash           TEXT NOT NULL,
	torrent_is_private  INTEGER NOT NULL DEFAULT 0,
	torrent_size        INTEGER NOT NULL DEFAULT 0,
	downloader          TEXT NOT NULL,
	downloader_progress REAL NOT NULL DEFAULT 0,
	peer_id             TEXT NOT NULL DEFAULT '',
	client_name         TEXT NOT NULL DEFAULT '',
	peer_progress       TEXT NOT NULL DEFAULT '0',
	uploaded            INTEGER NOT NULL DEFAULT 0,
	uploaded_offset     INTEGER NOT NULL DEFAULT 0,
	upload_speed        INTEGER NOT NULL DEFAULT 0,
	upload_speed_max    INTEGER NOT NULL DEFAULT 0,
	downloaded          INTEGER NOT NULL DEFAULT 0,
	downloaded_offset   INTEGER NOT NULL DEFAULT 0,
	download_speed      INTEGER NOT NULL DEFAULT 0,
	download_speed_max  INTEGER NOT NULL DEFAULT 0,
	last_flags          TEXT NOT NULL DEFAULT '',
	first_time_seen     INTEGER NOT NULL,
	last_time_seen      INTEGER NOT NULL,
	UNIQUE(ip, port, info_hash, downloader)
);

CREATE TABLE IF NOT EXISTS rule_sub_info (
	rule_id     TEXT PRIMARY KEY,
	enabled     INTEGER NOT NULL DEFAULT 1,
	rule_name   TEXT NOT NULL DEFAULT '',
	sub_url     TEXT NOT NULL DEFAULT '',
	last_update INTEGER NOT NULL DEFAULT 0,
	ent_count   INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS rule_sub_log (
	id          INTEGER PRIMARY KEY AUTOINCREMENT,
	rule_id     TEXT NOT NULL,
	update_time INTEGER NOT NULL,
	count       INTEGER NOT NULL DEFAULT 0,
	update_type TEXT NOT NULL DEFAULT 'AUTO'
);

CREATE TABLE IF NOT EXISTS pcb_range (
	id                               INTEGER PRIMARY KEY AUTOINCREMENT,
	range                            TEXT NOT NULL,
	torrent_id                       TEXT NOT NULL,
	downloader                       TEXT NOT NULL,
	last_report_progress             REAL NOT NULL DEFAULT 0,
	last_report_uploaded             INTEGER NOT NULL DEFAULT 0,
	tracking_uploaded_increase_total INTEGER NOT NULL DEFAULT 0,
	rewind_counter                   INTEGER NOT NULL DEFAULT 0,
	progress_difference_counter      INTEGER NOT NULL DEFAULT 0,
	first_time_seen                  INTEGER NOT NULL DEFAULT 0,
	last_time_seen                   INTEGER NOT NULL DEFAULT 0,
	ban_delay_window_end_at          INTEGER NOT NULL DEFAULT 0,
	fast_pcb_test_execute_at         INTEGER NOT NULL DEFAULT 0,
	last_torrent_completed_size      INTEGER NOT NULL DEFAULT 0,
	UNIQUE(range, torrent_id, downloader)
);

CREATE TABLE IF NOT EXISTS peer_connection_metrics_track (
	id           INTEGER PRIMARY KEY AUTOINCREMENT,
	timeframe_at INTEGER NOT NULL,
	downloader   TEXT NOT NULL,
	torrent_id   INTEGER NOT NULL DEFAULT 0,
	address      TEXT NOT NULL DEFAULT '',
	port         INTEGER NOT NULL DEFAULT 0,
	peer_id      TEXT NOT NULL DEFAULT '',
	client_name  TEXT NOT NULL DEFAULT '',
	last_flags   TEXT NOT NULL DEFAULT '',
	UNIQUE(timeframe_at, downloader, torrent_id, address, port)
);
`

// EnsureExtendedSchema creates the 6 extended Java databasent tables (metadata, peer_records,
// peer_connection_metrics, tracked_swarm, rule_sub_info, rule_sub_log) idempotently.
func (s *Store) EnsureExtendedSchema(ctx context.Context) error {
	_, err := s.db.ExecContext(ctx, extendedSchemaDDL)
	return err
}

// --- MetadataService ---

func (s *Store) SetMetadata(ctx context.Context, key, value string) error {
	_, err := s.db.ExecContext(ctx, `INSERT INTO metadata(k, v) VALUES(?, ?) ON CONFLICT(k) DO UPDATE SET v=excluded.v`, key, value)
	return err
}

func (s *Store) GetMetadata(ctx context.Context, key, def string) (string, error) {
	var v string
	err := s.db.QueryRowContext(ctx, `SELECT v FROM metadata WHERE k=?`, key).Scan(&v)
	if err == sql.ErrNoRows {
		return def, nil
	}
	return v, err
}

// --- PeerRecordService ---

type PeerRecord struct {
	ID               int64  `json:"id"`
	Address          string `json:"address"`
	Port             uint16 `json:"port"`
	TorrentID        int64  `json:"torrentId"`
	Downloader       string `json:"downloader"`
	PeerID           string `json:"peerId"`
	ClientName       string `json:"clientName"`
	Uploaded         int64  `json:"uploaded"`
	UploadedOffset   int64  `json:"uploadedOffset"`
	UploadSpeed      int64  `json:"uploadSpeed"`
	Downloaded       int64  `json:"downloaded"`
	DownloadedOffset int64  `json:"downloadedOffset"`
	DownloadSpeed    int64  `json:"downloadSpeed"`
	LastFlags        string `json:"lastFlags"`
	FirstTimeSeen    int64  `json:"firstTimeSeen"`
	LastTimeSeen     int64  `json:"lastTimeSeen"`
}

func (s *Store) UpsertPeerRecord(ctx context.Context, rec PeerRecord) error {
	now := time.Now().UnixMilli()
	if rec.FirstTimeSeen == 0 {
		rec.FirstTimeSeen = now
	}
	if rec.LastTimeSeen == 0 {
		rec.LastTimeSeen = now
	}
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO peer_records(address, port, torrent_id, downloader, peer_id, client_name, uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed, last_flags, first_time_seen, last_time_seen)
		VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(address, port, torrent_id, downloader) DO UPDATE SET
			peer_id=excluded.peer_id,
			client_name=excluded.client_name,
			uploaded=MAX(peer_records.uploaded, excluded.uploaded),
			uploaded_offset=excluded.uploaded_offset,
			upload_speed=excluded.upload_speed,
			downloaded=MAX(peer_records.downloaded, excluded.downloaded),
			downloaded_offset=excluded.downloaded_offset,
			download_speed=excluded.download_speed,
			last_flags=excluded.last_flags,
			last_time_seen=excluded.last_time_seen
	`, rec.Address, rec.Port, rec.TorrentID, rec.Downloader, rec.PeerID, rec.ClientName,
		rec.Uploaded, rec.UploadedOffset, rec.UploadSpeed,
		rec.Downloaded, rec.DownloadedOffset, rec.DownloadSpeed,
		rec.LastFlags, rec.FirstTimeSeen, rec.LastTimeSeen)
	return err
}

func (s *Store) ListPeerRecordsByIP(ctx context.Context, ip string, limit, offset int) ([]PeerRecord, int64, error) {
	if limit <= 0 {
		limit = 20
	}
	var total int64
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM peer_records WHERE address=?`, ip).Scan(&total); err != nil {
		return nil, 0, err
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT id, address, port, torrent_id, downloader, peer_id, client_name, uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed, last_flags, first_time_seen, last_time_seen
		FROM peer_records WHERE address=? ORDER BY last_time_seen DESC LIMIT ? OFFSET ?`, ip, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	out := make([]PeerRecord, 0)
	for rows.Next() {
		var r PeerRecord
		if err := rows.Scan(&r.ID, &r.Address, &r.Port, &r.TorrentID, &r.Downloader, &r.PeerID, &r.ClientName, &r.Uploaded, &r.UploadedOffset, &r.UploadSpeed, &r.Downloaded, &r.DownloadedOffset, &r.DownloadSpeed, &r.LastFlags, &r.FirstTimeSeen, &r.LastTimeSeen); err != nil {
			return nil, 0, err
		}
		out = append(out, r)
	}
	return out, total, rows.Err()
}

// --- PeerConnectionMetricsService ---

type PeerConnectionMetric struct {
	TimeframeAt                  int64  `json:"timeframeAt"`
	Downloader                   string `json:"downloader"`
	TotalConnections             int64  `json:"totalConnections"`
	IncomingConnections          int64  `json:"incomingConnections"`
	RemoteRefuseTransferToClient int64  `json:"remoteRefuseTransferToClient"`
	RemoteAcceptTransferToClient int64  `json:"remoteAcceptTransferToClient"`
	LocalRefuseTransferToPeer    int64  `json:"localRefuseTransferToPeer"`
	LocalAcceptTransferToPeer    int64  `json:"localAcceptTransferToPeer"`
	LocalNotInterested           int64  `json:"localNotInterested"`
	OptimisticUnchoke            int64  `json:"optimisticUnchoke"`
	FromDHT                      int64  `json:"fromDHT"`
	FromPEX                      int64  `json:"fromPEX"`
	FromLSD                      int64  `json:"fromLSD"`
	FromTrackerOrOther           int64  `json:"fromTrackerOrOther"`
	RC4Encrypted                 int64  `json:"rc4Encrypted"`
	PlainTextEncrypted           int64  `json:"plainTextEncrypted"`
	UTPSocket                    int64  `json:"utpSocket"`
	TCPSocket                    int64  `json:"tcpSocket"`
}

func (s *Store) UpsertPeerConnectionMetric(ctx context.Context, m PeerConnectionMetric) error {
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO peer_connection_metrics(
			timeframe_at, downloader, total_connections, incoming_connections,
			remote_refuse_transfer_to_client, remote_accept_transfer_to_client,
			local_refuse_transfer_to_peer, local_accept_transfer_to_peer,
			local_not_interested, optimistic_unchoke, from_dht, from_pex, from_lsd,
			from_tracker_or_other, rc4_encrypted, plain_text_encrypted, utp_socket, tcp_socket
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(timeframe_at, downloader) DO UPDATE SET
			total_connections=total_connections+excluded.total_connections,
			incoming_connections=incoming_connections+excluded.incoming_connections,
			remote_refuse_transfer_to_client=remote_refuse_transfer_to_client+excluded.remote_refuse_transfer_to_client,
			remote_accept_transfer_to_client=remote_accept_transfer_to_client+excluded.remote_accept_transfer_to_client,
			local_refuse_transfer_to_peer=local_refuse_transfer_to_peer+excluded.local_refuse_transfer_to_peer,
			local_accept_transfer_to_peer=local_accept_transfer_to_peer+excluded.local_accept_transfer_to_peer,
			local_not_interested=local_not_interested+excluded.local_not_interested,
			optimistic_unchoke=optimistic_unchoke+excluded.optimistic_unchoke,
			from_dht=from_dht+excluded.from_dht,
			from_pex=from_pex+excluded.from_pex,
			from_lsd=from_lsd+excluded.from_lsd,
			from_tracker_or_other=from_tracker_or_other+excluded.from_tracker_or_other,
			rc4_encrypted=rc4_encrypted+excluded.rc4_encrypted,
			plain_text_encrypted=plain_text_encrypted+excluded.plain_text_encrypted,
			utp_socket=utp_socket+excluded.utp_socket,
			tcp_socket=tcp_socket+excluded.tcp_socket
	`, m.TimeframeAt, m.Downloader, m.TotalConnections, m.IncomingConnections,
		m.RemoteRefuseTransferToClient, m.RemoteAcceptTransferToClient,
		m.LocalRefuseTransferToPeer, m.LocalAcceptTransferToPeer,
		m.LocalNotInterested, m.OptimisticUnchoke, m.FromDHT, m.FromPEX, m.FromLSD,
		m.FromTrackerOrOther, m.RC4Encrypted, m.PlainTextEncrypted, m.UTPSocket, m.TCPSocket)
	return err
}

func (s *Store) QueryPeerConnectionMetrics(ctx context.Context, startMs, endMs int64) ([]PeerConnectionMetric, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT timeframe_at, downloader, total_connections, incoming_connections,
			remote_refuse_transfer_to_client, remote_accept_transfer_to_client,
			local_refuse_transfer_to_peer, local_accept_transfer_to_peer,
			local_not_interested, optimistic_unchoke, from_dht, from_pex, from_lsd,
			from_tracker_or_other, rc4_encrypted, plain_text_encrypted, utp_socket, tcp_socket
		FROM peer_connection_metrics
		WHERE timeframe_at >= ? AND timeframe_at <= ?
		ORDER BY timeframe_at ASC`, startMs, endMs)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]PeerConnectionMetric, 0)
	for rows.Next() {
		var m PeerConnectionMetric
		if err := rows.Scan(&m.TimeframeAt, &m.Downloader, &m.TotalConnections, &m.IncomingConnections,
			&m.RemoteRefuseTransferToClient, &m.RemoteAcceptTransferToClient,
			&m.LocalRefuseTransferToPeer, &m.LocalAcceptTransferToPeer,
			&m.LocalNotInterested, &m.OptimisticUnchoke, &m.FromDHT, &m.FromPEX, &m.FromLSD,
			&m.FromTrackerOrOther, &m.RC4Encrypted, &m.PlainTextEncrypted, &m.UTPSocket, &m.TCPSocket); err != nil {
			return nil, err
		}
		out = append(out, m)
	}
	return out, rows.Err()
}

// --- TrackedSwarmService ---

type TrackedSwarmEntry struct {
	ID                 int64   `json:"id"`
	IP                 string  `json:"ip"`
	Port               uint16  `json:"port"`
	InfoHash           string  `json:"infoHash"`
	TorrentIsPrivate   bool    `json:"torrentIsPrivate"`
	TorrentSize        int64   `json:"torrentSize"`
	Downloader         string  `json:"downloader"`
	DownloaderProgress float64 `json:"downloaderProgress"`
	PeerID             string  `json:"peerId"`
	ClientName         string  `json:"clientName"`
	PeerProgress       float64 `json:"peerProgress"`
	Uploaded           int64   `json:"uploaded"`
	Downloaded         int64   `json:"downloaded"`
	LastFlags          string  `json:"lastFlags"`
	FirstTimeSeen      int64   `json:"firstTimeSeen"`
	LastTimeSeen       int64   `json:"lastTimeSeen"`
}

func (s *Store) UpsertTrackedSwarm(ctx context.Context, e TrackedSwarmEntry) error {
	now := time.Now().UnixMilli()
	if e.FirstTimeSeen == 0 {
		e.FirstTimeSeen = now
	}
	if e.LastTimeSeen == 0 {
		e.LastTimeSeen = now
	}
	priv := 0
	if e.TorrentIsPrivate {
		priv = 1
	}
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO tracked_swarm(ip, port, info_hash, torrent_is_private, torrent_size, downloader, downloader_progress, peer_id, client_name, peer_progress, uploaded, downloaded, last_flags, first_time_seen, last_time_seen)
		VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(ip, port, info_hash, downloader) DO UPDATE SET
			peer_id=excluded.peer_id,
			client_name=excluded.client_name,
			peer_progress=excluded.peer_progress,
			uploaded=MAX(tracked_swarm.uploaded, excluded.uploaded),
			downloaded=MAX(tracked_swarm.downloaded, excluded.downloaded),
			last_flags=excluded.last_flags,
			last_time_seen=excluded.last_time_seen
	`, e.IP, e.Port, e.InfoHash, priv, e.TorrentSize, e.Downloader, e.DownloaderProgress, e.PeerID, e.ClientName, e.PeerProgress, e.Uploaded, e.Downloaded, e.LastFlags, e.FirstTimeSeen, e.LastTimeSeen)
	return err
}

func (s *Store) CountTrackedSwarm(ctx context.Context) (int64, error) {
	var n int64
	err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM tracked_swarm`).Scan(&n)
	return n, err
}

// --- RuleSubInfo & RuleSubLog ---

type RuleSubInfo struct {
	RuleID     string `json:"ruleId"`
	Enabled    bool   `json:"enabled"`
	RuleName   string `json:"ruleName"`
	SubURL     string `json:"subUrl"`
	LastUpdate int64  `json:"lastUpdate"`
	EntCount   int    `json:"entCount"`
}

type RuleSubLog struct {
	ID         int64  `json:"id"`
	RuleID     string `json:"ruleId"`
	UpdateTime int64  `json:"updateTime"`
	Count      int    `json:"count"`
	UpdateType string `json:"updateType"`
}

func (s *Store) UpsertRuleSubInfo(ctx context.Context, info RuleSubInfo) error {
	en := 0
	if info.Enabled {
		en = 1
	}
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO rule_sub_info(rule_id, enabled, rule_name, sub_url, last_update, ent_count)
		VALUES(?, ?, ?, ?, ?, ?)
		ON CONFLICT(rule_id) DO UPDATE SET enabled=excluded.enabled, rule_name=excluded.rule_name, sub_url=excluded.sub_url, last_update=excluded.last_update, ent_count=excluded.ent_count
	`, info.RuleID, en, info.RuleName, info.SubURL, info.LastUpdate, info.EntCount)
	return err
}

func (s *Store) InsertRuleSubLog(ctx context.Context, l RuleSubLog) error {
	if l.UpdateTime == 0 {
		l.UpdateTime = time.Now().UnixMilli()
	}
	if l.UpdateType == "" {
		l.UpdateType = "AUTO"
	}
	_, err := s.db.ExecContext(ctx, `INSERT INTO rule_sub_log(rule_id, update_time, count, update_type) VALUES(?, ?, ?, ?)`, l.RuleID, l.UpdateTime, l.Count, l.UpdateType)
	return err
}

func (s *Store) ListRuleSubLogs(ctx context.Context, ruleID string, limit int) ([]RuleSubLog, error) {
	if limit <= 0 {
		limit = 50
	}
	var (
		rows *sql.Rows
		err  error
	)
	if ruleID != "" {
		rows, err = s.db.QueryContext(ctx, `SELECT id, rule_id, update_time, count, update_type FROM rule_sub_log WHERE rule_id=? ORDER BY update_time DESC LIMIT ?`, ruleID, limit)
	} else {
		rows, err = s.db.QueryContext(ctx, `SELECT id, rule_id, update_time, count, update_type FROM rule_sub_log ORDER BY update_time DESC LIMIT ?`, limit)
	}
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]RuleSubLog, 0)
	for rows.Next() {
		var r RuleSubLog
		if err := rows.Scan(&r.ID, &r.RuleID, &r.UpdateTime, &r.Count, &r.UpdateType); err != nil {
			return nil, err
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

// --- Analytics DTOs for Chart/Torrent/Peer Controllers ---

type ClientAnalyseRow struct {
	ClientName string `json:"clientName"`
	Count      int64  `json:"count"`
	Uploaded   int64  `json:"uploaded"`
	Downloaded int64  `json:"downloaded"`
}

func (s *Store) ClientAnalyse(ctx context.Context, limit int) ([]ClientAnalyseRow, error) {
	if limit <= 0 {
		limit = 20
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT COALESCE(NULLIF(client_name, ''), 'Unknown') AS cn, COUNT(*) AS cnt,
			COALESCE(SUM(uploaded), 0), COALESCE(SUM(downloaded), 0)
		FROM peer_records GROUP BY cn ORDER BY cnt DESC LIMIT ?`, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]ClientAnalyseRow, 0)
	for rows.Next() {
		var r ClientAnalyseRow
		if err := rows.Scan(&r.ClientName, &r.Count, &r.Uploaded, &r.Downloaded); err != nil {
			return nil, err
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

type TorrentSummary struct {
	ID       int64  `json:"id"`
	InfoHash string `json:"infoHash"`
	Name     string `json:"name"`
	Size     int64  `json:"size"`
}

func (s *Store) ListTorrents(ctx context.Context, keyword string, limit, offset int) ([]TorrentSummary, int64, error) {
	if limit <= 0 {
		limit = 20
	}
	like := "%" + keyword + "%"
	var total int64
	if keyword != "" {
		if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM torrents WHERE info_hash LIKE ? OR name LIKE ?`, like, like).Scan(&total); err != nil {
			return nil, 0, err
		}
	} else {
		if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM torrents`).Scan(&total); err != nil {
			return nil, 0, err
		}
	}
	var (
		rows *sql.Rows
		err  error
	)
	if keyword != "" {
		rows, err = s.db.QueryContext(ctx, `SELECT id, info_hash, name, size FROM torrents WHERE info_hash LIKE ? OR name LIKE ? ORDER BY id DESC LIMIT ? OFFSET ?`, like, like, limit, offset)
	} else {
		rows, err = s.db.QueryContext(ctx, `SELECT id, info_hash, name, size FROM torrents ORDER BY id DESC LIMIT ? OFFSET ?`, limit, offset)
	}
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	out := make([]TorrentSummary, 0)
	for rows.Next() {
		var t TorrentSummary
		if err := rows.Scan(&t.ID, &t.InfoHash, &t.Name, &t.Size); err != nil {
			return nil, 0, err
		}
		out = append(out, t)
	}
	return out, total, rows.Err()
}

func (s *Store) GetTorrentByHash(ctx context.Context, infoHash string) (*TorrentSummary, error) {
	var t TorrentSummary
	err := s.db.QueryRowContext(ctx, `SELECT id, info_hash, name, size FROM torrents WHERE info_hash=?`, infoHash).Scan(&t.ID, &t.InfoHash, &t.Name, &t.Size)
	if err == sql.ErrNoRows {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &t, nil
}

func (s *Store) UpsertTorrent(ctx context.Context, t domain.Torrent) (int64, error) {
	_, err := s.db.ExecContext(ctx, `INSERT INTO torrents(info_hash, name, size) VALUES(?, ?, ?) ON CONFLICT(info_hash) DO UPDATE SET name=excluded.name, size=excluded.size`, t.Hash, t.Name, t.Size)
	if err != nil {
		return 0, err
	}
	var id int64
	err = s.db.QueryRowContext(ctx, `SELECT id FROM torrents WHERE info_hash=?`, t.Hash).Scan(&id)
	return id, err
}

// --- Targeted SQL Queries for Peer/Torrent/Chart/Counter Controllers ---

type PeerIPSummary struct {
	Found         bool  `json:"found"`
	AccessCount   int64 `json:"accessCount"`
	BanCount      int64 `json:"banCount"`
	FirstTimeSeen int64 `json:"firstTimeSeen"`
	LastTimeSeen  int64 `json:"lastTimeSeen"`
	Uploaded      int64 `json:"uploaded"`
	Downloaded    int64 `json:"downloaded"`
}

func (s *Store) GetPeerSummaryByIP(ctx context.Context, ip string) (PeerIPSummary, error) {
	var out PeerIPSummary
	err := s.db.QueryRowContext(ctx, `
		SELECT COUNT(*), COALESCE(MIN(first_time_seen), 0), COALESCE(MAX(last_time_seen), 0),
			COALESCE(SUM(uploaded), 0), COALESCE(SUM(downloaded), 0)
		FROM peer_records WHERE address=?`, ip).
		Scan(&out.AccessCount, &out.FirstTimeSeen, &out.LastTimeSeen, &out.Uploaded, &out.Downloaded)
	if err != nil {
		return out, err
	}
	_ = s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM history WHERE ip=?`, ip).Scan(&out.BanCount)
	out.Found = out.AccessCount > 0 || out.BanCount > 0
	return out, nil
}

func (s *Store) QueryBanLogsByIP(ctx context.Context, ip string, limit, offset int) ([]domain.BanLogEntry, int64, error) {
	if limit <= 0 {
		limit = 50
	}
	var total int64
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM history WHERE ip=?`, ip).Scan(&total); err != nil {
		return nil, 0, err
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT h.ban_at, h.unban_at, h.ip, h.port,
		       COALESCE(h.peer_id, ''), COALESCE(h.peer_client_name, ''),
		       COALESCE(h.peer_uploaded, 0), COALESCE(h.peer_downloaded, 0),
		       h.peer_progress, h.downloader_progress,
		       COALESCE(t.info_hash, ''), COALESCE(t.name, ''), COALESCE(t.size, 0),
		       COALESCE(h.module_name, ''), COALESCE(h.rule_name, ''), COALESCE(h.description, ''), COALESCE(h.flags, ''), COALESCE(h.downloader, '')
		FROM history h
		LEFT JOIN torrents t ON h.torrent_id = t.id
		WHERE h.ip=? ORDER BY h.ban_at DESC LIMIT ? OFFSET ?`, ip, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	out := make([]domain.BanLogEntry, 0)
	for rows.Next() {
		var e domain.BanLogEntry
		var dlID string
		if err := rows.Scan(&e.BanAt, &e.UnbanAt, &e.IP, &e.Port, &e.PeerID, &e.PeerClientName,
			&e.PeerUploaded, &e.PeerDownloaded, &e.PeerProgress, &e.DownloaderProgress,
			&e.TorrentInfoHash, &e.TorrentName, &e.TorrentSize,
			&e.ModuleName, &e.RuleName, &e.Description, &e.Flags, &dlID); err != nil {
			return nil, 0, err
		}
		e.Downloader = domain.DownloaderRef{ID: dlID, Name: dlID}
		out = append(out, e)
	}
	return out, total, rows.Err()
}

func (s *Store) QueryBanLogsByTorrentHash(ctx context.Context, infoHash string, limit, offset int) ([]domain.BanLogEntry, int64, error) {
	if limit <= 0 {
		limit = 50
	}
	var total int64
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM history h JOIN torrents t ON h.torrent_id = t.id WHERE t.info_hash=?`, infoHash).Scan(&total); err != nil {
		return nil, 0, err
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT h.ban_at, h.unban_at, h.ip, h.port,
		       COALESCE(h.peer_id, ''), COALESCE(h.peer_client_name, ''),
		       COALESCE(h.peer_uploaded, 0), COALESCE(h.peer_downloaded, 0),
		       h.peer_progress, h.downloader_progress,
		       COALESCE(t.info_hash, ''), COALESCE(t.name, ''), COALESCE(t.size, 0),
		       COALESCE(h.module_name, ''), COALESCE(h.rule_name, ''), COALESCE(h.description, ''), COALESCE(h.flags, ''), COALESCE(h.downloader, '')
		FROM history h
		JOIN torrents t ON h.torrent_id = t.id
		WHERE t.info_hash=? ORDER BY h.ban_at DESC LIMIT ? OFFSET ?`, infoHash, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	out := make([]domain.BanLogEntry, 0)
	for rows.Next() {
		var e domain.BanLogEntry
		var dlID string
		if err := rows.Scan(&e.BanAt, &e.UnbanAt, &e.IP, &e.Port, &e.PeerID, &e.PeerClientName,
			&e.PeerUploaded, &e.PeerDownloaded, &e.PeerProgress, &e.DownloaderProgress,
			&e.TorrentInfoHash, &e.TorrentName, &e.TorrentSize,
			&e.ModuleName, &e.RuleName, &e.Description, &e.Flags, &dlID); err != nil {
			return nil, 0, err
		}
		e.Downloader = domain.DownloaderRef{ID: dlID, Name: dlID}
		out = append(out, e)
	}
	return out, total, rows.Err()
}

func (s *Store) ListPeerRecordsByTorrentHash(ctx context.Context, infoHash string, limit, offset int) ([]PeerRecord, int64, error) {
	if limit <= 0 {
		limit = 50
	}
	var total int64
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM peer_records pr JOIN torrents t ON pr.torrent_id = t.id WHERE t.info_hash=?`, infoHash).Scan(&total); err != nil {
		return nil, 0, err
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT pr.id, pr.address, pr.torrent_id, pr.downloader, COALESCE(pr.peer_id,''), COALESCE(pr.client_name,''),
			pr.uploaded, pr.downloaded, COALESCE(pr.last_flags,''), pr.first_time_seen, pr.last_time_seen
		FROM peer_records pr
		JOIN torrents t ON pr.torrent_id = t.id
		WHERE t.info_hash=? ORDER BY pr.last_time_seen DESC LIMIT ? OFFSET ?`, infoHash, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	out := make([]PeerRecord, 0)
	for rows.Next() {
		var r PeerRecord
		if err := rows.Scan(&r.ID, &r.Address, &r.TorrentID, &r.Downloader, &r.PeerID, &r.ClientName,
			&r.Uploaded, &r.Downloaded, &r.LastFlags, &r.FirstTimeSeen, &r.LastTimeSeen); err != nil {
			return nil, 0, err
		}
		out = append(out, r)
	}
	return out, total, rows.Err()
}

func (s *Store) CountWeeklySessions(ctx context.Context) (int64, error) {
	since := time.Now().Add(-7 * 24 * time.Hour).UnixMilli()
	var n int64
	err := s.db.QueryRowContext(ctx, `SELECT COALESCE(SUM(total_connections), 0) FROM peer_connection_metrics WHERE timeframe_at >= ?`, since).Scan(&n)
	return n, err
}

func (s *Store) ListDistinctPeerIPs(ctx context.Context, limit int) ([]string, error) {
	if limit <= 0 {
		limit = 500
	}
	rows, err := s.db.QueryContext(ctx, `SELECT DISTINCT address FROM peer_records LIMIT ?`, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]string, 0)
	for rows.Next() {
		var ip string
		if err := rows.Scan(&ip); err != nil {
			return nil, err
		}
		out = append(out, ip)
	}
	return out, rows.Err()
}

func (s *Store) ListTrackedSwarm(ctx context.Context, limit int) ([]TrackedSwarmEntry, error) {
	if limit <= 0 {
		limit = 500
	}
	rows, err := s.db.QueryContext(ctx, `
		SELECT ip, port, info_hash, torrent_is_private, torrent_size, downloader,
		       downloader_progress, peer_id, client_name, peer_progress,
		       uploaded, downloaded, last_flags, first_time_seen, last_time_seen
		FROM tracked_swarm ORDER BY last_time_seen DESC LIMIT ?`, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]TrackedSwarmEntry, 0)
	for rows.Next() {
		var e TrackedSwarmEntry
		var priv int
		if err := rows.Scan(&e.IP, &e.Port, &e.InfoHash, &priv, &e.TorrentSize, &e.Downloader,
			&e.DownloaderProgress, &e.PeerID, &e.ClientName, &e.PeerProgress,
			&e.Uploaded, &e.Downloaded, &e.LastFlags, &e.FirstTimeSeen, &e.LastTimeSeen); err != nil {
			return nil, err
		}
		e.TorrentIsPrivate = priv != 0
		out = append(out, e)
	}
	return out, rows.Err()
}

func (s *Store) CleanupOldRecords(ctx context.Context, retention time.Duration) error {
	if retention <= 0 {
		retention = 14 * 24 * time.Hour
	}
	cutoff := time.Now().Add(-retention).UnixMilli()
	_, _ = s.db.ExecContext(ctx, `DELETE FROM peer_records WHERE last_time_seen < ?`, cutoff)
	_, _ = s.db.ExecContext(ctx, `DELETE FROM tracked_swarm WHERE last_time_seen < ?`, cutoff)
	_, _ = s.db.ExecContext(ctx, `DELETE FROM peer_connection_metrics WHERE timeframe_at < ?`, cutoff)
	_, _ = s.db.ExecContext(ctx, `DELETE FROM traffic_journal WHERE timestamp < ?`, cutoff)
	return nil
}

type FieldAnalyseRow struct {
	Data  string `json:"data"`
	Count int64  `json:"count"`
}

func (s *Store) AnalyseBanHistoryByField(ctx context.Context, field string, limit int) ([]FieldAnalyseRow, error) {
	if limit <= 0 {
		limit = 20
	}
	col := "peer_client_name"
	switch field {
	case "module", "moduleName", "module_name":
		col = "module_name"
	case "rule", "ruleName", "rule_name":
		col = "rule_name"
	case "downloader":
		col = "downloader"
	case "peerId", "peer_id":
		col = "peer_id"
	}
	rows, err := s.db.QueryContext(ctx,
		"SELECT COALESCE("+col+", ''), COUNT(*) AS cnt FROM history GROUP BY "+col+" ORDER BY cnt DESC LIMIT ?", limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]FieldAnalyseRow, 0)
	for rows.Next() {
		var r FieldAnalyseRow
		if err := rows.Scan(&r.Data, &r.Count); err != nil {
			return nil, err
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

// Vacuum runs SQLite VACUUM to reclaim unused space.
func (s *Store) Vacuum(ctx context.Context) error {
	_, err := s.db.ExecContext(ctx, `VACUUM`)
	return err
}

type PCBRangeRecord struct {
	Range                       string
	TorrentID                   string
	Downloader                  string
	LastReportProgress          float64
	LastReportUploaded          int64
	TrackingUploadedIncrease    int64
	RewindCounter               int
	ProgressDifferenceCounter   int
	FirstTimeSeen               int64
	LastTimeSeen                int64
	BanDelayWindowEndAt         int64
	FastPCBTestExecuteAt        int64
	LastTorrentCompletedSize    int64
}

func (s *Store) UpsertPCBRange(ctx context.Context, r PCBRangeRecord) error {
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO pcb_range(
			range, torrent_id, downloader, last_report_progress, last_report_uploaded,
			tracking_uploaded_increase_total, rewind_counter, progress_difference_counter,
			first_time_seen, last_time_seen, ban_delay_window_end_at, fast_pcb_test_execute_at,
			last_torrent_completed_size
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(range, torrent_id, downloader) DO UPDATE SET
			last_report_progress=excluded.last_report_progress,
			last_report_uploaded=excluded.last_report_uploaded,
			tracking_uploaded_increase_total=excluded.tracking_uploaded_increase_total,
			rewind_counter=excluded.rewind_counter,
			progress_difference_counter=excluded.progress_difference_counter,
			last_time_seen=excluded.last_time_seen,
			ban_delay_window_end_at=excluded.ban_delay_window_end_at,
			fast_pcb_test_execute_at=excluded.fast_pcb_test_execute_at,
			last_torrent_completed_size=excluded.last_torrent_completed_size
	`, r.Range, r.TorrentID, r.Downloader, r.LastReportProgress, r.LastReportUploaded,
		r.TrackingUploadedIncrease, r.RewindCounter, r.ProgressDifferenceCounter,
		r.FirstTimeSeen, r.LastTimeSeen, r.BanDelayWindowEndAt, r.FastPCBTestExecuteAt,
		r.LastTorrentCompletedSize)
	return err
}

func (s *Store) GetPCBRange(ctx context.Context, rng, torrentID, downloader string) (*PCBRangeRecord, error) {
	var r PCBRangeRecord
	err := s.db.QueryRowContext(ctx, `
		SELECT range, torrent_id, downloader, last_report_progress, last_report_uploaded,
			tracking_uploaded_increase_total, rewind_counter, progress_difference_counter,
			first_time_seen, last_time_seen, ban_delay_window_end_at, fast_pcb_test_execute_at,
			last_torrent_completed_size
		FROM pcb_range WHERE range=? AND torrent_id=? AND downloader=?
	`, rng, torrentID, downloader).Scan(
		&r.Range, &r.TorrentID, &r.Downloader, &r.LastReportProgress, &r.LastReportUploaded,
		&r.TrackingUploadedIncrease, &r.RewindCounter, &r.ProgressDifferenceCounter,
		&r.FirstTimeSeen, &r.LastTimeSeen, &r.BanDelayWindowEndAt, &r.FastPCBTestExecuteAt,
		&r.LastTorrentCompletedSize,
	)
	if err == sql.ErrNoRows {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &r, nil
}
