package net.mca.network.c2s;

import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.minecraft.server.network.ServerPlayerEntity;

/**
 * c2s 请求的服务端权限校验（chs.81）。
 *
 * <p>背景：这一批消息（改村名/税率、指定建筑类型、删建筑、改村民数据）原来**完全没有校验**，
 * 任何客户端只要构造一个包就能改任意村、任意建筑、任意村民（多人服上等于把世界观交给第一个连进来的人）。
 * 这里集中成一处，规则与 {@code MayorActionMessage} 已有的写法保持一致：
 * <ul>
 *   <li>OP（权限 2）什么都能改；</li>
 *   <li>村长能改自己村；</li>
 *   <li>其它人只能改"和自己有关"的东西（见各方法）。</li>
 * </ul>
 */
final class C2SPermissions {
    private C2SPermissions() {
    }

    /** 该玩家能不能改这个村（改名、税率、门槛）。 */
    static boolean canEditVillage(ServerPlayerEntity player, Village village) {
        return player.hasPermissionLevel(2) || village.isMayor(player);
    }

    /** 取玩家所在（最近）的村子，没有就返回 null。 */
    static Village nearestVillage(ServerPlayerEntity player) {
        return VillageManager.get(player.getServerWorld()).findNearestVillage(player).orElse(null);
    }

    /** 玩家在这栋建筑所在村里有没有管理权（用于指定建筑类型 / 删建筑）。 */
    static boolean canManageVillageAt(ServerPlayerEntity player, net.minecraft.util.math.BlockPos pos) {
        if (player.hasPermissionLevel(2)) {
            return true;
        }
        Village village = VillageManager.get(player.getServerWorld())
                .findNearestVillage(pos, Village.BORDER_MARGIN).orElse(null);
        return village != null && village.isMayor(player);
    }

    /** 玩家能不能改某个玩家实体的 MCA 数据（只能改自己，OP 除外）。 */
    static boolean canEditPlayer(ServerPlayerEntity player, net.minecraft.entity.Entity target) {
        return player.hasPermissionLevel(2) || player.getUuid().equals(target.getUuid());
    }
}
