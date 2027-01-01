package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerConnectionMetricsTrackMapper;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerConnectionMetricsTrackServiceImpl.CacheKey;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerConnectionMetricsTrackServiceImpl.Sample;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsTrackEntity;
import com.ghostchu.peerbanhelper.util.Pair;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class PeerConnectionMetricsTrackServiceImplTest {
    @Test
    void retriesFailedWritesButNeverReplaysCommittedSamples() throws Exception {
        var mapper = mock(PeerConnectionMetricsTrackMapper.class);
        var tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        var service = new PeerConnectionMetricsTrackServiceImpl(tx) {{
            baseMapper = mapper;
        }};
        try {
            var day = OffsetDateTime.parse("2026-12-31T00:00:00Z");
            var old = sample(day);
            var next = sample(day.plusDays(1));
            doThrow(new IllegalStateException()).doNothing().when(mapper).upsert(old.right.entity);
            assertThrows(IllegalStateException.class, () -> service.batchFlushDatabase(Stream.of(old)));
            service.batchFlushDatabase(Stream.of(old));
            service.batchFlushDatabase(Stream.of(old, next));
            service.batchFlushDatabase(Stream.of(next));
            verify(mapper, times(2)).upsert(old.right.entity);
            verify(mapper).upsert(next.right.entity);
        } finally {
            service.closeCache();
        }
    }

    private Pair<CacheKey, Sample> sample(OffsetDateTime day) {
        return new Pair<>(new CacheKey(day, "dl", 1L, "192.0.2.1", 6881),
                new Sample(new PeerConnectionMetricsTrackEntity().setTimeframeAt(day)));
    }
}
