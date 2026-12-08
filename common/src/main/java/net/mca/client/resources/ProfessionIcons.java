package net.mca.client.resources;

import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;

import java.util.HashMap;
import java.util.Map;

public class ProfessionIcons {
    public static final Map<String, ItemStack> ICONS = new HashMap<>();

    static {
        ICONS.put(null, Items.APPLE.getDefaultStack());
        ICONS.put("nitwit", Items.FLOWER_POT.getDefaultStack());
        ICONS.put("armorer", Items.BLAST_FURNACE.getDefaultStack());
        ICONS.put("butcher", Items.SMOKER.getDefaultStack());
        ICONS.put("cartographer", Items.CARTOGRAPHY_TABLE.getDefaultStack());
        ICONS.put("cleric", Items.BREWING_STAND.getDefaultStack());
        ICONS.put("farmer", Items.COMPOSTER.getDefaultStack());
        ICONS.put("fisherman", Items.BARREL.getDefaultStack());
        ICONS.put("fletcher", Items.FLETCHING_TABLE.getDefaultStack());
        ICONS.put("leatherworker", Items.CAULDRON.getDefaultStack());
        ICONS.put("librarian", Items.LECTERN.getDefaultStack());
        ICONS.put("mason", Items.STONECUTTER.getDefaultStack());
        ICONS.put("shepherd", Items.LOOM.getDefaultStack());
        ICONS.put("toolsmith", Items.SMITHING_TABLE.getDefaultStack());
        ICONS.put("weaponsmith", Items.GRINDSTONE.getDefaultStack());

        ICONS.put("mca.warrior", Items.IRON_SWORD.getDefaultStack());
        ICONS.put("mca.doctor", Items.GOLDEN_APPLE.getDefaultStack());
        ICONS.put("mca.alchemist", Items.BREWING_STAND.getDefaultStack());
        ICONS.put("mca.occultist", Items.AMETHYST_SHARD.getDefaultStack());
        ICONS.put("mca.miner", Items.IRON_PICKAXE.getDefaultStack());
    }
}
