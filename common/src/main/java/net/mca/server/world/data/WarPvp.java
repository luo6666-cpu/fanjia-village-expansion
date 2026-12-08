package net.mca.server.world.data;

import net.mca.Config;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.server.network.ServerPlayerEntity;

/**
 * PvP 规则（chs.82）：把"玩家互伤"和"村庄战争"挂钩，但**默认完全不干预**。
 *
 * <table>
 *   <tr><th>warPvpMode</th><th>行为</th></tr>
 *   <tr><td>{@code vanilla}（默认）</td><td>原版规则，Mixin 直接放行</td></tr>
 *   <tr><td>{@code war_only}</td><td>只有分属**交战村庄**的两个玩家才能互相伤害；其它情况一律免伤</td></tr>
 *   <tr><td>{@code disabled}</td><td>玩家之间完全不能互相伤害</td></tr>
 * </table>
 *
 * <p>单人玩不受影响：单人没有"两个分属不同村的玩家"，{@code vanilla} 下也不改变任何行为。
 */
public final class WarPvp {
    private WarPvp() {
    }

    /** 返回 false 表示这次伤害应该被拦下。 */
    public static boolean canDamage(PlayerEntity attacker, PlayerEntity victim) {
        if (attacker == null || victim == null || attacker == victim) {
            return true;
        }
        String mode = Config.getInstance().warPvpMode;
        if (mode == null || mode.equals("vanilla")) {
            return true;
        }
        if (mode.equals("disabled")) {
            return false;
        }
        // war_only：必须两边都在服务端、且分属交战村庄
        if (!(attacker instanceof ServerPlayerEntity serverAttacker)
                || !(victim instanceof ServerPlayerEntity serverVictim)) {
            return true;
        }
        Village a = serverAttacker.getServerWorld() == null ? null
                : VillageManager.get(serverAttacker.getServerWorld())
                .findNearestVillage(serverAttacker).orElse(null);
        Village b = serverVictim.getServerWorld() == null ? null
                : VillageManager.get(serverVictim.getServerWorld())
                .findNearestVillage(serverVictim).orElse(null);
        if (a == null || b == null || a.getId() == b.getId()) {
            return false; // 无村/同村：战时规则下不允许互伤
        }
        return a.isAtWarWith(b.getId()) || b.isAtWarWith(a.getId());
    }
}
