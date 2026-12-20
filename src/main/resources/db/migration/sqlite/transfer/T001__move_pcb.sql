INSERT INTO main.pcb_address (
    id, ip, port, torrent_id, last_report_progress, last_report_uploaded,
    tracking_uploaded_increase_total, rewind_counter, progress_difference_counter,
    first_time_seen, last_time_seen, downloader, ban_delay_window_end_at,
    fast_pcb_test_execute_at, last_torrent_completed_size
)
SELECT id, ip, port, torrent_id, last_report_progress, last_report_uploaded,
       tracking_uploaded_increase_total, rewind_counter, progress_difference_counter,
       first_time_seen, last_time_seen, downloader, ban_delay_window_end_at,
       fast_pcb_test_execute_at, last_torrent_completed_size
FROM src.pcb_address;

INSERT INTO main.pcb_range (
    id, ip_range, torrent_id, last_report_progress, last_report_uploaded,
    tracking_uploaded_increase_total, rewind_counter, progress_difference_counter,
    first_time_seen, last_time_seen, downloader, ban_delay_window_end_at,
    fast_pcb_test_execute_at, last_torrent_completed_size
)
SELECT id, ip_range, torrent_id, last_report_progress, last_report_uploaded,
       tracking_uploaded_increase_total, rewind_counter, progress_difference_counter,
       first_time_seen, last_time_seen, downloader, ban_delay_window_end_at,
       fast_pcb_test_execute_at, last_torrent_completed_size
FROM src.pcb_range;

DELETE FROM main.sqlite_sequence WHERE name IN ('pcb_address', 'pcb_range');
INSERT INTO main.sqlite_sequence (name, seq)
SELECT name, seq FROM src.sqlite_sequence WHERE name IN ('pcb_address', 'pcb_range');
