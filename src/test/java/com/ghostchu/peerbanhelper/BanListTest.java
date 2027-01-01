package com.ghostchu.peerbanhelper;

import com.ghostchu.peerbanhelper.wrapper.BanMetadata;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import inet.ipaddr.IPAddress;
import inet.ipaddr.IPAddressString;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BanListTest {
    private static BanMetadata sampleMetadata(String id) {
        BanMetadata metadata = new BanMetadata();
        metadata.setRandomId(id);
        metadata.setBanAt(OffsetDateTime.now());
        metadata.setUnbanAt(OffsetDateTime.now().plusHours(1));
        return metadata;
    }

    private static IPAddress parseIp(String ip) {
        return new IPAddressString(ip).getAddress();
    }

    @Test
    void addAllSkipsNullKeysAndNullValues() {
        BanList banList = new BanList();
        IPAddress validIp = parseIp("192.0.2.1");
        IPAddress nullValueIp = parseIp("192.0.2.2");
        BanMetadata validMeta = sampleMetadata("valid-1");

        Map<IPAddress, BanMetadata> input = new HashMap<>();
        input.put(validIp, validMeta);
        input.put(nullValueIp, null);
        input.put(null, sampleMetadata("null-key"));

        banList.addAll(input);

        assertEquals(1, banList.size());
        assertTrue(banList.contains(validIp));
        assertFalse(banList.contains(nullValueIp));
        assertEquals(validMeta, banList.get(validIp));
    }

    @Test
    void addIgnoresNullMetadata() {
        BanList banList = new BanList();
        PeerAddress address = new PeerAddress(
                "198.51.100.1", 6881,
                null, 0,
                null, 0,
                "198.51.100.1", parseIp("198.51.100.1").toPrefixBlock(), 6881,
                false, false
        );

        assertNull(banList.add(address, null));
        assertEquals(0, banList.size());
        assertFalse(banList.contains(address));
    }

    @Test
    void forEachAndToMapSkipInjectedNullValues() {
        BanList banList = new BanList();
        IPAddress validIp = parseIp("203.0.113.1");
        IPAddress nullIp = parseIp("203.0.113.2");
        BanMetadata validMeta = sampleMetadata("valid-2");

        banList.directAccess(true, trie -> {
            trie.put(validIp.toPrefixBlock(), validMeta);
            trie.put(nullIp.toPrefixBlock(), null);
        });

        Map<IPAddress, BanMetadata> seen = new HashMap<>();
        banList.forEach((ip, meta) -> {
            assertNotNull(meta);
            seen.put(ip, meta);
        });
        assertEquals(1, seen.size());
        assertEquals(validMeta, seen.get(validIp.toPrefixBlock()));

        Map<IPAddress, BanMetadata> map = banList.toMap();
        assertEquals(1, map.size());
        assertEquals(validMeta, map.get(validIp.toPrefixBlock()));
    }

    @Test
    void addIfAbsentInsertsWhenAbsentAndPreservesExistingMetadata() {
        BanList banList = new BanList();
        IPAddress ip = parseIp("198.51.100.10");
        PeerAddress address = new PeerAddress(
                "198.51.100.10", 6881,
                null, 0,
                null, 0,
                "198.51.100.10", ip.toPrefixBlock(), 6881,
                false, false
        );
        BanMetadata first = sampleMetadata("first");
        OffsetDateTime originalUnbanAt = first.getUnbanAt();
        BanMetadata second = sampleMetadata("second");
        second.setUnbanAt(originalUnbanAt.plusHours(5));

        assertNull(banList.addIfAbsent(address, first));
        assertEquals(1, banList.size());
        assertEquals(first, banList.get(address));

        BanMetadata existing = banList.addIfAbsent(address, second);
        assertEquals(first, existing);
        assertEquals(first, banList.get(address));
        assertEquals(originalUnbanAt, banList.get(address).getUnbanAt());
    }

    @Test
    void addIfAbsentReturnsExistingForContainingPrefix() {
        BanList banList = new BanList();
        IPAddress prefix = parseIp("203.0.113.0/24");
        BanMetadata prefixMeta = sampleMetadata("prefix");
        banList.addAll(Map.of(prefix, prefixMeta));

        IPAddress childIp = parseIp("203.0.113.42");
        PeerAddress childAddress = new PeerAddress(
                "203.0.113.42", 51413,
                null, 0,
                null, 0,
                "203.0.113.42", childIp.toPrefixBlock(), 51413,
                false, false
        );
        BanMetadata candidate = sampleMetadata("candidate");

        assertEquals(prefixMeta, banList.addIfAbsent(childAddress, candidate));
        assertEquals(1, banList.size());
        assertEquals(prefixMeta, banList.get(childAddress));
    }

    @Test
    void addIfAbsentIgnoresNullMetadata() {
        BanList banList = new BanList();
        PeerAddress address = new PeerAddress(
                "198.51.100.20", 6881,
                null, 0,
                null, 0,
                "198.51.100.20", parseIp("198.51.100.20").toPrefixBlock(), 6881,
                false, false
        );

        assertNull(banList.addIfAbsent(address, null));
        assertEquals(0, banList.size());
        assertFalse(banList.contains(address));
    }

    @Test
    void addOrReplaceIfUpgradesBanForDisconnectAndPreservesWhenPredicateFalse() {
        BanList banList = new BanList();
        IPAddress ip = parseIp("198.51.100.30");
        PeerAddress address = new PeerAddress(
                "198.51.100.30", 6881,
                null, 0,
                null, 0,
                "198.51.100.30", ip.toPrefixBlock(), 6881,
                false, false
        );
        BanMetadata disconnect = sampleMetadata("disconnect");
        disconnect.setBanForDisconnect(true);
        BanMetadata regularBan = sampleMetadata("regular");
        regularBan.setBanForDisconnect(false);
        regularBan.setUnbanAt(disconnect.getUnbanAt().plusHours(2));
        BanMetadata duplicateBan = sampleMetadata("duplicate");
        duplicateBan.setBanForDisconnect(false);
        duplicateBan.setUnbanAt(regularBan.getUnbanAt().plusHours(10));

        assertNull(banList.addOrReplaceIf(address, disconnect, existing -> false));
        assertEquals(disconnect, banList.get(address));

        // Upgrade BAN_FOR_DISCONNECT -> BAN atomically
        assertNull(banList.addOrReplaceIf(address, regularBan, existing -> existing.isBanForDisconnect() && !regularBan.isBanForDisconnect()));
        assertEquals(regularBan, banList.get(address));
        assertFalse(banList.get(address).isBanForDisconnect());

        // Ordinary duplicate is preserved
        assertEquals(regularBan, banList.addOrReplaceIf(address, duplicateBan, existing -> existing.isBanForDisconnect() && !duplicateBan.isBanForDisconnect()));
        assertEquals(regularBan, banList.get(address));

        // Explicit manual override replaces existing entry
        BanMetadata manualBan = sampleMetadata("manual");
        manualBan.setUnbanAt(regularBan.getUnbanAt().plusYears(100));
        assertNull(banList.addOrReplaceIf(address, manualBan, existing -> true));
        assertEquals(manualBan, banList.get(address));
    }
}
