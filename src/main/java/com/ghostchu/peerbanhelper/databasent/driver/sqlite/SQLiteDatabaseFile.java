package com.ghostchu.peerbanhelper.databasent.driver.sqlite;

public enum SQLiteDatabaseFile {
    MAIN("peerbanhelper-nt.db", "main"),
    PROGRESS_CHEAT_BLOCKER("peerbanhelper-pcb.db", "pcb"),
    PEER_RECORDING("peerbanhelper-peer.db", "peer"),
    SESSION_ANALYSE("peerbanhelper-session.db", "session");

    final String filename;
    final String directory;

    SQLiteDatabaseFile(String filename, String directory) {
        this.filename = filename;
        this.directory = directory;
    }

    static SQLiteDatabaseFile of(Class<?> entity) {
        var split = entity.getAnnotation(SplitDatabase.class);
        return split == null ? MAIN : split.database();
    }
}
