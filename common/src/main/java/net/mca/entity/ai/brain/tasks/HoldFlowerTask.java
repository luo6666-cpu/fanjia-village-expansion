package net.mca.entity.ai.brain.tasks;

import com.google.common.collect.ImmutableMap;
import net.mca.entity.VillagerEntityMCA;
import net.minecraft.entity.ai.brain.task.MultiTickTask;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;

/**
 * chs.204：哀悼时手里拿一朵**背包里真实存在**的花。
 *
 * <p>原来的 {@link HoldItemTask} 是 {@code setStackInHand(hand, new ItemStack(TULIP))} ——
 * 凭空生成一朵郁金香。配合"哀悼冷却只在序列末尾才记"的缺陷，村民会无限重进哀悼、
 * 每次都生成一朵花（用户看到"花一直刷新"）。
 * 现在：只从背包里取真花，没有就空手；冷却已在 {@code GrieveTask} 开头记上。
 */
public class HoldFlowerTask extends MultiTickTask<VillagerEntityMCA> {
    public HoldFlowerTask() {
        super(ImmutableMap.of());
    }

    @Override
    protected void run(ServerWorld world, VillagerEntityMCA villager, long time) {
        Inventory inv = villager.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack stack = inv.getStack(i);
            if (!stack.isEmpty() && stack.isIn(ItemTags.FLOWERS)) {
                villager.setStackInHand(Hand.MAIN_HAND, inv.removeStack(i));
                return;
            }
        }
        villager.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
    }
}
