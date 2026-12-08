package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.entity.VillagerEntityMCA;
import net.mca.network.s2c.OpenGuiRequest;
import net.mca.server.world.data.Building;
import net.mca.server.world.data.HouseRegions;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.GlobalPos;

import java.io.Serial;
import java.util.UUID;

/**
 * 客户端：在村庄蓝图上点某个房子 → 直接跳到这栋房主人的编辑器。
 * 先按房屋区域找主人（区域 owner → 屋里有床的村民），找不到再按 MCA 的建筑范围找。
 */
public class OpenHouseOwnerRequest implements Message {
    @Serial
    private static final long serialVersionUID = -2187265120113382457L;

    private final long pos;

    public OpenHouseOwnerRequest(BlockPos pos) {
        this.pos = pos.asLong();
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        ServerWorld world = player.getServerWorld();
        BlockPos clicked = BlockPos.fromLong(pos);

        VillagerEntityMCA owner = null;

        // 1) 房屋区域：先看区域登记的屋主，再看谁的床在区域里
        HouseRegions.Region region = HouseRegions.get(world).regionAt(clicked);
        if (region != null) {
            if (region.getOwner() != null && world.getEntity(region.getOwner()) instanceof VillagerEntityMCA villager) {
                owner = villager;
            } else {
                owner = findResident(world, region.getMin(), region.getMax());
            }
        }

        // 2) 退回 MCA 的建筑范围
        if (owner == null) {
            Village village = VillageManager.get(world).findNearestVillage(player).orElse(null);
            if (village != null) {
                Building building = village.getBuildingAt(clicked).orElse(null);
                if (building != null) {
                    owner = findResident(world, building.getPos0(), building.getPos1());
                }
            }
        }

        if (owner != null) {
            NetworkHandler.sendToPlayer(new OpenGuiRequest(OpenGuiRequest.Type.VILLAGER_EDITOR, owner), player);
        } else {
            player.sendMessage(Text.translatable("item.mca.house_marker.no_owner"), true);
        }
    }

    /** 家里（床）落在这个范围里的村民。 */
    private static VillagerEntityMCA findResident(ServerWorld world, BlockPos min, BlockPos max) {
        for (var entity : com.google.common.collect.Lists.newArrayList(world.iterateEntities())) {
            if (!(entity instanceof VillagerEntityMCA villager)) {
                continue;
            }
            BlockPos home = villager.getResidency().getHome().map(GlobalPos::getPos).orElse(null);
            if (home == null) {
                continue;
            }
            if (home.getX() >= min.getX() && home.getX() <= max.getX()
                    && home.getY() >= min.getY() && home.getY() <= max.getY()
                    && home.getZ() >= min.getZ() && home.getZ() <= max.getZ()) {
                return villager;
            }
        }
        return null;
    }

    /** 兼容：允许直接按 UUID 找屋主。 */
    static VillagerEntityMCA byUuid(ServerWorld world, UUID uuid) {
        return world.getEntity(uuid) instanceof VillagerEntityMCA villager ? villager : null;
    }
}
