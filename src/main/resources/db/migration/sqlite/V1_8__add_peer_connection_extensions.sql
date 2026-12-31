CREATE TABLE peer_connection_extensions
(
    id           INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    timeframe_at INTEGER NOT NULL,
    downloader   TEXT    NOT NULL,
    extension    TEXT    NOT NULL,
    counter      INTEGER NOT NULL
);

CREATE TABLE peer_connection_extensions_track
(
    id           INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    timeframe_at INTEGER NOT NULL,
    downloader   TEXT    NOT NULL,
    torrent_id   INTEGER NOT NULL,
    address      TEXT    NOT NULL,
    port         INTEGER NOT NULL,
    peer_id      TEXT    NULL,
    client_name  TEXT    NULL,
    extension    TEXT    NOT NULL
);

CREATE UNIQUE INDEX idx_peer_connection_extensions_unique ON peer_connection_extensions (timeframe_at, downloader, extension);
CREATE UNIQUE INDEX idx_peer_connection_extensions_track ON peer_connection_extensions_track (timeframe_at, downloader, torrent_id, address, port, extension);

ALTER TABLE peer_records ADD COLUMN extensions TEXT NULL;
ALTER TABLE history ADD COLUMN extensions TEXT NULL;
ALTER TABLE tracked_swarm ADD COLUMN extensions TEXT NULL;
