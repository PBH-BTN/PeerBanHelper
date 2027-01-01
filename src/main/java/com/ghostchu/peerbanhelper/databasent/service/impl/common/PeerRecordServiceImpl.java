package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.databasent.dto.ClientAnalyseResult;
import com.ghostchu.peerbanhelper.databasent.dto.IPAddressSummary;
import com.ghostchu.peerbanhelper.databasent.dto.IPAddressTimeSeen;
import com.ghostchu.peerbanhelper.databasent.dto.IPAddressTotalTraffic;
import com.ghostchu.peerbanhelper.databasent.dto.TorrentCount;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerRecordMapper;
import com.ghostchu.peerbanhelper.databasent.service.PeerRecordService;
import com.ghostchu.peerbanhelper.databasent.service.TorrentService;
import com.ghostchu.peerbanhelper.databasent.table.PeerRecordEntity;
import com.ghostchu.peerbanhelper.databasent.table.TorrentEntity;
import com.ghostchu.peerbanhelper.util.helpstatus.CanDirty;
import com.ghostchu.peerbanhelper.util.ipdb.IPDBManager;
import com.ghostchu.peerbanhelper.util.query.Orderable;
import com.ghostchu.peerbanhelper.util.query.Pageable;
import com.ghostchu.peerbanhelper.wrapper.PeerWrapper;
import com.ghostchu.peerbanhelper.wrapper.TorrentWrapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.ghostchu.peerbanhelper.util.TimeUtil.zeroOffsetDateTime;

@Slf4j
@Service
public class PeerRecordServiceImpl extends AbstractCommonService<PeerRecordMapper, PeerRecordEntity> implements PeerRecordService {
    @Autowired
    private TorrentService torrentDao;
    @Autowired
    private IPDBManager ipdbManager;

    public PeerRecordServiceImpl(@NotNull TransactionTemplate transactionTemplate) {
        super(transactionTemplate);
    }

    @Override
    public List<PeerRecordEntity> getRecordsBetween(OffsetDateTime start, OffsetDateTime end, String downloader) {
        return baseMapper.selectList(new LambdaQueryWrapper<PeerRecordEntity>()
                .ge(PeerRecordEntity::getFirstTimeSeen, start)
                .le(PeerRecordEntity::getLastTimeSeen, end)
                .eq(downloader != null, PeerRecordEntity::getDownloader, downloader));
    }

    @Override
    public void flushToDatabase(PeerRecordCachingEntire t) {
        var torrent = t.torrent;
        var peer = t.peer;
        var downloader = t.downloader;
        var timestamp = t.timestamp;
        TorrentEntity torrentEntity = torrentDao.createIfNotExists(new TorrentEntity(
                null,
                torrent.getHash(),
                torrent.getName(),
                torrent.getSize(),
                torrent.isPrivateTorrent()
        ));
        InetAddress inet = peer.getAddress().getAddress().toInetAddress();
        var lazyLoader = ipdbManager.queryIPDB(inet).geoData();
        var peerGeoIp = lazyLoader.get();
        baseMapper.upsert(new PeerRecordEntity(
                null,
                inet,
                peer.toPeerAddress().getPort(),
                torrentEntity.getId(),
                downloader,
                peer.getId() != null && peer.getId().length() > 8 ? peer.getId().substring(0, 8) : peer.getId(),
                peer.getClientName(),
                peer.getUploaded(),
                peer.getUploaded(),
                peer.getUploadSpeed(),
                peer.getDownloaded(),
                peer.getDownloaded(),
                peer.getDownloadSpeed(),
                peer.getFlags(),
                timestamp,
                timestamp,
                peerGeoIp,
                peer.getExtensions()
        ));
    }

    @Override
    public long sessionBetween(@Nullable String downloader, @NotNull OffsetDateTime startAt, @NotNull OffsetDateTime endAt) {
        // 从 startAt 到 endAt，每天的开始时间戳
        return baseMapper.sessionBetween(downloader, startAt, endAt);
    }


    @Override
    public Page<PeerRecordEntity> getPendingSubmitPeerRecords(@NotNull Pageable pageable, @NotNull OffsetDateTime afterThan) {
        return baseMapper.selectPage(pageable.toPage(),
                new LambdaQueryWrapper<PeerRecordEntity>().gt(PeerRecordEntity::getLastTimeSeen, afterThan)
                        .or()
                        .isNull(PeerRecordEntity::getLastTimeSeen)
                        .orderByAsc(PeerRecordEntity::getLastTimeSeen)
        );
    }

