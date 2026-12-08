package example.pbh;

import com.ghostchu.peerbanhelper.configuration.pf4j.PluginReadRoutes;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.peerbanhelper.web.wrapper.StdResp;
import io.javalin.http.Context;
import org.pf4j.Extension;
import org.pf4j.PluginWrapper;
import org.springframework.context.ApplicationContext;

import java.util.Map;
import java.util.function.Consumer;

@Extension
public final class DemoRoutes implements PluginReadRoutes {
    private final PluginWrapper wrapper;
    private final DemoStats stats;
    private final JavalinWebContainer web;

    public DemoRoutes(PluginWrapper wrapper, ApplicationContext pluginContext, JavalinWebContainer web) {
        this.wrapper = wrapper;
        this.stats = pluginContext.getBean(DemoStats.class);
        this.web = web;
    }

    @Override
    public Map<String, Consumer<Context>> readRoutes() {
        return Map.of("status", this::status);
    }

    private void status(Context ctx) {
        ctx.json(new StdResp(true, null, Map.of(
                "pluginId", wrapper.getPluginId(),
                "version", wrapper.getDescriptor().getVersion(),
                "locale", web.reqLocale(ctx),
                "matches", stats.matches())));
    }
}
