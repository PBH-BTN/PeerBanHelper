INSERT INTO main.peer_records (id, address, port, torrent_id, downloader, peer_id, client_name, uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed, last_flags, first_time_seen, last_time_seen, peer_geoip)
SELECT id, address, port, torrent_id, downloader, peer_id, client_name, uploaded, uploaded_offset, upload_speed, downloaded, downloaded_offset, download_speed, last_flags, first_time_seen, last_time_seen, peer_geoip
FROM src.peer_records;

DELETE FROM main.sqlite_sequence WHERE name IN ('peer_records');
INSERT INTO main.sqlite_sequence (name, seq)
SELECT name, seq FROM src.sqlite_sequence WHERE name IN ('peer_records');
