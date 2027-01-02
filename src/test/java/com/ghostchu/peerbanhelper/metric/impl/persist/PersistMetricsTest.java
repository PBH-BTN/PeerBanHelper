package com.ghostchu.peerbanhelper.metric.impl.persist;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.databasent.service.HistoryService;
import com.ghostchu.peerbanhelper.databasent.table.HistoryEntity;
import com.ghostchu.peerbanhelper.metric.impl.inmemory.InMemoryMetrics;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.*;

class PersistMetricsTest {
    @Test
    void retriesOnlyTheHistoryInsert() {
        var dao = mock(HistoryService.class);
        var memory = mock(InMemoryMetrics.class);
        var metrics = new PersistMetrics(dao, null, memory, null);
        var row = new HistoryEntity();
        when(dao.save(row)).thenThrow(new IllegalStateException("temporary")).thenReturn(false, true);
        try {
            metrics.saveHistory(row);
            verify(dao, times(3)).save(row);
            verifyNoInteractions(memory);
        } finally {
            Main.getEventBus().unregister(metrics);
            metrics.close();
        }
    }
}
