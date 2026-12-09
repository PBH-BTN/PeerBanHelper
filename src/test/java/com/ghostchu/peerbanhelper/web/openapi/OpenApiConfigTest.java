package com.ghostchu.peerbanhelper.web.openapi;

import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.Role;
import io.javalin.security.Roles;
import org.bspfsystems.yamlconfiguration.file.YamlConfiguration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mockStatic;

class OpenApiConfigTest {
    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = {false, true})
    void registersDocumentationOnlyWhenExplicitlyEnabled(Boolean enabled) {
        var config = new YamlConfiguration();
        if (enabled != null) {
            config.set("server.enable-openapi", enabled);
        }
        try (var main = mockStatic(Main.class, RETURNS_DEEP_STUBS)) {
            main.when(Main::getMainConfig).thenReturn(config);
            var container = new JavalinWebContainer();
            container.setupJavalin();
            try {
                var endpoints = container.getJavalin().unsafe.internalRouter.allHttpHandlers().stream()
                        .map(parsed -> parsed.endpoint)
                        .filter(endpoint -> Set.of("/openapi.json", "/openapi.html").contains(endpoint.path))
                        .toList();
                assertEquals(Boolean.TRUE.equals(enabled) ? 2 : 0, endpoints.size());
                endpoints.forEach(endpoint -> assertEquals(Set.of(Role.USER_READ), endpoint.metadata(Roles.class).getRoles()));
            } finally {
                container.getJavalin().stop();
            }
        }
    }
}
