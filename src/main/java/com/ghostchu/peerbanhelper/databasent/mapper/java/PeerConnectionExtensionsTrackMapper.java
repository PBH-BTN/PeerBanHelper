package com.ghostchu.peerbanhelper.databasent.mapper.java;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsTrackEntity;

public interface PeerConnectionExtensionsTrackMapper extends BaseMapper<PeerConnectionExtensionsTrackEntity> {
    void upsert(PeerConnectionExtensionsTrackEntity entity);
}
