CREATE TABLE pcb_address
(
    id                               INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    ip                               TEXT NOT NULL,
    port                             INTEGER                   NOT NULL,
    torrent_id                  TEXT NOT NULL,
    last_report_progress REAL NOT NULL,
    last_report_uploaded             INTEGER NULL,
    tracking_uploaded_increase_total INTEGER NULL,
    rewind_counter                   INTEGER          NOT NULL,
    progress_difference_counter      INTEGER          NOT NULL,
    first_time_seen                  INTEGER     NOT NULL,
    last_time_seen                   INTEGER     NOT NULL,
    downloader                       TEXT NOT NULL,
    ban_delay_window_end_at          INTEGER     NOT NULL,
    fast_pcb_test_execute_at         INTEGER     NOT NULL,
    last_torrent_completed_size INTEGER       NOT NULL
);

CREATE TABLE pcb_range
(
    id                               INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
    ip_range                          TEXT NOT NULL,
    torrent_id                  TEXT NOT NULL,
    last_report_progress REAL NOT NULL,
    last_report_uploaded             INTEGER NULL,
    tracking_uploaded_increase_total INTEGER NULL,
    rewind_counter                   INTEGER          NOT NULL,
    progress_difference_counter      INTEGER          NOT NULL,
    first_time_seen                  INTEGER     NOT NULL,
    last_time_seen                   INTEGER     NOT NULL,
    downloader                       TEXT NOT NULL,
    ban_delay_window_end_at          INTEGER     NOT NULL,
    fast_pcb_test_execute_at         INTEGER     NOT NULL,
    last_torrent_completed_size INTEGER       NOT NULL
);
CREATE UNIQUE INDEX idx_pcb_address_unique ON pcb_address (ip, port, torrent_id, downloader);
CREATE UNIQUE INDEX idx_pcb_range_unique ON pcb_range (ip_range, torrent_id, downloader);
CREATE INDEX idx_pcb_address_last_time_seen ON pcb_address (last_time_seen);
CREATE INDEX idx_pcb_range_last_time_seen ON pcb_range (last_time_seen);

CREATE TABLE pbh_transfer (
    step TEXT PRIMARY KEY NOT NULL,
    pair_id TEXT NOT NULL,
    checksum TEXT
);
