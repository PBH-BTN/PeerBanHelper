package com.ghostchu.peerbanhelper.module.impl.webapi;

import static com.ghostchu.peerbanhelper.text.TextManager.tl;

import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.impl.webapi.body.EnabledConfigBody;
import com.ghostchu.peerbanhelper.module.impl.webapi.body.ExperimentPutBody;
import com.ghostchu.peerbanhelper.module.impl.webapi.dto.ExperimentRecordDTO;
import com.ghostchu.peerbanhelper.util.lab.Experiments;
import com.ghostchu.peerbanhelper.util.lab.Laboratory;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import com.ghostchu.peerbanhelper.web.openapi.ApiOperation;
import com.ghostchu.peerbanhelper.web.openapi.ApiParameter;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemaProvider;
import com.ghostchu.peerbanhelper.web.openapi.ApiSchemas;
import com.ghostchu.peerbanhelper.web.openapi.SchemaGenerator;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import com.google.gson.JsonObject;

import io.javalin.http.Context;

import lombok.extern.slf4j.Slf4j;

import org.jetbrains.annotations.NotNull;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public final class PBHLabController extends AbstractFeatureModule {

    private final JavalinWebContainer javalinWebContainer;
    private final Laboratory laboratory;

    public PBHLabController(JavalinWebContainer javalinWebContainer, Laboratory laboratory) {
        super();
        this.javalinWebContainer = javalinWebContainer;
        this.laboratory = laboratory;
    }

    @Override
    public boolean isConfigurable() {
        return false;
    }

    @Override
    public @NotNull String getName() {
        return "WebAPI - Laboratory";
    }

    @Override
    public @NotNull String getConfigName() {
        return "webapi-laboratory";
    }

    @Override
    public void onEnable() {
        javalinWebContainer
                .documentedRoutes()
                .post("/api/laboratory/config", this::handleConfig, Role.USER_WRITE)
                .get("/api/laboratory/config", this::handleConfigGet, Role.USER_WRITE)
                .get("/api/laboratory/experiments", this::handleExperiments, Role.USER_READ)
                .get(
                        "/api/laboratory/isExperimentActivated",
                        this::handleExperimentActivated,
                        Role.USER_READ)
                .put("/api/laboratory/experiment/{id}", this::handleExperimentSet, Role.USER_WRITE);
    }

    @ApiOperation(
            summary = "Read laboratory enablement",
            response = EnabledConfigBody.class,
            tag = "Laboratory")
    private void handleConfigGet(Context context) {
        context.json(new StdResp(true, null, new EnabledConfigBody(laboratory.isEnabled())));
    }

    @ApiOperation(
            summary = "Set laboratory enablement",
            response = Boolean.class,
            tag = "Laboratory",
            requestBody = EnabledConfigBody.class)
    private void handleConfig(Context context) {
        var configBody = context.bodyAsClass(EnabledConfigBody.class);
        laboratory.setEnabled(configBody.isEnabled());
        context.json(new StdResp(true, null, configBody.isEnabled()));
    }

    @ApiOperation(
            summary = "Override an experiment activation state",
            response = String.class,
            tag = "Laboratory",
            requestBody = ExperimentPutBody.class,
            description =
                    "status is a string: true or false forces the state; any other value restores"
                        + " the assigned default.")
    private void handleExperimentSet(@NotNull Context context) {
        var id = context.pathParam("id");
        var activated = context.bodyAsClass(ExperimentPutBody.class);
        Boolean bool = null;
        if ("true".equalsIgnoreCase(activated.getStatus())) {
            bool = true;
        } else if ("false".equalsIgnoreCase(activated.getStatus())) {
            bool = false;
        }
        laboratory.setExperimentActivated(id, bool);
        context.json(new StdResp(true, null, activated.getStatus()));
    }

    @ApiOperation(
            summary = "Read an experiment activation state",
            response = Boolean.class,
            nullablePayload = true,
            tag = "Laboratory",
            description = "Unknown identifiers return success=false and null data.",
            parameters = {
                @ApiParameter(
                        name = "id",
                        required = true,
                        description = "Experiment identifier.",
                        type = String.class)
            })
    private void handleExperimentActivated(@NotNull Context context) {
        var id = context.queryParam("id");
        for (Experiments value : Experiments.values()) {
            if (value.getExperiment().id().equalsIgnoreCase(id)) {
                context.json(new StdResp(true, null, laboratory.isExperimentActivated(value.getExperiment())));
                return;
            }
        }
        context.json(new StdResp(false, "Experiment not found", null));
    }

    @ApiOperation(
            summary = "List experiment states and assigned group",
            response = Object.class,
            tag = "Laboratory",
            responseSchema = HandleExperimentsResponseSchema.class)
    private void handleExperiments(@NotNull Context context) {
        List<ExperimentRecordDTO> availableExperiments = new ArrayList<>();
        for (Experiments value : Experiments.values()) {
            var record = new ExperimentRecordDTO(
                    value.getExperiment().id(),
                    laboratory.isExperimentActivated(value.getExperiment()),
                    value.getExperiment().group(),
                    tl(locale(context), value.getExperiment().title()),
                    tl(locale(context), value.getExperiment().description())
            );
            availableExperiments.add(record);
        }
        Map<String, Object> map = new HashMap<>();
        map.put("experiments", availableExperiments);
        map.put("mygroup", laboratory.getExperimentalGroup());
        map.put("labEnabled", laboratory.isEnabled());
        context.json(new StdResp(true, null, map));
    }

    @Override
    public void onDisable() {

    }


    private static final class HandleExperimentsResponseSchema implements ApiSchemaProvider {
        @Override
        public JsonObject schema(SchemaGenerator s) {
            return ApiSchemas.object(
                    "experiments",
                    ApiSchemas.array(s.schema(ExperimentRecordDTO.class)),
                    "mygroup",
                    ApiSchemas.type("integer"),
                    "labEnabled",
                    ApiSchemas.type("boolean"));
        }
    }
}
