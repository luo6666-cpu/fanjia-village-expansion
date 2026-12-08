package net.mca.server.world.data;

import net.minecraft.block.BlockState;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;

/** 把蓝图方块精确映射到"村民需要拿在手里、亲手放下去"的那个物品。 */
final class MaterialItem {
    private MaterialItem() {}

    static Item required(BlockState state) {
        Item direct = state.getBlock().asItem();
        if (direct != Items.AIR && direct != null) return direct;
        return Items.STONE;
    }

    static boolean matches(ItemStack stack, Item required) {
        if (stack == null || stack.isEmpty()) return false;
        if (stack.isOf(required)) return true;
        // 同类木料/羊毛可互换（用 ItemStack.isIn 判定标签）。
        ItemStack requiredStack = new ItemStack(required);
        if (requiredStack.isIn(ItemTags.PLANKS) && stack.isIn(ItemTags.PLANKS)) return true;
        if (requiredStack.isIn(ItemTags.LOGS) && stack.isIn(ItemTags.LOGS)) return true;
        if (requiredStack.isIn(ItemTags.WOOL) && stack.isIn(ItemTags.WOOL)) return true;
        return false;
    }

    static String name(Item item) {
        return Registries.ITEM.getId(item).toString();
    }
}
