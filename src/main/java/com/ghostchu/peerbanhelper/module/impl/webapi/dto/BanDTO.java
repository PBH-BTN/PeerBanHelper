package com.ghostchu.peerbanhelper.module.impl.webapi.dto;

import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import com.ghostchu.peerbanhelper.web.openapi.ApiField;
import com.ghostchu.peerbanhelper.wrapper.BakedBanMetadata;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@AllArgsConstructor
@NoArgsConstructor
@Data
public final class BanDTO {
    @ApiField("Banned IP address in compressed form")
    private String address;
    @ApiField("Snapshot captured when the ban was applied")
    private BakedBanMetadata banMetadata;
    @ApiField(value = "Geolocation of the banned peer, if available", nullable = true)
    private IPGeoData ipGeoData;
}
