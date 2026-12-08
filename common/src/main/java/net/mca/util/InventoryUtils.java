package net.mca.util;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.*;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;

public interface InventoryUtils {

    static Stream<ItemStack> stream(Inventory inventory) {
        return IntStream.range(0, inventory.size()).mapToObj(inventory::getStack);
    }

    static int getFirstSlotContainingItem(Inventory inv, Predicate<ItemStack> predicate) {
        for (int i = 0; i < inv.size(); i++) {
            ItemStack stack = inv.getStack(i);
            if (!predicate.test(stack)) continue;
            return i;
        }
        return -1;
    }

    static boolean contains(Inventory inv, Class<?> clazz) {
        for (int i = 0; i < inv.size(); ++i) {
            final ItemStack stack = inv.getStack(i);
            final Item item = stack.getItem();

            // chs.81：精确比较类名会让所有子类（大量模组剑/工具）匹配不到，改成 isAssignableFrom
            if (clazz.isInstance(item)) return true;
        }
        return false;
    }

    /**
     * Gets the best quality (max damage) item of the specified type that is in the inventory.
     *
     * @param type The class of item that will be returned.
     *
     * @return The item stack containing the item of the specified type with the highest max damage.
     */
    static ItemStack getBestItemOfType(Inventory inv, @Nullable Class<?> type) {
        if (type == null) {
            return ItemStack.EMPTY;
        }
        // chs.81：getBestItemOfTypeSlot 找不到时返回 -1，getStack(-1) 在非 SimpleInventory 的实现上会越界
        int slot = getBestItemOfTypeSlot(inv, type);
        return slot < 0 ? ItemStack.EMPTY : inv.getStack(slot);
    }

    static int getBestItemOfTypeSlot(Inventory inv, Class<?> type) {
        int highestMaxDamage = 0;
        int best = -1;

        for (int i = 0; i < inv.size(); ++i) {
            ItemStack stackInInventory = inv.getStack(i);

            // chs.81：同上，用类型兼容而不是字符串精确比较
            if (type.isInstance(stackInInventory.getItem()) && highestMaxDamage < stackInInventory.getMaxDamage()) {
                highestMaxDamage = stackInInventory.getMaxDamage();
                best = i;
            }
        }

        return best;
    }

    static Optional<ItemStack> getBestArmor(Inventory inv, EquipmentSlot slot) {
        return stream(inv)
                .filter(s -> s.getItem() instanceof ArmorItem)
                .filter(s -> ((ArmorItem)s.getItem()).getSlotType() == slot)
                .max(Comparator.comparingDouble(s -> ((ArmorItem)s.getItem()).getProtection()));
    }

    static Optional<ItemStack> getBestSword(Inventory inv) {
        return stream(inv)
                .filter(s -> s.getItem() instanceof SwordItem)
                .max(Comparator.comparingDouble(s -> ((SwordItem)s.getItem()).getAttackDamage()));
    }

    static Optional<ItemStack> getBestRanged(Inventory inv) {
        return stream(inv)
                .filter(s -> s.getItem() instanceof RangedWeaponItem)
                .max(Comparator.comparingDouble(s -> s.getItem().getMaxDamage()));
    }

    static void dropAllItems(Entity entity, Inventory inv) {
        for (int i = 0; i < inv.size(); i++) {
            ItemStack stack = inv.getStack(i);
            entity.dropStack(stack, 1.0F);
        }
        inv.clear();
    }

    static void load(Inventory inv, NbtList tagList) {
        for (int i = 0; i < inv.size(); ++i) {
            inv.setStack(i, ItemStack.EMPTY);
        }

        for (int i = 0; i < tagList.size(); ++i) {
            NbtCompound nbt = tagList.getCompound(i);
            int slot = nbt.getByte("Slot") & 255;

            if (slot < inv.size()) {
                inv.setStack(slot, ItemStack.fromNbt(nbt));
            }
        }
    }

    static NbtList save(Inventory inv) {
        NbtList tagList = new NbtList();

        for (int i = 0; i < inv.size(); ++i) {
            ItemStack itemstack = inv.getStack(i);

            // chs.81：ItemStack.EMPTY 是单例，引用比较会把"数量 0 但非空对象"也当有效物品写进 NBT
            if (!itemstack.isEmpty()) {
                NbtCompound nbt = new NbtCompound();
                nbt.putByte("Slot", (byte)i);
                itemstack.setNbt(nbt);
                tagList.add(nbt);
            }
        }

        return tagList;
    }

    static void saveToNBT(SimpleInventory inv, NbtCompound nbt) {
        nbt.put("Inventory", inv.toNbtList());
    }

    static void readFromNBT(SimpleInventory inv, NbtCompound nbt) {
        inv.readNbtList(nbt.getList("Inventory", 10));
    }
}
