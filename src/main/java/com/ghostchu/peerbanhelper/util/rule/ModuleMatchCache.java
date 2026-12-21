package com.ghostchu.peerbanhelper.util.rule;

import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.event.btn.BtnRuleUpdateEvent;
import com.ghostchu.peerbanhelper.module.AbstractRuleFeatureModule;
import com.ghostchu.peerbanhelper.module.CheckResult;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.module.RuleFeatureModule;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.eventbus.Subscribe;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;

@Component
@Slf4j
public class ModuleMatchCache {
    public final Cache<String, CheckResult> CACHE_POOL = CacheBuilder
            .newBuilder()
            .maximumWeight(ExternalSwitch.parseLong("pbh.moduleMatchCache.weight", 5000L))
            .weigher((key, value) -> {
//                if (value == AbstractRuleFeatureModule.HANDSHAKING_CHECK_RESULT
//                        || value == AbstractRuleFeatureModule.TEAPOT_CHECK_RESULT
//                        || value == AbstractRuleFeatureModule.OK_CHECK_RESULT) {
//                    return 1;
//                }
                return 5;
            })
            .softValues()
            .expireAfterAccess(Duration.ofMillis(ExternalSwitch.parseLong("pbh.modulematchcache.timeout", 600000)))
            .build();

    public ModuleMatchCache() {
        Main.getEventBus().register(this);
    }

    public CheckResult readCache(RuleFeatureModule module, String cacheKey, Callable<CheckResult> resultSupplier, boolean writeCache) {
        String _cacheKey = module.getConfigName() + '@' + cacheKey;
        if (writeCache) {
            try {
                return CACHE_POOL.get(_cacheKey, resultSupplier);
            } catch (ExecutionException e) {
                log.error("Unable to get cache value from cache, the resultSupplier throws unexpected exception", e);
                return null;
            }
        } else {
            return CACHE_POOL.getIfPresent(_cacheKey);
        }
    }

    // 只缓存 NO_ACTION 的结果，其他结果不缓存
    public CheckResult readCacheButWritePassOnly(RuleFeatureModule module, String cacheKey, Callable<CheckResult> resultSupplier,
                                                 boolean writeCache, boolean persistResult) {
        String _cacheKey = module.getConfigName() + '@' + cacheKey;
        var cached = CACHE_POOL.getIfPresent(_cacheKey);
        if (cached == null) {
            try {
                cached = resultSupplier.call();
            } catch (Exception e) {
                log.warn("Unable to compute result", e);
            }
        }
        boolean saveToCache = false;
        if (writeCache && cached != null) {
            if (persistResult) {
                saveToCache = true;

            } else if (cached.action() == PeerAction.NO_ACTION
                    || cached.action() == PeerAction.SKIP_ENFORCE
                    || cached.action() == PeerAction.SKIP_PERMISSIVE) {
                saveToCache = true;
            }
        }
        if (saveToCache) {
            CACHE_POOL.put(_cacheKey, cached);
        }
        return cached;

    }

    @Subscribe
    public void onBtnRuleUpdated(BtnRuleUpdateEvent event) {
        CACHE_POOL.invalidateAll();
    }

    public void invalidateAll() {
        CACHE_POOL.invalidateAll();
    }
}
