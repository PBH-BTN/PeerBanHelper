package example.pbh;

import com.ghostchu.peerbanhelper.configuration.pf4j.PBHPlugin;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import org.pf4j.PluginWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DemoPlugin extends PBHPlugin {
    private static final Logger LOG = LoggerFactory.getLogger(DemoPlugin.class);

    public DemoPlugin(PluginWrapper wrapper) {
        super(wrapper);
    }

    @Override
    public void start() {
        LOG.info("Starting {}", getWrapper().getPluginId());
    }

    @Override
    public void stop() {
        LOG.info("Stopping {}", getWrapper().getPluginId());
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
