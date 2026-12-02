package com.ghostchu.peerbanhelper.banpipeline.organ;

import com.ghostchu.peerbanhelper.DownloaderServerImpl;
import com.ghostchu.peerbanhelper.banpipeline.BanOrgan;
import com.ghostchu.peerbanhelper.banpipeline.BanOrganCallback;
import com.ghostchu.peerbanhelper.banpipeline.OrganLifeCycleStatus;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.banpipeline.data.CheckResultsBatch;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

public class UpdateSnapshotOrgan extends BanOrgan<CheckResultsBatch, CheckResultsBatch> {

    private final DownloaderServerImpl downloaderServer;
    private final Map<Downloader, List<DownloaderServerImpl.BanDetail>> snapshot;

    public UpdateSnapshotOrgan(Executor schedEnergy, Executor digestEnergy, @Nullable BanOrgan<?, CheckResultsBatch> in,
                               @Nullable BiConsumer<BanOrgan<CheckResultsBatch, CheckResultsBatch>, BanOrganCallback<CheckResultsBatch>> gastroscopy,
                               long maxDigestDuration, TimeUnit digestTimeUnit,
                               DownloaderServerImpl downloaderServer) {
        this.snapshot = new HashMap<>();
        this.downloaderServer = downloaderServer;
        super(schedEnergy, digestEnergy, in, gastroscopy, maxDigestDuration, digestTimeUnit);
    }

    @Override
    public void digest(CheckResultsBatch input, Consumer<CheckResultsBatch> outlet, PipelineTask<?> wrapper) {
        wrapper.setComment(false, "Updating peer snapshot for torrent: " + input.torrent().getId());
        var detail = new DownloaderServerImpl.BanDetail(input.torrent(), input.peer(), input.checkResult());
        synchronized (snapshot) {
            snapshot.computeIfAbsent(input.downloader(), ignored -> new ArrayList<>()).add(detail);
        }
        outlet.accept(input);
    }


    @Override
    public void endSession() {
        super.endSession();
        if (getStatus() == OrganLifeCycleStatus.DONE) {
            synchronized (snapshot) {
                downloaderServer.updateLivePeers(snapshot);
                snapshot.clear();
            }
        }
    }
}
