package com.ghostchu.peerbanhelper.module.impl.rule;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.util.rule.ModuleMatchCache;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import com.ghostchu.peerbanhelper.wrapper.StructuredData;
import org.bspfsystems.yamlconfiguration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class IPBlackListTest {
    @Test
    void portRuleIsIndependentOfCachedIpResult() throws Exception {
        var config = new YamlConfiguration();
        config.set("ports", List.of(6881));
        var rule = spy(new IPBlackList());
        var cache = new ModuleMatchCache();
        Main.getEventBus().unregister(cache);
        doReturn(config).when(rule).getConfig();
        doReturn(cache).when(rule).getCache();
        rule.reloadModule();

        var peer = mock(Peer.class);
        var torrent = mock(Torrent.class);
        var downloader = mock(Downloader.class);
        var task = mock(PipelineTask.class);
        String ip = "192.0.2.1";
        var blocked = new PeerAddress(ip, 6881, ip);
        var allowed = new PeerAddress(ip, 6882, ip);
        when(peer.getPeerAddress()).thenReturn(blocked);
        assertEquals(PeerAction.BAN, rule.shouldBanPeer(torrent, peer, downloader, task).action());
        assertEquals(0, cache.CACHE_POOL.size());

        cache.readCache(rule, ip, () -> rule.pass(StructuredData.create()), true);
        assertEquals(PeerAction.BAN, rule.shouldBanPeer(torrent, peer, downloader, task).action());
        when(peer.getPeerAddress()).thenReturn(allowed);
        assertEquals(PeerAction.NO_ACTION, rule.shouldBanPeer(torrent, peer, downloader, task).action());
    }
}
