DROP INDEX idx_peer_records_client_analyse ON peer_records;
CREATE INDEX idx_peer_records_client_analyse ON peer_records (downloader, first_time_seen, last_time_seen, uploaded, downloaded);
CREATE INDEX idx_peer_records_client_analyse_all ON peer_records (first_time_seen, last_time_seen, uploaded, downloaded);
