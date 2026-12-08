package net.mca.item;

import net.mca.cobalt.network.NetworkHandler;
import net.mca.entity.VillagerEntityMCA;
import net.mca.network.c2s.HouseRegionRequest;
import net.mca.server.world.data.HouseRegions;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.GlobalPos;

import java.util.ArrayList;
import java.util.List;

/**
 * 房屋地界桩：把某一栋房子“划分”出来。
 * - 右键方块一次 = 选第一角；再右键另一个方块 = 完成划分（每根轴 48 格以内）。
 * - 潜行 + 右键 = 删掉点到的那个区域。
 * 划完村民只准进自己床所在的那块，别家的屋子进不去（见 VillagerLandPathNodeMaker）。
 */
public class HouseMarkerItem extends TooltippedItem {
    /** 单个区域每根轴的最大边长，避免手滑圈掉半座山。 */
    private static final int MAX_SPAN = 48;
    private static final String CORNER = "corner";

    public HouseMarkerItem(Settings properties) {
        super(properties);
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
        if (!(context.getWorld() instanceof ServerWorld world) || !(context.getPlayer() instanceof ServerPlayerEntity player)) {
            return ActionResult.SUCCESS;
        }

        BlockPos pos = context.getBlockPos();
        ItemStack stack = context.getStack();
        HouseRegions regions = HouseRegions.get(world);

        if (player.isSneaking()) {
            // 潜行 + 右键 = 打开这块地的白名单界面（里面也能删区域）
            NetworkHandler.sendToServer(new HouseRegionRequest(pos));
            return ActionResult.SUCCESS;
        }

        NbtCompound nbt = stack.getOrCreateNbt();
        if (!nbt.contains(CORNER)) {
            nbt.putLong(CORNER, pos.asLong());
            player.sendMessage(Text.translatable("item.mca.house_marker.first", pos.getX(), pos.getY(), pos.getZ()), true);
            return ActionResult.SUCCESS;
        }

        BlockPos first = BlockPos.fromLong(nbt.getLong(CORNER));
        if (Math.abs(first.getX() - pos.getX()) >= MAX_SPAN
                || Math.abs(first.getY() - pos.getY()) >= MAX_SPAN
                || Math.abs(first.getZ() - pos.getZ()) >= MAX_SPAN) {
            player.sendMessage(Text.translatable("item.mca.house_marker.toobig", MAX_SPAN), true);
            return ActionResult.SUCCESS;
        }

        nbt.remove(CORNER);
        // 和已有地界重叠就强制合并成一块（不会出现两块互相盖住的地界）
        boolean[] merged = new boolean[1];
        HouseRegions.Region region = regions.mark(first, pos, merged);
        // 住在这里的村民自动进白名单，别人默认进不来
        List<VillagerEntityMCA> residents = residents(world, region);
        for (VillagerEntityMCA villager : residents) {
            region.addMember(villager.getUuid());
        }
        if (region.getOwner() == null && residents.size() == 1) {
            region.setOwner(residents.get(0).getUuid());
        }
        regions.markDirty();
        player.sendMessage(Text.translatable(merged[0]
                ? "item.mca.house_marker.merged"
                : "item.mca.house_marker.done", describeResidents(world, region)), true);
        return ActionResult.SUCCESS;
    }

    /** 区域里有床的村民。 */
    private List<VillagerEntityMCA> residents(ServerWorld world, HouseRegions.Region region) {
        List<VillagerEntityMCA> result = new ArrayList<>();
        if (region != null) {
            for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
                if (entity instanceof VillagerEntityMCA villager
                        && villager.getResidency().getHome().map(GlobalPos::getPos).filter(region::contains).isPresent()) {
                    result.add(villager);
                }
            }
        }
        return result;
    }

    /** 白名单里的村民名字，用来告诉玩家这块地现在归谁。 */
    private String describeResidents(ServerWorld world, HouseRegions.Region region) {
        List<String> names = new ArrayList<>();
        for (VillagerEntityMCA villager : residents(world, region)) {
            names.add(villager.getName().getString());
        }
        return names.isEmpty()
                ? Text.translatable("item.mca.house_marker.nobody").getString()
                : String.join("、", names);
    }
}
