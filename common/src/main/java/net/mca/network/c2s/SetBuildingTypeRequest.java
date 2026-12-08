package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.resources.BuildingTypes;
import net.mca.server.world.data.Building;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.io.Serial;

/**
 * 客户端：在蓝图上把某栋建筑手动指定成一个建筑类型（chs.48）。
 * 服务器校验类型是否存在，然后强制设置（isTypeForced，避免自动识别再改回去）。
 */
public class SetBuildingTypeRequest implements Message {
    @Serial
    private static final long serialVersionUID = -7719002381275138833L;

    private final long pos;
    private final String type;

    public SetBuildingTypeRequest(BlockPos pos, String type) {
        this.pos = pos.asLong();
        this.type = type;
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        if (type == null || type.isEmpty()) {
            return;
        }
        if (!BuildingTypes.getInstance().getBuildingTypes().containsKey(type)) {
            player.sendMessage(Text.translatable("blueprint.assignType.unknown", type), true);
            return;
        }

        VillageManager villages = VillageManager.get(player.getServerWorld());
        BlockPos clicked = BlockPos.fromLong(pos);
        // chs.81：原来这里没有任何权限校验 —— 任何玩家都能把任意村的任意建筑改成任意类型并锁定。
        if (!C2SPermissions.canManageVillageAt(player, clicked)) {
            player.sendMessage(Text.translatable("gui.mca.house_region.nopermission"), true);
            return;
        }
        Village village = villages.findNearestVillage(clicked, Village.BORDER_MARGIN).orElse(null);
        if (village == null) {
            player.sendMessage(Text.translatable("blueprint.assignType.noBuilding"), true);
            return;
        }
        Building building = village.getBuildingAt(clicked).orElse(null);
        if (building == null) {
            player.sendMessage(Text.translatable("blueprint.assignType.noBuilding"), true);
            return;
        }

        building.setTypeForced(true);
        building.setType(type);
        village.markDirty();
        player.sendMessage(Text.translatable("blueprint.assignType.success",
                Text.translatable("buildingType." + type)), true);
    }
}
