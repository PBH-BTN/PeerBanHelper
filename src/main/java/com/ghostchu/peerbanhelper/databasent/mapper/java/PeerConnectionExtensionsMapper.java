package com.ghostchu.peerbanhelper.databasent.mapper.java;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsEntity;
import org.apache.ibatis.annotations.Param;
import org.jetbrains.annotations.NotNull;

public interface PeerConnectionExtensionsMapper extends BaseMapper<PeerConnectionExtensionsEntity> {
    int upsertMerge(@Param("e") @NotNull PeerConnectionExtensionsEntity entity);

    int upsertOverwrite(@Param("e") @NotNull PeerConnectionExtensionsEntity entity);
}
