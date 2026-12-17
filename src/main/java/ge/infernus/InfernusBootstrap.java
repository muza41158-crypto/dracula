package ge.infernus;

import io.papermc.paper.plugin.bootstrap.BootstrapContext;
import io.papermc.paper.plugin.bootstrap.PluginBootstrap;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Objects;

/** Loads the datapack that is packed inside the jar. */
public final class InfernusBootstrap implements PluginBootstrap {
    @Override
    public void bootstrap(BootstrapContext context) {
        context.getLifecycleManager().registerEventHandler(LifecycleEvents.DATAPACK_DISCOVERY, event -> {
            try {
                URI uri = Objects.requireNonNull(
                        InfernusBootstrap.class.getResource("/infernus_datapack")).toURI();
                event.registrar().discoverPack(uri, "infernus",
                        pack -> pack.autoEnableOnServerStart(true));
            } catch (URISyntaxException | IOException e) {
                throw new RuntimeException("Could not load the INFERNUS datapack", e);
            }
        });
    }
}
