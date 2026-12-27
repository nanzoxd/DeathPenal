package com.relique.deathpanel;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

public final class DeathPanelPlugin extends JavaPlugin {
    private DeathPanel panel;

    @Override
    public void onEnable() {
        panel = new DeathPanel(this);
        panel.start();
    }

    @Override
    public void onDisable() {
        if (panel != null) panel.stop();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1 || !args[0].equalsIgnoreCase("reload")) return false;
        panel.start();
        sender.sendMessage("§aDeathPanel reloaded.");
        return true;
    }
}
