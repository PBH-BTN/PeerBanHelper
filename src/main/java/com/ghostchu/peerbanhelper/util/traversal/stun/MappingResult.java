package com.ghostchu.peerbanhelper.util.traversal.stun;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

public record MappingResult(InetSocketAddress interAddress, InetSocketAddress outerAddress) {
    public void checkReachable() throws IOException {
        try (var local = new Socket()) {
            local.connect(interAddress, 1000);
        }
        if (!interAddress.equals(outerAddress)) {
            try (var mapped = new Socket()) {
                mapped.connect(outerAddress, 3000);
            }
        }
    }
}
