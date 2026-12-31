CREATE TABLE peer_connection_extensions
(
    id           BIGSERIAL PRIMARY KEY,
    timeframe_at TIMESTAMPTZ  NOT NULL,
    downloader   VARCHAR(255) NOT NULL,
    extension    VARCHAR(128) NOT NULL,
    counter      BIGINT       NOT NULL
);

CREATE TABLE peer_connection_extensions_track
(
    id           BIGSERIAL PRIMARY KEY,
    timeframe_at TIMESTAMPTZ  NOT NULL,
    downloader   VARCHAR(255) NOT NULL,
    torrent_id   BIGINT       NOT NULL,
    address      INET         NOT NULL,
    port         INTEGER      NOT NULL,
    peer_id      VARCHAR(255) NULL,
    client_name  TEXT         NULL,
    extension    VARCHAR(128) NOT NULL
);

ALTER TABLE peer_connection_extensions
    ADD CONSTRAINT idx_peer_connection_extensions_unique UNIQUE (timeframe_at, downloader, extension);
ALTER TABLE peer_connection_extensions_track
    ADD CONSTRAINT idx_peer_connection_extensions_track UNIQUE (timeframe_at, downloader, torrent_id, address, port, extension);

ALTER TABLE peer_records ADD COLUMN extensions JSONB NULL;
ALTER TABLE history ADD COLUMN extensions JSONB NULL;
ALTER TABLE tracked_swarm ADD COLUMN extensions JSONB NULL;
