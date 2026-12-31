package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.query.QueryChainWrapper;
import com.baomidou.mybatisplus.extension.kotlin.KtQueryChainWrapper;
import com.baomidou.mybatisplus.extension.kotlin.KtQueryWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.ghostchu.peerbanhelper.databasent.service.CommonService;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
public class AbstractCommonService<M extends BaseMapper<T>, T> extends ServiceImpl<M, T> implements CommonService<T> {
    private static final String LAST_LIMIT = "LIMIT 200";
    final TransactionTemplate transactionTemplate;

    public AbstractCommonService(@NotNull TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    protected static @Nullable String stripNul(@Nullable String value) {
        if (value == null || value.indexOf('\0') < 0) {
            return value;
        }
        return value.replace("\u0000", "");
    }

    @NotNull
    public TransactionTemplate getTransactionTemplate() {
        return transactionTemplate;
    }

    public long splitBatchDelete(@NotNull QueryWrapper<T> wrapper) {
        return splitBatchDelete0(wrapper.last(LAST_LIMIT));
    }

    public long splitBatchDelete(@NotNull QueryChainWrapper<T> wrapper) {
        return splitBatchDelete0(wrapper.last(LAST_LIMIT));
    }

    public long splitBatchDelete(@NotNull KtQueryWrapper<T> wrapper) {
        return splitBatchDelete0(wrapper.last(LAST_LIMIT));
    }

    public long splitBatchDelete(@NotNull KtQueryChainWrapper<T> wrapper) {
        return splitBatchDelete0(wrapper.last(LAST_LIMIT));
    }

    public long splitBatchDelete(@NotNull LambdaQueryWrapper<T> wrapper) {
        return splitBatchDelete0(wrapper.last(LAST_LIMIT));
    }

    public long splitBatchDelete(@NotNull LambdaQueryChainWrapper<T> wrapper) {
        return splitBatchDelete0(wrapper.last(LAST_LIMIT));
    }

    private long splitBatchDelete0(@NotNull Wrapper<T> wrapper) {
        long deleted = 0;
        int lastDeleted;
        do {
            lastDeleted = transactionTemplate.execute(_ -> {
                var list = baseMapper.selectList(wrapper);
                return list.isEmpty() ? 0 : baseMapper.deleteByIds(list);
            });
            deleted += lastDeleted;
            log.debug("[SpiltBatchDelete] Deleted {} so far.", deleted);
        } while (lastDeleted > 0);
        log.debug("[SpiltBatchDelete] Deleted {} total.", deleted);
        return deleted;
    }

}
