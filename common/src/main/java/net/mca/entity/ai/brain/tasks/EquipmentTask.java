package net.mca.entity.ai.brain.tasks;

import com.google.common.collect.ImmutableMap;
import net.mca.entity.EquipmentSet;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.MemoryModuleTypeMCA;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.ai.brain.MemoryModuleState;
import net.minecraft.entity.ai.brain.task.MultiTickTask;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ArmorItem;
import net.minecraft.item.ItemStack;
import net.minecraft.server.world.ServerWorld;

import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 穿/脱护甲。
 *
 * <p>chs.80 改动（用户反馈「一设成战士就自动穿上装备」）：
 * <ul>
 *   <li>**不再凭空造装备**：原来背包里没甲就直接发一套铁甲/铁剑（EquipmentSet 的兜底），
 *       所以玩家一改职业战士立刻全身铁装，看着像白送。现在只穿背包里真有的甲。</li>
 *   <li>**完全不碰手上的东西**：原来会把主手/副手设成剑或空手，战士从军械库拿的枪会被这一下顶掉。
 *       武器现在统一由 {@code VillageUpkeep.warriorGear} 从军械库取、或捡地上的。</li>
 *   <li>脱甲时把甲放回背包，不再直接抹掉（避免恐慌脱甲就永久损失）。</li>
 * </ul>
 */
public class EquipmentTask extends MultiTickTask<VillagerEntityMCA> {
    private static final int COOLDOWN = 100;

    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.HEAD,
            EquipmentSlot.CHEST,
            EquipmentSlot.LEGS,
            EquipmentSlot.FEET
    };

    private int lastEquipTime;
    private final Predicate<VillagerEntityMCA> condition;
    private boolean lastArmorWearState;

    /**
     * chs.81：原来的第二个参数 {@code Function<VillagerEntityMCA, EquipmentSet>} 只赋值、从不读取，
     * 调用方传的 {@code v -> EquipmentSet.NAKED} 是纯死参数（而这个类的 javadoc 恰恰写着"不再凭空造装备"）。
     * 直接去掉参数，避免以后有人以为它还能配置套装。
     */
    public EquipmentTask(Predicate<VillagerEntityMCA> condition) {
        super(ImmutableMap.of(MemoryModuleTypeMCA.WEARS_ARMOR.get(), MemoryModuleState.REGISTERED));
        this.condition = condition;
    }

    @Override
    protected boolean shouldRun(ServerWorld world, VillagerEntityMCA villager) {
        //armor visibility settings have been changed
        if (lastArmorWearState != villager.getVillagerBrain().getArmorWear()) {
            return true;
        }

        boolean present = villager.getBrain().getOptionalMemory(MemoryModuleTypeMCA.WEARS_ARMOR.get()).isPresent();
        if (condition.test(villager)) {
            lastEquipTime = villager.age;
            return !present || hasArmorToPutOn(villager);
        } else if (villager.age - lastEquipTime > COOLDOWN) {
            return present;
        } else {
            return false;
        }
    }

    /** 背包里有没有「某个空槽位能穿上的甲」——没有就完全不动，别空转。 */
    private boolean hasArmorToPutOn(VillagerEntityMCA villager) {
        Inventory inventory = villager.getInventory();
        for (EquipmentSlot slot : ARMOR_SLOTS) {
            if (!villager.getEquippedStack(slot).isEmpty()) {
                continue;
            }
            if (findArmorSlot(inventory, slot) >= 0) {
                return true;
            }
        }
        return false;
    }

    /** 背包里最好的那件对应槽位护甲的下标（没有返回 -1）。 */
    private int findArmorSlot(Inventory inventory, EquipmentSlot slot) {
        int best = -1;
        int bestProtection = -1;
        for (int i = 0; i < inventory.size(); i++) {
            ItemStack stack = inventory.getStack(i);
            if (stack.getItem() instanceof ArmorItem armor
                    && armor.getSlotType() == slot
                    && armor.getProtection() > bestProtection) {
                best = i;
                bestProtection = armor.getProtection();
            }
        }
        return best;
    }

    /** 把背包里的甲穿到空槽位；已有甲的槽位不动（不做换装，避免把旧甲弄丢）。 */
    private void equipArmorFromInventory(VillagerEntityMCA villager, EquipmentSlot slot) {
        if (!villager.getEquippedStack(slot).isEmpty()) {
            return;
        }
        Inventory inventory = villager.getInventory();
        int index = findArmorSlot(inventory, slot);
        if (index < 0) {
            return;
        }
        villager.equipStack(slot, inventory.removeStack(index, 1));
    }

    /** 脱甲（玩家关掉「显示盔甲」时）：甲退回背包，背包满了就掉在脚边，不销毁。 */
    private void unequipArmor(VillagerEntityMCA villager, EquipmentSlot slot) {
        ItemStack armor = villager.getEquippedStack(slot);
        if (armor.isEmpty()) {
            return;
        }
        villager.equipStack(slot, ItemStack.EMPTY);
        Inventory inventory = villager.getInventory();
        for (int i = 0; i < inventory.size() && !armor.isEmpty(); i++) {
            if (inventory.getStack(i).isEmpty()) {
                inventory.setStack(i, armor.copy());
                armor.setCount(0);
                inventory.markDirty();
            }
        }
        if (!armor.isEmpty()) {
            villager.dropStack(armor);
        }
    }

    @Override
    protected void run(ServerWorld world, VillagerEntityMCA villager, long time) {
        super.run(world, villager, time);

        lastArmorWearState = villager.getVillagerBrain().getArmorWear();
        boolean wear = condition.test(villager);

        if (wear) {
            villager.getBrain().remember(MemoryModuleTypeMCA.WEARS_ARMOR.get(), true);
        } else {
            villager.getBrain().forget(MemoryModuleTypeMCA.WEARS_ARMOR.get());
        }

        if (wear || villager.getVillagerBrain().getArmorWear()) {
            for (EquipmentSlot slot : ARMOR_SLOTS) {
                equipArmorFromInventory(villager, slot);
            }
        } else {
            for (EquipmentSlot slot : ARMOR_SLOTS) {
                unequipArmor(villager, slot);
            }
        }
    }
}
