ALTER TABLE rule_sub_info ALTER COLUMN enabled TYPE BOOLEAN USING (enabled != 0);
ALTER TABLE tracked_swarm ALTER COLUMN torrent_is_private DROP NOT NULL;
ALTER TABLE alert ALTER COLUMN title TYPE TEXT;
ALTER TABLE history ALTER COLUMN rule_name TYPE TEXT;
ALTER TABLE rule_sub_info ALTER COLUMN sub_url TYPE TEXT;
