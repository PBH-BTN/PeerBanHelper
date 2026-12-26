package com.ghostchu.peerbanhelper.databasent.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsEntity;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsTrackEntity;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.PeerConnectionExtensionsDTO;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.OffsetDateTime;
import java.util.List;

public interface PeerConnectionExtensionsService extends IService<PeerConnectionExtensionsEntity> {

    List<PeerConnectionExtensionsDTO> getExtensionsSince(@NotNull OffsetDateTime sinceAt, @NotNull OffsetDateTime untilAt, @Nullable String downloader);

    void saveAggregating(@NotNull List<PeerConnectionExtensionsEntity> buffer, boolean overwrite);

    List<PeerConnectionExtensionsEntity> aggregating(@NotNull List<PeerConnectionExtensionsTrackEntity> fullPeerSessions);

    void removeOutdatedData(OffsetDateTime beforeAt);
}
