package net.mca.server.world.data.villageComponents;

import net.mca.Config;
import net.mca.MCA;
import net.mca.resources.Rank;
import net.mca.resources.Tasks;
import net.mca.server.world.data.Village;
import net.mca.util.WorldUtils;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.ChestBlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class VillageTaxesManager {
    private static final int MAX_STORAGE_SIZE = 1024;

    private final Village village;

    public VillageTaxesManager(Village village) {
        this.village = village;
    }

    public void taxes(ServerWorld world) {
        double taxes = Config.getInstance().taxesFactor * village.getPopulation() * village.getTaxes() + world.random.nextDouble();
        int moodImpact = 0;

        //response
        Text msg;
        float r = village.getTaxes() + (world.random.nextFloat() - 0.5f) * world.random.nextFloat();
        if (village.getTaxes() == 0.0f) {
            msg = Text.translatable("gui.village.taxes.no", village.getName()).formatted(Formatting.GREEN);
            moodImpact = 5;
            taxes = 0.0;
        } else if (r < 0.1) {
            msg = Text.translatable("gui.village.taxes.more", village.getName()).formatted(Formatting.GREEN);
            taxes += village.getPopulation() * 0.25;
        } else if (r < 0.3) {
            msg = Text.translatable("gui.village.taxes.happy", village.getName()).formatted(Formatting.DARK_GREEN);
            moodImpact = 5;
        } else if (r < 0.7) {
            msg = Text.translatable("gui.village.taxes", village.getName());
        } else if (r < 0.8) {
            msg = Text.translatable("gui.village.taxes.sad", village.getName()).formatted(Formatting.GOLD);
            moodImpact = -5;
        } else if (r < 0.9) {
            msg = Text.translatable("gui.village.taxes.angry", village.getName()).formatted(Formatting.RED);
            moodImpact = -10;
        } else {
            msg = Text.translatable("gui.village.taxes.riot", village.getName()).formatted(Formatting.DARK_RED);
            taxes = 0;
        }

        //send all player with rank merchant a notification
        world.getPlayers().stream()
                .filter(v -> Tasks.getRank(village, v).isAtLeast(Rank.MERCHANT))
                .forEach(player -> player.sendMessage(msg, true));

        //upgrades
        if (village.hasBuilding("library")) {
            taxes *= 1.5;
        }

        //choose as many items as possible
        int guard = 0;
        while (taxes > 0.0 && guard++ < 4096) {
            double finalTaxes = taxes;

            // create a weighted list of all available items
            List<String> valids = Config.getInstance().taxesMap.entrySet().stream()
                    .filter(e -> e.getValue() * world.random.nextFloat() < finalTaxes)
                    .map(Map.Entry::getKey)
                    .toList();

            if (valids.isEmpty()) {
                break;
            }

            // pick a random item
            String itemName = valids.get(world.random.nextInt(valids.size()));
            // chs.81：taxesMap 里有人把价格配成 0 时，taxes -= 0 会让这个 while 永远转（服务端卡死）。
            Float price = Config.getInstance().taxesMap.get(itemName);
            if (price == null || price <= 0f) {
                break;
            }
            Identifier itemId = Identifier.tryParse(itemName);
            Item item = itemId == null ? Items.AIR : Registries.ITEM.get(itemId);

            if (item == Items.AIR) {
                // chs.81：原来这里直接 throw RuntimeException —— 配置里写错一个 id 就把服务端 tick 崩掉。
                // 现在只记一条日志并结束本轮结算。
                MCA.LOGGER.warn("The taxes map contains an invalid item {}!", itemName);
                break;
            }

            // pay the price
            taxes -= price;

            // stack it or create a new item
            Optional<ItemStack> stack = village.storageBuffer.stream().filter(i -> i.isOf(item) && i.getCount() < i.getMaxCount()).findAny();
            if (stack.isPresent()) {
                stack.get().increment(1);
            } else if (village.storageBuffer.size() < MAX_STORAGE_SIZE) {
                village.storageBuffer.add(new ItemStack(item, 1));
            }
        }

        if (moodImpact != 0) {
            village.pushMood(moodImpact * village.getPopulation());
        }

        deliverTaxes(world);
    }

    public void deliverTaxes(ServerWorld world) {
        if (village.hasStoredResource() && WorldUtils.isChunkLoaded(world, village.getCenter())) {
            village.getBuildingsOfType("storage").forEach(building -> building.getBlocks().values().stream()
                    .flatMap(Collection::stream)
                    .forEach(p -> {
                        if (village.hasStoredResource()) {
                            tryToPutIntoInventory(world, p);
                        }
                    }));
        }
    }

    private void tryToPutIntoInventory(ServerWorld world, BlockPos p) {
        BlockState state = world.getBlockState(p);
        if (state.hasBlockEntity()) {
            BlockEntity blockEntity = world.getBlockEntity(p);
            if (blockEntity instanceof Inventory inventory) {
                Block block = state.getBlock();
                if (inventory instanceof ChestBlockEntity && block instanceof ChestBlock chest) {
                    inventory = ChestBlock.getInventory(chest, state, world, p, true);
                    if (inventory != null) {
                        // chs.101：有人在箱子旁边就由他掀盖入库；没人就照旧（远村不卡死）
                        net.mca.server.world.data.VillageContainer.open(world, nearestResident(world, p), p);
                        putIntoInventory(inventory);
                    }
                }
            }
        }
    }

    /** 这个位置附近最近的成年村民（3 格内），没有就返回 null。 */
    private net.mca.entity.VillagerEntityMCA nearestResident(ServerWorld world, BlockPos p) {
        double best = Double.MAX_VALUE;
        net.mca.entity.VillagerEntityMCA found = null;
        for (var entity : world.iterateEntities()) {
            if (!(entity instanceof net.mca.entity.VillagerEntityMCA villager) || villager.isBaby() || !villager.isAlive()) {
                continue;
            }
            double d = villager.squaredDistanceTo(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5);
            if (d <= 9.0 && d < best) {
                best = d;
                found = villager;
            }
        }
        return found;
    }

    private void putIntoInventory(Inventory inventory) {
        // chs.81：storageBuffer.get(0) 需要非空。调用方目前都先判了，但这里补一道防御
        if (village.storageBuffer.isEmpty()) {
            return;
        }
        for (int i = 0; i < inventory.size(); i++) {
            boolean changes = true;
            while (changes) {
                changes = false;
                ItemStack stack = inventory.getStack(i);
                ItemStack tax = village.storageBuffer.get(0);
                if (stack.getItem() == tax.getItem()) {
                    int diff = Math.min(tax.getCount(), stack.getMaxCount() - stack.getCount());
                    if (diff > 0) {
                        stack.increment(diff);
                        tax.decrement(diff);
                        if (tax.isEmpty()) {
                            village.storageBuffer.remove(0);
                            changes = true;
                        }
                        inventory.markDirty();
                    }
                } else if (stack.isEmpty()) {
                    inventory.setStack(i, tax);
                    inventory.markDirty();
                    village.storageBuffer.remove(0);
                    changes = true;
                }
                if (!village.hasStoredResource()) {
                    return;
                }
            }
        }
    }
}
