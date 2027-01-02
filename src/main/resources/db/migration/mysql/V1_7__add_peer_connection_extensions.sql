CREATE TABLE peer_connection_extensions
(
    id           BIGINT UNSIGNED AUTO_INCREMENT NOT NULL,
    timeframe_at datetime        NOT NULL,
    downloader   VARCHAR(255)    NOT NULL,
    extension    VARCHAR(128)    NOT NULL,
    counter      BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (id)
);

CREATE TABLE peer_connection_extensions_track
(
    id           BIGINT UNSIGNED AUTO_INCREMENT NOT NULL,
    timeframe_at datetime        NOT NULL,
    downloader   VARCHAR(255)    NOT NULL,
    torrent_id   BIGINT UNSIGNED NOT NULL,
    address      VARCHAR(255)    NOT NULL,
    port         INT UNSIGNED    NOT NULL,
    peer_id      VARCHAR(255)    NULL,
    client_name  TEXT            NULL,
    extension    VARCHAR(128)    NOT NULL,
    PRIMARY KEY (id)
);

ALTER TABLE peer_connection_extensions
    ADD CONSTRAINT idx_peer_connection_extensions_unique UNIQUE (timeframe_at, downloader, extension);
ALTER TABLE peer_connection_extensions_track
    ADD CONSTRAINT idx_peer_connection_extensions_track UNIQUE (timeframe_at, downloader, torrent_id, address, port, extension);

ALTER TABLE peer_records ADD COLUMN extensions JSON NULL;
ALTER TABLE history ADD COLUMN extensions JSON NULL;
ALTER TABLE tracked_swarm ADD COLUMN extensions JSON NULL;
