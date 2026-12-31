package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerConnectionExtensionsMapper;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionExtensionsService;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsEntity;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsTrackEntity;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.PeerConnectionExtensionsDTO;
import com.ghostchu.peerbanhelper.text.Lang;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Service
@Slf4j
public class PeerConnectionExtensionsServiceImpl extends AbstractCommonService<PeerConnectionExtensionsMapper, PeerConnectionExtensionsEntity> implements PeerConnectionExtensionsService {

    public PeerConnectionExtensionsServiceImpl(@NotNull TransactionTemplate transactionTemplate) {
        super(transactionTemplate);
    }

    @Override
    public List<PeerConnectionExtensionsDTO> getExtensionsSince(@NotNull OffsetDateTime sinceAt, @NotNull OffsetDateTime untilAt, @Nullable String downloader) {
        LambdaQueryWrapper<PeerConnectionExtensionsEntity> wrapper = new LambdaQueryWrapper<PeerConnectionExtensionsEntity>()
                .between(PeerConnectionExtensionsEntity::getTimeframeAt, sinceAt, untilAt);
        if (downloader != null && !downloader.isBlank()) {
            wrapper.eq(PeerConnectionExtensionsEntity::getDownloader, downloader);
        }
        var entities = baseMapper.selectList(wrapper);

        Map<Long, PeerConnectionExtensionsDTO> mergedMap = new HashMap<>();
        for (PeerConnectionExtensionsEntity entity : entities) {
            long key = entity.getTimeframeAt().toInstant().toEpochMilli();
            PeerConnectionExtensionsDTO dto = mergedMap.computeIfAbsent(key, k -> new PeerConnectionExtensionsDTO(k, new LinkedHashMap<>()));
            dto.getExtensions().merge(entity.getExtension(), entity.getSupportCounter(), Long::sum);
        }

        List<PeerConnectionExtensionsDTO> result = new ArrayList<>(mergedMap.values());
        result.sort((a, b) -> Long.compare(b.getKey(), a.getKey()));
        return result;
    }

    @Override
    public void saveAggregating(@NotNull List<PeerConnectionExtensionsEntity> buffer, boolean overwrite) {
        for (PeerConnectionExtensionsEntity entity : buffer) {
            PeerConnectionExtensionsEntity entityInDb = baseMapper.selectOne(new LambdaQueryWrapper<PeerConnectionExtensionsEntity>()
                    .eq(PeerConnectionExtensionsEntity::getTimeframeAt, entity.getTimeframeAt())
                    .eq(PeerConnectionExtensionsEntity::getDownloader, entity.getDownloader())
                    .eq(PeerConnectionExtensionsEntity::getExtension, entity.getExtension()));
            if (entityInDb != null) {
                if (overwrite) {
                    entity.setId(entityInDb.getId());
                    entityInDb = entity;
                } else {
                    entityInDb.merge(entity);
                }
            } else {
                entityInDb = entity;
            }
            baseMapper.insertOrUpdate(entityInDb);
        }
    }

    @Override
    public List<PeerConnectionExtensionsEntity> aggregating(@NotNull List<PeerConnectionExtensionsTrackEntity> fullPeerSessions) {
        Map<AggregationKey, PeerConnectionExtensionsEntity> bufferMap = new LinkedHashMap<>();
        for (PeerConnectionExtensionsTrackEntity trackEntity : fullPeerSessions) {
            String ext = trackEntity.getExtension();
            if (ext == null || ext.isBlank()) {
                continue;
            }
            AggregationKey key = new AggregationKey(trackEntity.getTimeframeAt().toInstant(), trackEntity.getDownloader(), ext);
            PeerConnectionExtensionsEntity entity = bufferMap.computeIfAbsent(key, k -> {
                PeerConnectionExtensionsEntity created = new PeerConnectionExtensionsEntity();
                created.setTimeframeAt(OffsetDateTime.ofInstant(k.timeframeAt(), ZoneId.systemDefault()));
                created.setDownloader(k.downloader());
                created.setExtension(k.extension());
                created.setSupportCounter(0L);
                return created;
            });
            entity.setSupportCounter(entity.getSupportCounter() + 1);
        }
        return new ArrayList<>(bufferMap.values());
    }

    @Override
    public void removeOutdatedData(OffsetDateTime beforeAt) {
        log.info(tlUI(Lang.CONNECTION_METRICS_SERVICE_CLEANING_UP));
        long deleted = splitBatchDelete(new LambdaQueryWrapper<PeerConnectionExtensionsEntity>()
                .le(PeerConnectionExtensionsEntity::getTimeframeAt, beforeAt));
        log.info(tlUI(Lang.CONNECTION_METRICS_SERVICE_CLEANED_UP, deleted));
    }

    private record AggregationKey(Instant timeframeAt, String downloader, String extension) {
    }
}
