package com.ghostchu.peerbanhelper.module.impl.webapi;

import com.ghostchu.peerbanhelper.module.impl.webapi.PBHBanController.BanFilters;
import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import com.ghostchu.peerbanhelper.wrapper.BakedBanMetadata;
import com.ghostchu.peerbanhelper.wrapper.PeerWrapper;
import io.javalin.http.Context;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PBHBanControllerTest {
    @Test
    void combinesLocalizedReasonAndPeerFieldsWithoutSearchingOtherFields() {
        var ctx = mock(Context.class);
        when(ctx.queryParam("reason")).thenReturn(" 进度 ");
        when(ctx.queryParam("clientName")).thenReturn("qBIT");
        when(ctx.queryParam("peerId")).thenReturn("-qb5");
        var filters = new BanFilters(ctx);
        var ban = new BakedBanMetadata();
        ban.setDescription("进度异常");
        assertFalse(filters.matchesMetadata(ban));
        var peer = new PeerWrapper();
        ban.setPeer(peer);
        peer.setClientName("qBittorrent 5");
        peer.setId("-QB5000-");
        assertTrue(filters.matchesMetadata(ban));
        peer.setId(null);
        assertFalse(filters.matchesMetadata(ban));
        peer.setId("-QB5000-");
        peer.setClientName("Transmission");
        assertFalse(filters.matchesMetadata(ban));
        peer.setClientName("qBittorrent 5");
        ban.setRule("进度异常");
        ban.setDescription("其他原因");
        assertFalse(filters.matchesMetadata(ban));
    }

    @Test
    void matchesCountryNameOrIsoAndCityAndExactAsn() {
        var geo = new IPGeoData();
        geo.setCountry(new IPGeoData.CountryData("中国", "CN"));
        geo.setCity(new IPGeoData.CityData("上海市", null, null, null, null));
        var ctx = mock(Context.class);
        when(ctx.queryParam("country")).thenReturn("cn");
        when(ctx.queryParam("city")).thenReturn("上海");
        when(ctx.queryParam("asn")).thenReturn("AS64500");
        assertFalse(new BanFilters(ctx).matchesGeo(geo));
        geo.setAs(new IPGeoData.ASData(64500L, null, null, null));
        assertTrue(new BanFilters(ctx).matchesGeo(geo));
        when(ctx.queryParam("country")).thenReturn("US");
        assertFalse(new BanFilters(ctx).matchesGeo(geo));
        when(ctx.queryParam("country")).thenReturn("中国");
        when(ctx.queryParam("asn")).thenReturn("64500");
        assertTrue(new BanFilters(ctx).matchesGeo(geo));
        when(ctx.queryParam("asn")).thenReturn("6450");
        assertFalse(new BanFilters(ctx).matchesGeo(geo));
        when(ctx.queryParam("asn")).thenReturn(" ");
        when(ctx.queryParam("city")).thenReturn("北京");
        assertFalse(new BanFilters(ctx).matchesGeo(geo));
        assertFalse(new BanFilters(ctx).matchesGeo(null));
    }

    @Test
    void emptyFiltersKeepEntriesWithMissingData() {
        var filters = new BanFilters(mock(Context.class));
        assertTrue(filters.matchesMetadata(new BakedBanMetadata()));
        assertTrue(filters.matchesGeo(null));
    }
}
