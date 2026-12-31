package com.ghostchu.peerbanhelper.databasent.driver.common.json;

import com.ghostchu.peerbanhelper.util.ipdb.IPGeoData;
import org.apache.ibatis.type.MappedTypes;

@MappedTypes({IPGeoData.class})
public class IPGeoDataJsonTypeHandler extends AbstractJsonTypeHandler<IPGeoData> {
    public IPGeoDataJsonTypeHandler() {
        super(IPGeoData.class, false);
    }
}
