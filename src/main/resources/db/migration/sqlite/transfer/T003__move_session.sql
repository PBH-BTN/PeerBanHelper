INSERT INTO main.peer_connection_metrics (id, timeframe_at, downloader, total_connections, incoming_connections, remote_refuse_transfer_to_client, remote_accept_transfer_to_client, local_refuse_transfer_to_peer, local_accept_transfer_to_peer, local_not_interested, question_status, optimistic_unchoke, from_dht, from_pex, from_lsd, from_tracker_or_other, rc4_encrypted, plain_text_encrypted, utp_socket, tcp_socket)
SELECT id, timeframe_at, downloader, total_connections, incoming_connections, remote_refuse_transfer_to_client, remote_accept_transfer_to_client, local_refuse_transfer_to_peer, local_accept_transfer_to_peer, local_not_interested, question_status, optimistic_unchoke, from_dht, from_pex, from_lsd, from_tracker_or_other, rc4_encrypted, plain_text_encrypted, utp_socket, tcp_socket
FROM src.peer_connection_metrics;

INSERT INTO main.peer_connection_metrics_track (id, timeframe_at, downloader, torrent_id, address, port, peer_id, client_name, last_flags)
SELECT id, timeframe_at, downloader, torrent_id, address, port, peer_id, client_name, last_flags
FROM src.peer_connection_metrics_track;

DELETE FROM main.sqlite_sequence WHERE name IN ('peer_connection_metrics', 'peer_connection_metrics_track');
INSERT INTO main.sqlite_sequence (name, seq)
SELECT name, seq FROM src.sqlite_sequence WHERE name IN ('peer_connection_metrics', 'peer_connection_metrics_track');
