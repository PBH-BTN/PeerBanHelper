package com.ghostchu.peerbanhelper.util.iocache;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PBHCacheTest {
    @Test
    void closeAttemptsCurrentEntriesAfterPendingFailure() {
        var writes = new ArrayList<String>();
        var cache = new PBHCache<String, String>(10, null, null, false, false, false, entries -> {
            entries.forEach(pair -> writes.add(pair.getRight()));
            if (writes.size() == 1) throw new IllegalStateException("pending");
        });
        cache.put("a", "removed");
        cache.invalidate("a");
        cache.put("b", "current");
        assertEquals("pending", assertThrows(IllegalStateException.class, cache::close).getMessage());
        assertEquals(List.of("removed", "current"), writes);
    }
}
