package com.ghostchu.peerbanhelper.databasent.mapper.java;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsEntity;
import org.apache.ibatis.annotations.Param;
import org.jetbrains.annotations.NotNull;

public interface PeerConnectionMetricsMapper extends BaseMapper<PeerConnectionMetricsEntity> {
    int upsertMerge(@Param("e") @NotNull PeerConnectionMetricsEntity entity);

    int upsertOverwrite(@Param("e") @NotNull PeerConnectionMetricsEntity entity);
}
