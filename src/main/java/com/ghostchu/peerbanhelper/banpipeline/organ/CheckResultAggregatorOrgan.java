package com.ghostchu.peerbanhelper.banpipeline.organ;

import com.ghostchu.peerbanhelper.banpipeline.BanOrgan;
import com.ghostchu.peerbanhelper.banpipeline.BanOrganCallback;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.banpipeline.data.CheckResultBatch;
import com.ghostchu.peerbanhelper.banpipeline.data.CheckResultsBatch;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.CheckResults;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 按照 Downloader, Torrent, Peer 聚合所有的 CheckResult
 */
public final class CheckResultAggregatorOrgan extends BanOrgan<CheckResultBatch, CheckResultsBatch> {
    private record Group(Downloader downloader, Torrent torrent, Peer peer) {}

    private record Pending(CheckResultsBatch batch, Consumer<CheckResultsBatch> outlet) {}

    private final Map<Group, Pending> buffer;

    public CheckResultAggregatorOrgan(Executor schedEnergy, Executor digestEnergy, @Nullable BanOrgan<?, CheckResultBatch> in,
                                      @Nullable BiConsumer<BanOrgan<CheckResultBatch, CheckResultsBatch>, BanOrganCallback<CheckResultBatch>> gastroscopy,
                                      long maxDigestDuration, TimeUnit digestTimeUnit) {
        // 父类构造时即可调度首个任务。
        this.buffer = new HashMap<>();
        super(schedEnergy, digestEnergy, in, gastroscopy, maxDigestDuration, digestTimeUnit);
    }

    @Override
    public synchronized void digest(CheckResultBatch input, Consumer<CheckResultsBatch> outlet, PipelineTask<?> wrapper) {
        var group = new Group(input.downloader(), input.torrent(), input.peer());
        var pending = buffer.computeIfAbsent(group, key -> new Pending(
                new CheckResultsBatch(key.downloader(), key.torrent(), key.peer(), new CheckResults()), outlet));
        pending.batch().checkResult().add(input.checkResult());
    }

    @Override
    protected synchronized void finishDigestion() {
        try {
            buffer.values().forEach(pending -> pending.outlet().accept(pending.batch()));
        } finally {
            buffer.clear();
        }
    }
}
