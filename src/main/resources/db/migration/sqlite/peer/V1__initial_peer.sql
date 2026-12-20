CREATE TABLE peer_records
(
    id                INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    address           TEXT NOT NULL,
    port              INTEGER                   NOT NULL,
    torrent_id        INTEGER       NOT NULL,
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
    first_time_seen   INTEGER     NOT NULL,
    last_time_seen    INTEGER     NOT NULL,
    peer_geoip        TEXT NULL
);

CREATE UNIQUE INDEX idx_peer_records_unique ON peer_records (address, torrent_id, downloader);
CREATE INDEX idx_peer_records_address ON peer_records (address);
CREATE INDEX idx_peer_records_client_analyse ON peer_records (downloader, uploaded, downloaded, first_time_seen, last_time_seen);
CREATE INDEX idx_peer_records_last_time_seen ON peer_records (last_time_seen);
CREATE INDEX idx_peer_records_session_between ON peer_records (downloader, first_time_seen, last_time_seen);
CREATE INDEX idx_peer_records_torrent_id ON peer_records (torrent_id);

CREATE TABLE pbh_transfer (
    step TEXT PRIMARY KEY NOT NULL,
    pair_id TEXT NOT NULL,
    checksum TEXT
);
