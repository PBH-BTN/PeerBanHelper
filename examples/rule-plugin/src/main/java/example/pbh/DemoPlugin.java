package example.pbh;

import com.ghostchu.peerbanhelper.configuration.pf4j.PBHPlugin;
import com.ghostchu.peerbanhelper.configuration.pf4j.menu.PBHPluginMenu;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import org.jetbrains.annotations.NotNull;
import org.pf4j.PluginWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

public final class DemoPlugin extends PBHPlugin {
    private static final Logger LOG = LoggerFactory.getLogger(DemoPlugin.class);

    private final String pluginId;

    public DemoPlugin(PluginWrapper wrapper) {
        this.pluginId = wrapper.getPluginId();
    }

    @Override
    public void start() {
        LOG.info("Starting {}", pluginId);
    }

    @Override
    public void stop() {
        LOG.info("Stopping {}", pluginId);
    }

    @Override
    public @NotNull List<PBHPluginMenu> getPluginMenu() {
        return List.of();
    }

    @Override
    public TranslationComponent getPluginDisplayName() {
        return new TranslationComponent("Demo client rule");
    }

    @Override
    public TranslationComponent getPluginDescription() {
        return new TranslationComponent("Matches a synthetic client and reports its match count.");
    }
}
