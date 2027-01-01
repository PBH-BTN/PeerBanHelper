package com.ghostchu.peerbanhelper.banpipeline;

import com.ghostchu.peerbanhelper.DownloaderServerImpl;
import com.ghostchu.peerbanhelper.banpipeline.data.FetchedPeersBatch;
import com.ghostchu.peerbanhelper.banpipeline.organ.RunCheckModuleOrgan;
import com.ghostchu.peerbanhelper.banpipeline.organ.RunMonitorModuleOrgan;
import com.ghostchu.peerbanhelper.module.BatchMonitorFeatureModule;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.ModuleInvocation;
import com.ghostchu.peerbanhelper.module.ModuleManager;
import com.ghostchu.peerbanhelper.module.RuleFeatureModule;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import inet.ipaddr.IPAddressString;
import inet.ipaddr.format.util.DualIPv4v6Tries;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BanOrganCancellationTest {
    @Test
    void failedMonitorEvictionStillForwardsBatchToRules() {
        var cache = new PBHCache<Integer, Integer>(1, v -> v, _ -> { throw new IllegalStateException("rollback"); });
        cache.put(1, 1);
        var failing = mock(BatchMonitorFeatureModule.class);
        var healthy = mock(BatchMonitorFeatureModule.class);
        doAnswer(_ -> {
            cache.put(2, 2);
            return null;
        }).when(failing).onPeersRetrieved(any(), any(), anyList(), any());
        var modules = mock(ModuleManager.class);
        when(modules.getInvocations(BatchMonitorFeatureModule.class)).thenReturn(List.of(
                new ModuleInvocation<>(failing, "failing", null), new ModuleInvocation<>(healthy, "healthy", null)));
        var organ = new RunMonitorModuleOrgan(Runnable::run, Runnable::run, null, null, 1, TimeUnit.SECONDS, modules);
        var input = new FetchedPeersBatch(mock(Downloader.class), mock(Torrent.class), List.of(mock(Peer.class)));
        var forwarded = new java.util.ArrayList<FetchedPeersBatch>();
        var task = mock(PipelineTask.class);
        organ.digest(input, forwarded::add, task);
        verify(healthy).onPeersRetrieved(input.downloader(), input.torrent(), input.peers(), task);
        assertEquals(List.of(input), forwarded);
    }

    private static class Organ extends BanOrgan<Integer, Integer> {
        Organ(Executor scheduler, Executor worker, BanOrgan<?, Integer> upstream) {
            super(scheduler, worker, upstream, null, 60, TimeUnit.SECONDS);
        }

        @Override
        public void digest(Integer input, Consumer<Integer> output, PipelineTask<?> task) {
            output.accept(input);
        }
    }

    @Test
    void cancelledSessionsReleaseSharedSchedulerEvenWithUnfinishedTasks() throws Exception {
        var scheduler = Executors.newWorkStealingPool(2);
        try {
            for (int round = 0; round < 5; round++) {
                var head = new Organ(Runnable::run, Runnable::run, null);
                var started = new CountDownLatch(2);
                var exited = new CountDownLatch(2);
                Executor trackedScheduler = task -> scheduler.execute(() -> {
                    started.countDown();
                    try {
                        task.run();
                    } finally {
                        exited.countDown();
                    }
                });
                // Keep the loops alive with tasks that deliberately never complete.
                var first = new Organ(task -> {}, Runnable::run, head);
                var second = new Organ(task -> {}, Runnable::run, first);
                first.addMoreDigestingPrey(new PipelineTask<>(new CompletableFuture<>(), first, "stuck"));
                second.addMoreDigestingPrey(new PipelineTask<>(new CompletableFuture<>(), second, "stuck"));
                trackedScheduler.execute(first::waitForPrey);
                trackedScheduler.execute(second::waitForPrey);
                try {
                    assertTrue(started.await(2, TimeUnit.SECONDS));
                } finally {
                    second.endSession();
                }
                assertTrue(exited.await(2, TimeUnit.SECONDS));
                assertFalse(first.loopRunning.get());
                assertFalse(second.loopRunning.get());

                var nextHead = new Organ(Runnable::run, Runnable::run, null);
                nextHead.outlet.add(round);
                var next = new Organ(scheduler, Runnable::run, nextHead);
                try {
                    assertEquals(round, next.outlet.poll(2, TimeUnit.SECONDS));
                } finally {
                    next.endSession();
                }
            }
        } finally {
            scheduler.shutdownNow();
            assertTrue(scheduler.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void endingSessionUnblocksFullOutputQueue() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            var head = new Organ(Runnable::run, Runnable::run, null);
            head.outlet.add(99);
            var entered = new CountDownLatch(1);
            var finished = new CountDownLatch(1);
            var organ = new Organ(task -> {}, worker, head) {
                @Override
                public void digest(Integer input, Consumer<Integer> output, PipelineTask<?> task) {
                    entered.countDown();
                    try {
                        output.accept(input);
                    } finally {
                        finished.countDown();
                    }
                }
            };
            for (int i = 0; i < 64; i++) organ.outlet.add(i);
            var scheduler = Executors.newSingleThreadExecutor();
            try {
                var loop = scheduler.submit(organ::waitForPrey);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertFalse(finished.await(150, TimeUnit.MILLISECONDS));
                organ.endSession();
                assertTrue(finished.await(2, TimeUnit.SECONDS));
                loop.get(2, TimeUnit.SECONDS);
                assertEquals(64, organ.outlet.size());
            } finally {
                organ.endSession();
                scheduler.shutdownNow();
                assertTrue(scheduler.awaitTermination(2, TimeUnit.SECONDS));
            }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void endingRuleSessionInterruptsLockWaitAndSkipsFurtherChecks() throws Exception {
        var manager = mock(ModuleManager.class);
        var rule = mock(RuleFeatureModule.class);
        var lock = mock(ReentrantLock.class);
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw e;
            }
            return null;
        }).when(lock).lockInterruptibly();
        when(rule.getThreadLock()).thenReturn(lock);
        when(manager.getInvocations(RuleFeatureModule.class))
                .thenReturn(List.of(new ModuleInvocation<>(rule, "test", null)));
        var server = mock(DownloaderServerImpl.class);
        when(server.getIgnoreAddresses()).thenReturn(new DualIPv4v6Tries());
        var peer = mock(Peer.class);
        var address = mock(PeerAddress.class);
        when(address.getAddress()).thenReturn(new IPAddressString("192.0.2.1").getAddress());
        when(peer.getPeerAddress()).thenReturn(address);
        var input = new FetchedPeersBatch(mock(Downloader.class), mock(Torrent.class), List.of(peer));
        var organ = new RunCheckModuleOrgan(task -> {}, Runnable::run, null, null,
                60, TimeUnit.SECONDS, manager, null, server);
        try {
            organ.digest(input, result -> fail("Cancelled rule must not publish"),
                    new PipelineTask<>(null, organ, "test"));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            organ.endSession();
            assertTrue(interrupted.await(2, TimeUnit.SECONDS));
            organ.endSession();
            organ.digest(input, result -> fail("Ended session must not run"),
                    new PipelineTask<>(null, organ, "test"));
            verify(lock, times(1)).lockInterruptibly();
            verify(lock, never()).unlock();
            verify(rule, never()).shouldBanPeer(any(), any(), any(), any());
        } finally {
            organ.endSession();
        }
    }

    @Test
    void rejectedDispatchStillClearsLoopRunning() {
        var head = new Organ(Runnable::run, Runnable::run, null);
        head.outlet.add(1);
        var organ = new Organ(task -> {}, task -> {
            throw new RejectedExecutionException();
        }, head);
        assertThrows(RejectedExecutionException.class, organ::waitForPrey);
        assertFalse(organ.loopRunning.get());
    }
}
