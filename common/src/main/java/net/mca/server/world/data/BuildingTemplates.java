package net.mca.server.world.data;

import net.minecraft.block.Blocks;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 现成建筑模板表（chs.59）：每个 MCA 建筑类型对应一个**原版村庄结构**。
 * 全部用 `minecraft:village/plains/...` 里现成的模板——不需要额外素材、不存在版权问题，
 * 玩家不用自己盖房，`/mca-admin placeBuilding <类型>` 直接放一栋。
 */
public final class BuildingTemplates {
    /** 建筑类型 → 原版结构 id。 */
    public static final Map<String, String> TEMPLATES = new LinkedHashMap<>();

    static {
        TEMPLATES.put("house", "minecraft:village/plains/houses/plains_small_house_7");
        TEMPLATES.put("big_house", "minecraft:village/plains/houses/plains_big_house_1");
        TEMPLATES.put("farm_storage", "minecraft:village/plains/houses/plains_large_farm_1");
        TEMPLATES.put("pasture", "minecraft:village/plains/houses/plains_animal_pen_1");
        TEMPLATES.put("library", "minecraft:village/plains/houses/plains_library_1");
        TEMPLATES.put("blacksmith", "minecraft:village/plains/houses/plains_weaponsmith_1");
        TEMPLATES.put("armory", "minecraft:village/plains/houses/plains_armorer_house_1");
        TEMPLATES.put("mason", "minecraft:village/plains/houses/plains_masons_house_1");
        TEMPLATES.put("church", "minecraft:village/plains/houses/plains_temple_3");
        TEMPLATES.put("bookkeeper", "minecraft:village/plains/houses/plains_cartographer_1");
        TEMPLATES.put("cartographer", "minecraft:village/plains/houses/plains_cartographer_1");
        TEMPLATES.put("butcher", "minecraft:village/plains/houses/plains_butcher_shop_1");
        TEMPLATES.put("storage", "minecraft:village/plains/houses/plains_meeting_point_4");
        TEMPLATES.put("infirmary", "minecraft:village/plains/houses/plains_tannery_1");
        TEMPLATES.put("fishermans_hut", "minecraft:village/plains/houses/plains_fisher_cottage_1");
        TEMPLATES.put("fletcher", "minecraft:village/plains/houses/plains_fletcher_house_1");
        TEMPLATES.put("leatherworker", "minecraft:village/plains/houses/plains_tannery_1");
        TEMPLATES.put("shepherds_house", "minecraft:village/plains/houses/plains_shepherds_house_1");
        TEMPLATES.put("toolsmith", "minecraft:village/plains/houses/plains_tool_smith_1");
        TEMPLATES.put("weaponsmith", "minecraft:village/plains/houses/plains_weaponsmith_1");
        TEMPLATES.put("armorer", "minecraft:village/plains/houses/plains_armorer_house_1");
        TEMPLATES.put("bakery", "minecraft:village/plains/houses/plains_small_house_1");
        TEMPLATES.put("stable", "minecraft:village/plains/houses/plains_stable_1");
    }

    private BuildingTemplates() {
    }

    /** 在 origin 处放置该类型对应的原版结构，成功返回 true。 */
    public static boolean place(ServerWorld world, String type, BlockPos origin) {
        String template = TEMPLATES.get(type);
        if (template == null) {
            return false;
        }
        ServerCommandSource source = world.getServer().getCommandSource().withSilent();
        int result = world.getServer().getCommandManager().executeWithPrefix(source,
                "place template " + template + " " + origin.getX() + " " + origin.getY() + " " + origin.getZ());
        if (result == 0) {
            return false;
        }
        stripJigsaw(world, origin);
        return true;
    }

    /** 原版模板里的 jigsaw 拼接块直接摆出来会是紫方块，统一清掉。 */
    private static void stripJigsaw(ServerWorld world, BlockPos origin) {
        BlockPos.Mutable pos = new BlockPos.Mutable();
        for (int dx = -4; dx <= 36; dx++) {
            for (int dy = -4; dy <= 24; dy++) {
                for (int dz = -4; dz <= 36; dz++) {
                    pos.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    if (world.getBlockState(pos).isOf(Blocks.JIGSAW)) {
                        world.setBlockState(pos, Blocks.COBBLESTONE.getDefaultState());
                    }
                }
            }
        }
    }
}
