CREATE TABLE peer_connection_metrics
(
    id                               INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    timeframe_at                     INTEGER     NOT NULL,
    downloader                       TEXT NOT NULL,
    total_connections                INTEGER                NOT NULL,
    incoming_connections             INTEGER                NOT NULL,
    remote_refuse_transfer_to_client INTEGER                NOT NULL,
    remote_accept_transfer_to_client INTEGER                NOT NULL,
    local_refuse_transfer_to_peer    INTEGER                NOT NULL,
    local_accept_transfer_to_peer    INTEGER                NOT NULL,
    local_not_interested             INTEGER                NOT NULL,
    question_status                  INTEGER                NOT NULL,
    optimistic_unchoke               INTEGER                NOT NULL,
    from_dht                         INTEGER                NOT NULL,
    from_pex                         INTEGER                NOT NULL,
    from_lsd                         INTEGER                NOT NULL,
    from_tracker_or_other            INTEGER                NOT NULL,
    rc4_encrypted                    INTEGER                NOT NULL,
    plain_text_encrypted             INTEGER                NOT NULL,
    utp_socket                       INTEGER                NOT NULL,
    tcp_socket                       INTEGER                NOT NULL
);

CREATE TABLE peer_connection_metrics_track
(
    id           INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    timeframe_at INTEGER     NOT NULL,
    downloader   TEXT NOT NULL,
    torrent_id   INTEGER                NOT NULL,
    address      TEXT NOT NULL,
    port         INTEGER                   NOT NULL,
    peer_id      TEXT NULL,
    client_name TEXT NULL,
    last_flags   TEXT NULL
);

CREATE UNIQUE INDEX idx_peer_connection_metrics_track ON peer_connection_metrics_track (timeframe_at, downloader, torrent_id, address, port);
CREATE UNIQUE INDEX idx_peer_connection_metrics_unique ON peer_connection_metrics (timeframe_at, downloader);

CREATE TABLE pbh_transfer (
    step TEXT PRIMARY KEY NOT NULL,
    pair_id TEXT NOT NULL,
    checksum TEXT
);
