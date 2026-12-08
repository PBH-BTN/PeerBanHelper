package com.ghostchu.peerbanhelper.util.query;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

// 让前端开心的东西
@AllArgsConstructor
@NoArgsConstructor
@Data
public class PBHPage<T> {
    @ApiField(value = "One-based page number", required = true)
    private long page;
    @ApiField(value = "Page size used for pagination", required = true)
    private long size;
    @ApiField(value = "Total matching results across all pages", required = true)
    private long total;
    @ApiField(value = "Results on this page", required = true)
    private List<T> results;

    public static <T> PBHPage<T> from(IPage<T> page) {
        return new PBHPage<>(
                page.getCurrent(),
                page.getSize(),
                page.getTotal(),
                page.getRecords()
        );
    }
}
