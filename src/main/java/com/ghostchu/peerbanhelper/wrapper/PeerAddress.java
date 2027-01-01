package com.ghostchu.peerbanhelper.wrapper;

import com.ghostchu.peerbanhelper.util.IPAddressUtil;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import inet.ipaddr.IPAddress;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;

import java.io.Serializable;
import java.util.Objects;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Slf4j
public final class PeerAddress implements Comparable<PeerAddress>, Serializable {

    @ApiField(value = "Original downloader-reported IP address", nullable = true)
    private String downloaderRawIp;
    @ApiField(value = "Original downloader-reported port", nullable = true)
    private Integer downloaderRawPort;

    @ApiField(value = "Decoded Teredo client IP, if available", nullable = true)
    private String teredoClientIp;
    @ApiField("Decoded Teredo client UDP port")
    private int teredoClientUdpPort;

    @ApiField(value = "Translated NAT client IP, if available", nullable = true)
    private String nattedClientIp;
    @ApiField("Translated NAT client port")
    private int nattedClientPort;


    @ApiField("Effective peer IP address")
    private String ip;

    private transient IPAddress address;
    /**
     * 端口可能为 0 （代表未设置）
     */
    @ApiField("Effective peer port, or zero when unspecified")
    private int port;

    @ApiField("Whether NAT translation was applied")
    private boolean natTranslated;
    @ApiField("Whether Teredo translation was applied")
    private boolean teredoTranslated;

    public PeerAddress(String ip, int port, String rawIp) {
        this.ip = ip;
        this.downloaderRawIp = rawIp;
        this.downloaderRawPort = port;
        this.port = port;
    }

    public IPAddress getAddress() {
        if (address == null) {
            address = IPAddressUtil.getIPAddress(ip).toPrefixBlock();
        }
        return address;
    }

    public PeerAddress snapshot() {
        return new PeerAddress(downloaderRawIp, downloaderRawPort, teredoClientIp, teredoClientUdpPort,
                nattedClientIp, nattedClientPort, ip, getAddress(), port, natTranslated, teredoTranslated);
    }

    public PeerAddress applyNat(String nattedIp, int nattedPort) {
        this.ip = nattedIp;
        this.port = nattedPort;
        this.nattedClientIp = nattedIp;
        this.nattedClientPort = nattedPort;
        this.natTranslated = true;
        this.address = null; // clear cached address
        return this;
    }

    public PeerAddress applyTeredo(String teredoIp, int teredoPort) {
        this.ip = teredoIp;
        this.port = teredoPort;
        this.teredoClientIp = teredoIp;
        this.teredoClientUdpPort = teredoPort;
        this.teredoTranslated = true;
        this.address = null; // clear cached address;
        return this;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof PeerAddress that)) return false;
        return port == that.port && Objects.equals(downloaderRawIp, that.downloaderRawIp) && Objects.equals(downloaderRawPort, that.downloaderRawPort) && Objects.equals(ip, that.ip) && Objects.equals(address, that.address);
    }

    @Override
    public int hashCode() {
        return Objects.hash(downloaderRawIp, downloaderRawPort, ip, address, port);
    }

    @Override
    public int compareTo(@NonNull PeerAddress o) {
        // downloaderRaw, then ip, then port
        int cmp = downloaderRawIp.compareTo(o.downloaderRawIp);
        if (cmp != 0) return cmp;
        cmp = Integer.compare(downloaderRawPort, o.downloaderRawPort);
        if (cmp != 0) return cmp;
        cmp = ip.compareTo(o.ip);
        if (cmp != 0) return cmp;
        return Integer.compare(port, o.port);
    }

    @Deprecated(forRemoval = true)
    public void setAddress(IPAddress address) {
        throw new IllegalStateException("This field is cached, use clearAddressCache() to clear the cache instead.");
    }

    public void clearAddressCache() {
        this.address = null;
    }
}
