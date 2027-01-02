CREATE INDEX idx_peer_records_client_analyse_v2 ON peer_records (downloader, first_time_seen, last_time_seen, uploaded, downloaded);
