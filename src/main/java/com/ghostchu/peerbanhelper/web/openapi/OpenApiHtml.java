package com.ghostchu.peerbanhelper.web.openapi;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

public final class OpenApiHtml {
    private static final Gson HTML_SAFE_JSON = new GsonBuilder().serializeNulls().create();
    private static final String ASSET_DIRECTORY =
            "/META-INF/resources/webjars/swagger-ui/" + swaggerUiVersion() + "/";
    private static final String STYLESHEET = asset("swagger-ui.css");
    private static final String SCRIPT = asset("swagger-ui-bundle.js");
    private static final String NOTICES = asset("swagger-ui-bundle.js.LICENSE.txt");

    private OpenApiHtml() {
    }

    public static String render(JsonObject document) {
        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>PeerBanHelper API</title>
                  <style>body { margin: 0; }
                %s
                  </style>
                </head>
                <body>
                  <main id="swagger-ui"></main>
                  <script type="application/json" id="openapi-spec">%s</script>
                  <!-- Swagger UI notices
                %s
                  -->
                  <script>
                %s
                  </script>
                  <script>
                    // Swagger UI resolves internal refs against a URL, even with an embedded spec.
                    const referenceBase = /^https?:$/.test(location.protocol)
                      ? "" : "https://openapi.invalid/peerbanhelper.json";
                    SwaggerUIBundle({
                      dom_id: "#swagger-ui",
                      spec: JSON.parse(document.getElementById("openapi-spec").textContent),
                      plugins: [() => ({
                        statePlugins: { spec: { wrapActions: {
                          updateUrl: original => url => original(url || referenceBase)
                        } } }
                      })],
                      deepLinking: true,
                      filter: true,
                      showExtensions: true,
                      supportedSubmitMethods: [],
                      validatorUrl: null
                    });
                  </script>
                </body>
                </html>
                """.formatted(STYLESHEET, HTML_SAFE_JSON.toJson(document), NOTICES, SCRIPT);
    }

    private static String swaggerUiVersion() {
        var properties = new Properties();
        try (var source = resource("/META-INF/maven/org.webjars/swagger-ui/pom.properties")) {
            properties.load(source);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String version = properties.getProperty("version");
        if (version == null) {
            throw new IllegalStateException("Swagger UI WebJar has no version in its Maven metadata.");
        }
        return version;
    }

    private static String asset(String name) {
        try (var source = resource(ASSET_DIRECTORY + name)) {
            return new String(source.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static InputStream resource(String path) {
        var source = OpenApiHtml.class.getResourceAsStream(path);
        if (source == null) {
            throw new IllegalStateException("Missing Swagger UI resource " + path);
        }
        return source;
    }
}
