package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerFlag;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.driver.common.InetTypeHandlerForwarder;
import com.ghostchu.peerbanhelper.databasent.driver.common.OffsetDateTimeTypeHandlerForwarder;
import com.ghostchu.peerbanhelper.databasent.driver.common.basic.BasicIPAddressTypeHandler;
import com.ghostchu.peerbanhelper.databasent.mapper.java.TrackedSwarmMapper;
import com.ghostchu.peerbanhelper.databasent.table.tmp.TrackedSwarmEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import inet.ipaddr.IPAddressString;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TrackedSwarmCleanupTest {

    private static TransactionTemplate noopTx() {
        var manager = new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, org.springframework.transaction.TransactionDefinition definition) {
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) {
            }

            @Override
            protected void doRollback(DefaultTransactionStatus status) {
            }
        };
        return new TransactionTemplate(manager);
    }

    private static TrackedSwarmMapper proxyMapper(
            java.util.function.Function<Wrapper<?>, List<TrackedSwarmEntity>> selectList,
            java.util.function.Function<Collection<?>, Integer> deleteByIds,
            java.util.function.Supplier<Long> selectCount) {
        return (TrackedSwarmMapper) Proxy.newProxyInstance(
                TrackedSwarmMapper.class.getClassLoader(),
                new Class<?>[]{TrackedSwarmMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "selectList" -> selectList.apply((Wrapper<?>) args[0]);
                    case "deleteByIds" -> deleteByIds.apply((Collection<?>) args[0]);
                    case "selectCount" -> selectCount.get();
                    case "upsert", "resetTable" -> null;
                    case "toString" -> "ProxyTrackedSwarmMapper";
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    @SuppressWarnings("unchecked")
    private static PBHCache<TrackedSwarmServiceImpl.CacheKey, TrackedSwarmEntity> getCache(TrackedSwarmServiceImpl service) throws Exception {
        Field f = TrackedSwarmServiceImpl.class.getDeclaredField("cache");
        f.setAccessible(true);
        return (PBHCache<TrackedSwarmServiceImpl.CacheKey, TrackedSwarmEntity>) f.get(service);
    }

    @Test
    void cleanupPreservesPurgedCountWhenLaterBatchFails() throws Exception {
        var mybatisConfig = new MybatisConfiguration();
        mybatisConfig.getTypeHandlerRegistry().register(new InetTypeHandlerForwarder());
        mybatisConfig.getTypeHandlerRegistry().register(new BasicIPAddressTypeHandler());
        mybatisConfig.getTypeHandlerRegistry().register(new OffsetDateTimeTypeHandlerForwarder());
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(mybatisConfig, ""), TrackedSwarmEntity.class);
        var batch = new AtomicInteger(0);
        var mapper = proxyMapper(
                _ -> {
                    int n = batch.incrementAndGet();
                    if (n == 1) {
                        var e = new TrackedSwarmEntity();
                        e.setId(1L);
                        return List.of(e);
                    }
                    throw new IllegalStateException("simulated db error on batch " + n);
                },
                ids -> ids.size(),
                () -> 10L
        );

        var service = new TrackedSwarmServiceImpl(noopTx()) {
            {
                this.baseMapper = mapper;
            }
        };

        assertThrows(IllegalStateException.class, () -> service.cleanup(OffsetDateTime.now()));
        assertEquals(2, batch.get());
        // 10 remaining rows + 1 committed deleted row from batch 1
        assertEquals(11L, service.getTotalTrackedCount());
    }

    @Test
    void resetDropsUnflushedChangesAndCountersSurviveAResetByThePeer() throws Exception {
        var mapper = mock(TrackedSwarmMapper.class);
        var service = new TrackedSwarmServiceImpl(noopTx()) {{
            this.baseMapper = mapper;
        }};
        var cache = getCache(service);
        var key = new TrackedSwarmServiceImpl.CacheKey("192.0.2.1", 6881, "hash", "dl");
        var ip = new IPAddressString(key.ip()).getAddress();
        var peer = mock(Peer.class);
        when(peer.getPeerAddress()).thenReturn(new PeerAddress(key.ip(), 6881, null, 0, null, 0,
                key.ip(), ip, 6881, false, false));
        var downloader = mock(Downloader.class);
        var torrent = mock(Torrent.class);
        when(downloader.getId()).thenReturn("dl");
        when(torrent.getHash()).thenReturn("hash");
        var current = new TrackedSwarmEntity();
        current.setUploaded(100);
        current.setUploadedOffset(100);
        cache.put(key, current);
        when(peer.getUploaded()).thenReturn(150L);
        service.syncPeers(downloader, torrent, peer);
        when(peer.getUploaded()).thenReturn(20L);
        service.syncPeers(downloader, torrent, peer);
        service.flushAll();
        verify(mapper).upsert(argThat(row -> row.getUploaded() == 170 && row.getUploadedOffset() == 20));
        when(peer.getUploaded()).thenReturn(30L);
        service.syncPeers(downloader, torrent, peer);
        service.resetTable();
        service.closeCache();
        verify(mapper).resetTable();
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void syncPeersRefreshesStaleLastTimeSeenWithoutOtherChanges() throws Exception {
        var service = new TrackedSwarmServiceImpl(noopTx());
        var cache = getCache(service);
        var ip = InetAddress.getByName("1.2.3.4");
        var peerAddress = new PeerAddress("1.2.3.4", 12345, "1.2.3.4");
        Field addrField = PeerAddress.class.getDeclaredField("address");
        addrField.setAccessible(true);
        addrField.set(peerAddress, new IPAddressString("1.2.3.4").getAddress().toPrefixBlock());
        var flags = new PeerFlag("D");

        var downloader = (Downloader) Proxy.newProxyInstance(
                Downloader.class.getClassLoader(),
                new Class<?>[]{Downloader.class},
                (proxy, method, args) -> "getId".equals(method.getName()) ? "dl1" : null
        );
        var torrent = (Torrent) Proxy.newProxyInstance(
                Torrent.class.getClassLoader(),
                new Class<?>[]{Torrent.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getHash" -> "hash1";
                    case "isPrivate" -> false;
                    case "getSize" -> 100L;
                    case "getProgress" -> 0.5;
                    default -> null;
                }
        );
        var peer = (Peer) Proxy.newProxyInstance(
                Peer.class.getClassLoader(),
                new Class<?>[]{Peer.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPeerAddress" -> peerAddress;
                    case "getPeerId" -> "-qB4600-";
                    case "getClientName" -> "qBittorrent";
                    case "getProgress" -> 0.5;
                    case "getUploaded", "getDownloaded", "getUploadSpeed", "getDownloadSpeed" -> 0L;
                    case "getFlags" -> flags;
                    case "getExtensions" -> List.of();
                    default -> null;
                }
        );

        var key = new TrackedSwarmServiceImpl.CacheKey(peerAddress.getAddress().toCompressedString(), peerAddress.getPort(), "hash1", "dl1");
        OffsetDateTime recent = OffsetDateTime.now().minusMinutes(5);
        var entity = new TrackedSwarmEntity(
                1L, ip, 12345, "hash1", false, 100L, "dl1", 0.5,
                "-qB4600-", "qBittorrent", 0.5, 0, 0, 0, 0, 0, 0,
                flags.getLtStdString(), recent, recent, 0, 0, List.of()
        );
        entity.setDirty(false);
        cache.compute(key, () -> entity, _ -> null);

        // Recent timestamp with no field changes should stay clean
        service.syncPeers(downloader, torrent, peer);
        assertFalse(entity.isDirty());
        assertEquals(recent, entity.getLastTimeSeen());

        // Stale timestamp (> 1h) with no field changes should refresh lastTimeSeen and mark dirty
        OffsetDateTime stale = OffsetDateTime.now().minusHours(2);
        entity.setLastTimeSeen(stale);
        entity.setDirty(false);

        service.syncPeers(downloader, torrent, peer);
        assertTrue(entity.isDirty());
        assertTrue(entity.getLastTimeSeen().isAfter(stale));
    }
}
