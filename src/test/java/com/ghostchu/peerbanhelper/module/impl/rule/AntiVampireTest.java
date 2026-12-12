package com.ghostchu.peerbanhelper.module.impl.rule;

import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.PeerAction;
import org.bspfsystems.yamlconfiguration.configuration.ConfigurationSection;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class AntiVampireTest {
    @ParameterizedTest
    @CsvSource({
            "-XL0019-, , 0019",
            "-xl0020-, , 0020",
            ", Xunlei 0.0.1.9, 0019",
            ", Xunlei 0.0.2.0, 0020",
            ", Xunlei 0020, 0020",
            "-XL0020-, Xunlei 0019, 0020"
    })
    void reportsXunleiVersionAndOnlyBansWhileSeeding(String peerId, String client, String version) {
        var rule = spy(AntiVampire.class);
        var config = mock(ConfigurationSection.class);
        doReturn(config).when(rule).getConfig();
        when(config.getBoolean("presets.xunlei.enabled")).thenReturn(true);
        rule.reloadConfig();
        var peer = mock(Peer.class);
        when(peer.getPeerId()).thenReturn(peerId);
        when(peer.getClientName()).thenReturn(client);
        var torrent = mock(Torrent.class);
        var downloader = mock(Downloader.class);
        var task = mock(PipelineTask.class);

        var downloading = rule.shouldBanPeer(torrent, peer, downloader, task);
        assertEquals(PeerAction.NO_ACTION, downloading.action());
        assertEquals(true, downloading.structuredData().get("isXunlei" + version));

        when(torrent.isSeeding()).thenReturn(true);
        var seeding = rule.shouldBanPeer(torrent, peer, downloader, task);
        assertEquals(PeerAction.BAN, seeding.action());
        assertEquals(version, seeding.structuredData().get("xunleiType"));
        assertEquals("MODULE_ANTI_VAMPIRE_DESCRIPTION_XUNLEI_" + version + "_SEEDING", seeding.reason().getKey());
    }
}
