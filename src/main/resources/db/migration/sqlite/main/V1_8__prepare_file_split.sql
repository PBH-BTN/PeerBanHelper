CREATE TABLE pbh_file_split_state (
    file_name TEXT PRIMARY KEY NOT NULL,
    pair_id TEXT NOT NULL,
    state TEXT NOT NULL CHECK (state IN ('pending', 'creating', 'complete'))
);
INSERT INTO pbh_file_split_state VALUES ('peerbanhelper-pcb.db', lower(hex(randomblob(16))), 'pending');
INSERT INTO pbh_file_split_state VALUES ('peerbanhelper-peer.db', lower(hex(randomblob(16))), 'pending');
INSERT INTO pbh_file_split_state VALUES ('peerbanhelper-session.db', lower(hex(randomblob(16))), 'pending');
