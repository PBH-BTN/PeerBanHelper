package com.ghostchu.peerbanhelper.databasent.mapper.java;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ghostchu.peerbanhelper.databasent.table.MetadataEntity;
import org.apache.ibatis.annotations.Param;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public interface MetadataMapper extends BaseMapper<MetadataEntity> {
    int upsert(@Param("k") @NotNull String key, @Param("v") @Nullable String value);
}
