package com.ghostchu.peerbanhelper.module;

import org.jetbrains.annotations.NotNull;
import org.tukaani.xz.check.Check;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;

public class CheckResults extends ArrayList<CheckResult> {

    public static CheckResults of(CheckResult... results) {
        CheckResults checkResults = new CheckResults();
        Collections.addAll(checkResults, results);
        return checkResults;
    }

    public static CheckResults of(Collection<CheckResult> results) {
        CheckResults checkResults = new CheckResults();
        checkResults.addAll(results);
        return checkResults;
    }

    /**
     * 获取最糟糕的 CheckResult 结果，如果一样糟糕，则获取 banDuration 更长一些的
     * @return 最糟糕的 CheckResult
     */
    public CheckResult worstest(){
        CheckResult worstest = null;
        for (CheckResult result : this) {
            if (worstest == null) {
                worstest = result;
            } else {
                if (result.action().getPriority() > worstest.action().getPriority()) {
                    worstest = result;
                } else if (result.action().getPriority() == worstest.action().getPriority()) {
                    if (result.duration() > worstest.duration()) {
                        worstest = result;
                    }
                }
            }
        }
        return worstest;
    }

    /**
     * 获取最糟糕的 CheckResult 结果，如果一样糟糕，则获取 banDuration 更长一些的
     * @param def 如果没有结果，则返回默认值
     * @return 最糟糕的 CheckResult
     */
    public CheckResult worstest(@NotNull CheckResult def){
        var worstest = worstest();
        return worstest != null ? worstest : def;
    }
}
