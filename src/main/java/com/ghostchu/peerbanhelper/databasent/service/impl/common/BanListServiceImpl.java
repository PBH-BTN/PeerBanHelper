package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.ghostchu.peerbanhelper.BanList;
import com.ghostchu.peerbanhelper.databasent.mapper.java.BanListMapper;
import com.ghostchu.peerbanhelper.databasent.service.BanListService;
import com.ghostchu.peerbanhelper.databasent.table.BanListEntity;
import com.ghostchu.peerbanhelper.util.IPAddressUtil;
import com.ghostchu.peerbanhelper.util.json.JsonUtil;
import com.ghostchu.peerbanhelper.wrapper.BanMetadata;
import inet.ipaddr.IPAddress;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class BanListServiceImpl extends AbstractCommonService<BanListMapper, BanListEntity> implements BanListService {

    public BanListServiceImpl(@NotNull TransactionTemplate transactionTemplate) {
        super(transactionTemplate);
    }

    @Override
    public @NotNull Map<IPAddress, BanMetadata> readBanList() {
        Map<IPAddress, BanMetadata> map = new HashMap<>();
        try {
            List<BanListEntity> entities = baseMapper.selectList(null);
            for (BanListEntity e : entities) {
                if (e == null || e.getAddress() == null || e.getAddress().isBlank()
                        || e.getMetadata() == null || e.getMetadata().isBlank()) {
                    log.warn("Skipping invalid stored banlist entry: {}", e);
                    continue;
                }
                try {
                    IPAddress address = IPAddressUtil.getIPAddress(e.getAddress());
                    BanMetadata metadata = JsonUtil.tiny().fromJson(e.getMetadata(), BanMetadata.class);
                    if (address == null || metadata == null) {
                        log.warn("Skipping null deserialized banlist entry for address: {}", e.getAddress());
                        continue;
                    }
                    map.put(address, metadata);
                } catch (Exception ex) { // 可能因为 BanMetadata 有变动这里的数据会反序列化失败
                    log.warn("Unable to deserialize stored banlist entry for address {}, skipping...", e.getAddress(), ex);
                }
            }
        } catch (Exception e) {
            log.error("Unable to read stored banlist, skipping...", e);
        }
        return map;
    }

    @Override
    public int saveBanList(@NotNull BanList banlist) {
        List<BanListEntity> entityList = new ArrayList<>();
        banlist.forEach((key, value) -> {
            if (key == null || value == null) {
                log.warn("Skipping null banlist entry while saving: key={}, value={}", key, value);
                return;
            }
            entityList.add(new BanListEntity(key.toCompressedString(), JsonUtil.tiny().toJson(value)));
        });
        Integer integer = transactionTemplate.execute(_ -> {
            baseMapper.delete(null);
            if (entityList.isEmpty()) {
                return 0;
            }
            baseMapper.insert(entityList);
            return entityList.size();
        });
        if (integer == null) {
            return 0;
        }
        return integer;
    }
}
