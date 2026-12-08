package net.mca.server.world.data;

import net.mca.Config;
import net.mca.entity.VillagerEntityMCA;

/**
 * 村庄发展速度（chs.81）：**平时按原版节奏，只有参战的村子才加速**。
 *
 * <p>为什么这样设计：村庄发展倍率会同时放大生育、婚配、童年成长、移民和建房，属于"战时动员"式的增益 ——
 * 平时全村飞速膨胀会让世界通胀（人口、建筑、资源）且失去紧张感。所以：
 * <ul>
 *   <li>{@code growthOnlyDuringWar = true}（默认）：宣战/被宣战的村子按 {@code villageGrowthSpeed} 加速，
 *       其它村子按 {@code villagePeaceGrowthSpeed}（默认 1.0 = 原版）；</li>
 *   <li>{@code growthOnlyDuringWar = false}：回到上一版行为，所有村子都加速。</li>
 * </ul>
 *
 * <p>战争状态存放在 {@link Village#isAtWar()}（随存档持久化，见 {@code warTargets}/{@code warStartedAt}）。
 */
public final class VillageGrowth {
    private VillageGrowth() {
    }

    /** 该村当前的发展倍率（≥1）。 */
    public static float speed(Village village) {
        Config config = Config.getInstance();
        if (!config.growthOnlyDuringWar) {
            return Math.max(1.0f, config.villageGrowthSpeed);
        }
        if (village != null && village.isAtWar()) {
            return Math.max(1.0f, config.villageGrowthSpeed);
        }
        return peaceSpeed();
    }

    /**
     * 按村民所属村庄取倍率。
     * <p>客户端不走这套逻辑（也拿不到 ServerWorld），直接返回和平值，避免强转崩溃。
     */
    public static float speed(VillagerEntityMCA villager) {
        if (villager == null || villager.getWorld().isClient) {
            return peaceSpeed();
        }
        return villager.getResidency().getHomeVillage().map(VillageGrowth::speed).orElseGet(VillageGrowth::peaceSpeed);
    }

    public static int rounded(Village village) {
        return Math.max(1, Math.round(speed(village)));
    }

    public static int rounded(VillagerEntityMCA villager) {
        return Math.max(1, Math.round(speed(villager)));
    }

    /** 和平时期倍率（默认 1.0 = 原版）。 */
    public static float peaceSpeed() {
        return Math.max(1.0f, Config.getInstance().villagePeaceGrowthSpeed);
    }

    /** 是否处于"加速"状态（只有战争村会 true）。 */
    public static boolean boosted(Village village) {
        return speed(village) > 1.001f;
    }
}