    @Override
    public long countRecordsByIp(@NotNull InetAddress inetAddress) {
        return baseMapper.selectCount(new LambdaQueryWrapper<PeerRecordEntity>().eq(PeerRecordEntity::getAddress, inetAddress));
    }

    @Override
    public IPAddressTotalTraffic queryAddressTotalTraffic(@NotNull InetAddress inet) {
        IPAddressTotalTraffic traffic = baseMapper.queryAddressTotalTraffic(inet);
        if (traffic == null) {
            traffic = new IPAddressTotalTraffic();
            traffic.setTotalUploaded(-1);
            traffic.setTotalDownloaded(-1);
        }
        return traffic;
    }

    @Override
    public IPAddressTimeSeen queryAddressTimeSeen(@NotNull InetAddress inet) {
        IPAddressTimeSeen timeSeen = baseMapper.queryAddressTimeSeen(inet);
        if (timeSeen == null) {
            timeSeen = new IPAddressTimeSeen();
            timeSeen.setFirstTimeSeen(zeroOffsetDateTime);
            timeSeen.setLastTimeSeen(zeroOffsetDateTime);
        }
        return timeSeen;
    }

    @Override
    public IPAddressSummary queryAddressSummary(@NotNull InetAddress inet) {
        IPAddressSummary summary = baseMapper.queryAddressSummary(inet);
        if (summary == null) {
            return new IPAddressSummary(0, -1, -1, zeroOffsetDateTime, zeroOffsetDateTime);
        }
        return summary;
    }

    @Override
    public @NotNull Page<PeerRecordEntity> queryAccessHistoryByIp(@NotNull Page<PeerRecordEntity> page, @NotNull InetAddress ip, @NotNull Orderable orderable) {
        return baseMapper.queryAccessHistoryByIp(page, ip, orderable.generateOrderBy());
    }

    @Override
    public @NotNull Page<ClientAnalyseResult> queryClientAnalyse(@NotNull Page<ClientAnalyseResult> page, @NotNull OffsetDateTime startAt, @NotNull OffsetDateTime endAt, @Nullable String downloader, @NotNull String orderBySql) {
        if (!page.searchCount()) {
            return baseMapper.queryClientAnalyse(page, startAt, endAt, downloader, orderBySql);
        }
        long total = baseMapper.countClientAnalyse(startAt, endAt, downloader);
        page.setTotal(total);
        if (total == 0) {
            page.setRecords(Collections.emptyList());
            return page;
        }
        page.setSearchCount(false);
        try {
            return baseMapper.queryClientAnalyse(page, startAt, endAt, downloader, orderBySql);
        } finally {
            page.setSearchCount(true);
        }
    }

    @Override
    public long countRecordsByTorrentId(Long id) {
        return baseMapper.selectCount(new LambdaQueryWrapper<PeerRecordEntity>().eq(PeerRecordEntity::getTorrentId, id));
    }

    @Override
    public @NotNull Page<PeerRecordEntity> queryAccessHistoryByTorrentId(@NotNull Page<PeerRecordEntity> page, @NotNull Long id, @NotNull Orderable orderable) {
        return baseMapper.selectPage(page, orderable.apply(new QueryWrapper<PeerRecordEntity>().eq("torrent_id", id)));
    }

    @Override
    public Map<Long, Long> countByTorrentIds(@NotNull List<Long> torrentIds) {
        if (torrentIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<TorrentCount> counts = baseMapper.countByTorrentIds(torrentIds);
        return counts.stream().collect(Collectors.toMap(TorrentCount::getTorrentId, TorrentCount::getCount));
    }

    @Override
    public List<String> getDistinctIps(@NotNull OffsetDateTime startAt, @NotNull OffsetDateTime endAt, @Nullable String downloader) {
        return baseMapper.getDistinctIps(startAt, endAt, downloader);
    }

    @Override
    public long cleanup(@NotNull OffsetDateTime before) {
        return splitBatchDelete(new LambdaQueryWrapper<PeerRecordEntity>()
                .select(PeerRecordEntity::getId)
                .lt(PeerRecordEntity::getLastTimeSeen, before));
    }

    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class PeerRecordCachingEntire implements CanDirty {
        public PeerRecordCachingEntire snapshot() {
            // Wrappers are owned by this observation and replaced as a pair, never mutated.
            return new PeerRecordCachingEntire(timestamp, downloader, torrent, peer, dirty);
        }

        private OffsetDateTime timestamp;
        private String downloader;
        private TorrentWrapper torrent;
        private PeerWrapper peer;
        private boolean dirty;
    }

}
