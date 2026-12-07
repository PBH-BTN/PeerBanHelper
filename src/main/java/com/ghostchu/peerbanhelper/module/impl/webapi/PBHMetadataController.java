package com.ghostchu.peerbanhelper.module.impl.webapi;

import com.ghostchu.peerbanhelper.BuildMeta;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.ModuleManagerImpl;
import com.ghostchu.peerbanhelper.module.ModuleStatusType;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.ModuleRecordDTO;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.openapi.ApiOperation;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemaProvider;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemas;
import com.ghostchu.peerbanhelper.web.openapi.SchemaGenerator;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.google.gson.JsonObject;

import io.javalin.http.Context;

import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

@Component
public final class PBHMetadataController extends AbstractFeatureModule {
    @Autowired
    private JavalinWebContainer webContainer;
    @Autowired
    private BuildMeta buildMeta;
    @Autowired
    private ModuleManagerImpl moduleManager;

    @Override
    public boolean isConfigurable() {
        return false;
    }

    @Override
    public @NotNull String getName() {
        return "WebAPI - Metadata";
    }

    @Override
    public @NotNull String getConfigName() {
        return "webapi-metadata";
    }

    @Override
    public void onEnable() {
        webContainer
                .documentedRoutes()
                .get("/api/metadata/manifest", this::handleManifest, Role.ANYONE);
    }

    @ApiOperation(
            summary = "Read version, enabled modules and installation metadata",
            response = Object.class,
            tag = "System",
            responseSchema = HandleManifestResponseSchema.class)
    private void handleManifest(Context ctx) {
        Map<String, Object> data = new HashMap<>();
        data.put("version", buildMeta);
        //if (webContainer.isContextAuthorized(ctx) == JavalinWebContainer.TokenAuthResult.SUCCESS) {
        data.put("modules", moduleManager.getModules().stream()
                .filter(module -> module.getModuleStatus().getType() == ModuleStatusType.ENABLED)
                .map(f -> new ModuleRecordDTO(f.getClass().getName(), f.getConfigName())).toList());
        // } else {
        //     data.put("modules", Collections.emptyList());
        // }
        data.put("installationId", Main.getMainConfig().getString("installation-id", "not-initialized"));
        data.put("analytics", Main.getMainConfig().getBoolean("privacy.analytics"));
        ctx.json(new StdResp(true, null, data));
    }

    @Override
    public void onDisable() {

    }


    private static final class HandleManifestResponseSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator s) {
            return ApiSchemas.object(
                    "version",
                    s.schema(BuildMeta.class),
                    "modules",
                    ApiSchemas.array(s.schema(ModuleRecordDTO.class)),
                    "installationId",
                    ApiSchemas.type("string"),
                    "analytics",
                    ApiSchemas.type("boolean"));
        }
    }
}
