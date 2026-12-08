package net.mca.network.c2s;

import net.mca.cobalt.network.Message;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.mca.server.world.data.VillageUpkeep;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.io.Serial;

/**
 * chs.180：蓝图「工地」页的操作。
 * <ul>
 *   <li>action 0 = 删除工地</li>
 *   <li>action 1 = 停工</li>
 *   <li>action 2 = 开工</li>
 *   <li>action 3 = 把工地移动到 target（通常是玩家脚下）</li>
 * </ul>
 */
public class BuildActionMessage implements Message {
    @Serial
    private static final long serialVersionUID = 3377226462051075591L;

    public final int action;
    public final long origin;
    public final long target;

    public BuildActionMessage(int action, long origin, long target) {
        this.action = action;
        this.origin = origin;
        this.target = target;
    }

    @Override
    public void receive(ServerPlayerEntity player) {
        ServerWorld world = player.getServerWorld();
        Village village = VillageManager.get(world).findNearestVillage(player).orElse(null);
        VillageUpkeep upkeep = VillageUpkeep.get(world);
        // 修复（越权）：原来这里算出的 village 只用来回包，**没有任何权限判断** ——
        // cancelBuildAt / pauseBuildAt / moveBuildAt 按客户端给的 origin 全局匹配，
        // 任何玩家都能撤销/停工/搬走**别的村**正在施工的工地（moveBuildAt 还会传送工人、占位房址）。
        // 现在要求：这个工地所属的村，玩家是村长或 OP。
        BlockPos site = BlockPos.fromLong(origin);
        if (!C2SPermissions.canManageVillageAt(player, site)) {
            player.sendMessage(Text.literal("【工地】你没有这座村的管理权"), true);
            return;
        }
        boolean ok = switch (action) {
            case 0 -> upkeep.cancelBuildAt(world, origin);
            case 1 -> upkeep.pauseBuildAt(world, origin, true);
            case 2 -> upkeep.pauseBuildAt(world, origin, false);
            case 3 -> upkeep.moveBuildAt(world, origin, BlockPos.fromLong(target));
            default -> false;
        };
        String label = switch (action) {
            case 0 -> "删除";
            case 1 -> "停工";
            case 2 -> "开工";
            case 3 -> "移动";
            default -> "操作";
        };
        net.mca.MCA.LOGGER.info("[MCA/Site] {} 工地操作 {} origin={} -> {}", player.getName().getString(),
                label, net.minecraft.util.math.BlockPos.fromLong(origin).toShortString(), ok ? "成功" : "失败");
        player.sendMessage(Text.literal("【工地】" + label + (ok ? "成功" : "失败")), true);
        if (village != null) {
            NetworkHandler.sendToPlayer(VillageUpkeep.buildListData(world, village.getId()), player);
        }
    }
}
