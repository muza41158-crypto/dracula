package ge.infernus;

import org.bukkit.plugin.java.JavaPlugin;

public final class InfernusPlugin extends JavaPlugin {
    @Override
    public void onEnable() {
        getLogger().info("INFERNUS enabled. Run /function infernus:start once.");
    }
}
