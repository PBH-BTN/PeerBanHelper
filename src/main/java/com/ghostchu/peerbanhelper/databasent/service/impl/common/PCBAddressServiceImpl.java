package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PCBAddressMapper;
import com.ghostchu.peerbanhelper.databasent.service.PCBAddressService;
import com.ghostchu.peerbanhelper.databasent.table.PCBAddressEntity;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.time.OffsetDateTime;
import java.util.List;

@Service
public class PCBAddressServiceImpl extends AbstractCanDirtyCommonService<PCBAddressMapper, PCBAddressEntity> implements PCBAddressService {

    public PCBAddressServiceImpl(TransactionTemplate transactionTemplate) {
        super(transactionTemplate);
    }

    @Override
    public List<PCBAddressEntity> fetchFromDatabase(@NotNull String torrentId, @NotNull String downloader) {
        return baseMapper.selectList(new LambdaQueryWrapper<PCBAddressEntity>()
                .eq(PCBAddressEntity::getTorrentId, torrentId)
                .eq(PCBAddressEntity::getDownloader, downloader));
    }

    @Override
    public PCBAddressEntity fetchFromDatabase(@NotNull String torrentId, @NotNull InetAddress ip, int port, @NotNull String downloader) {
        return baseMapper.selectOne(new LambdaQueryWrapper<PCBAddressEntity>()
                .eq(PCBAddressEntity::getTorrentId, torrentId)
                .eq(PCBAddressEntity::getIp, ip)
                .eq(PCBAddressEntity::getPort, port)
                .eq(PCBAddressEntity::getDownloader, downloader));
    }

    @Override
    public @Nullable OffsetDateTime findLatestFastPcbTestExecuteAt(@NotNull String torrentId, @NotNull InetAddress ip, @NotNull String downloader) {
        PCBAddressEntity entity = baseMapper.selectOne(new LambdaQueryWrapper<PCBAddressEntity>()
                .eq(PCBAddressEntity::getTorrentId, torrentId)
                .eq(PCBAddressEntity::getIp, ip)
                .eq(PCBAddressEntity::getDownloader, downloader)
                .gt(PCBAddressEntity::getFastPcbTestExecuteAt, TimeUtil.zeroOffsetDateTime)
                .orderByDesc(PCBAddressEntity::getFastPcbTestExecuteAt)
                .last("LIMIT 1"));
        return entity == null ? null : entity.getFastPcbTestExecuteAt();
    }

    @Override
    public int deleteEntry(@NotNull String torrentId, @NotNull InetAddress ip) {
        return baseMapper.delete(new LambdaQueryWrapper<PCBAddressEntity>()
                .eq(PCBAddressEntity::getTorrentId, torrentId)
                .eq(PCBAddressEntity::getIp, ip));
    }

    @Override
    public long cleanupDatabase(OffsetDateTime timestamp) {
        return splitBatchDelete(new LambdaQueryWrapper<PCBAddressEntity>().select(PCBAddressEntity::getId).lt(PCBAddressEntity::getLastTimeSeen, timestamp));
    }

    @Override
    public int upsert(@NotNull PCBAddressEntity pcbAddressEntity) {
        int changes = baseMapper.upsert(pcbAddressEntity);
        pcbAddressEntity.setDirty(false);
        return changes;
    }
}
