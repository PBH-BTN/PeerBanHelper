package com.ghostchu.peerbanhelper.databasent.mapper.java;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.databasent.dto.ClientAnalyseResult;
import com.ghostchu.peerbanhelper.databasent.dto.IPAddressTimeSeen;
import com.ghostchu.peerbanhelper.databasent.dto.IPAddressTotalTraffic;
import com.ghostchu.peerbanhelper.databasent.dto.TorrentCount;
import com.ghostchu.peerbanhelper.databasent.table.PeerRecordEntity;
import org.apache.ibatis.annotations.Param;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.InetAddress;
import java.time.OffsetDateTime;
import java.util.List;

public interface PeerRecordMapper extends BaseMapper<PeerRecordEntity> {
    long sessionBetween(@Param("downloader") @Nullable String downloader,
                        @Param("startAt") @NotNull OffsetDateTime startAt,
                        @Param("endAt") @NotNull OffsetDateTime endAt);

    IPAddressTotalTraffic queryAddressTotalTraffic(InetAddress address);

    IPAddressTimeSeen queryAddressTimeSeen(InetAddress address);

    @NotNull Page<PeerRecordEntity> queryAccessHistoryByIp(@NotNull Page<PeerRecordEntity> page, @Param("ip") @NotNull InetAddress ip, @Param("orderBySql") @NotNull String orderBySql);

    @NotNull Page<ClientAnalyseResult> queryClientAnalyse(@NotNull Page<ClientAnalyseResult> page, @Param("startAt") @NotNull OffsetDateTime startAt, @Param("endAt") @NotNull OffsetDateTime endAt, @Param("downloader") @Nullable String downloader, @Param("orderBySql") @NotNull String orderBySql);

    List<TorrentCount> countByTorrentIds(@Param("torrentIds") List<Long> torrentIds);

    List<String> getDistinctIps(@Param("start") java.time.OffsetDateTime start,
                                @Param("end") java.time.OffsetDateTime end,
                                @Param("downloader") String downloader);

    int upsert(@Param("e") PeerRecordEntity entity);
}
