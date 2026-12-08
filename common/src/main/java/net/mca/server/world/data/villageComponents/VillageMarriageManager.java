package net.mca.server.world.data.villageComponents;

import net.mca.Config;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.Memories;
import net.mca.server.world.data.Village;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

public class VillageMarriageManager {
    private final Village village;

    public VillageMarriageManager(Village village) {
        this.village = village;
    }

    // if the amount of couples is low, let them marry
    public void marry(ServerWorld world) {
        // chs.81：结婚概率按村庄发展速度放大（原来固定 5%/分钟，村里几乎是"光棍村"）
        double chance = Math.min(0.8, Config.getInstance().marriageChancePerMinute
                * net.mca.server.world.data.VillageGrowth.speed(village));
        if (world.random.nextFloat() >= chance) {
            return;
        }

        List<VillagerEntityMCA> availableVillagers = singles(world);

        if (availableVillagers.size() <= 1 || availableVillagers.size() <= village.getResidents(world).size() * (1.0 - village.getMarriageThreshold())) {
            return; // The village is too small.
        }

        //use the one with the least max hearts
        //this feels random yet respects relationships
        availableVillagers.sort(Comparator.comparingInt(a -> a.getVillagerBrain().getMemories().values().stream().map(Memories::getHearts).max(Integer::compare).orElse(0)));

        VillagerEntityMCA suitor = availableVillagers.remove(0);

        // Find a potential mate
        availableVillagers.stream()
                .filter(suitor::canBeAttractedTo)
                .filter(i -> !suitor.getRelationships().getFamilyEntry().isRelative(i.getUuid()))
                .findFirst().ifPresent(mate -> marryPair(world, suitor, mate));
    }

    /**
     * 日常恋爱（chs.81）：每 10 秒给村里的未婚男女涨一次互相的好感，好感够了就直接结婚。
     *
     * <p>为什么需要：原来只有 `marry()` 一条路 —— 5%/分钟的概率、只挑"对玩家好感最低"的那个人，
     * 而且完全不看村民之间的好感，结果大村里绝大多数成年人一辈子单身，人口只能靠移民。
     *
     * <p>做法：每轮最多处理 {@code courtshipPairsPerRound} 对；每对双方各 +N 点好感
     * （N = {@code courtshipFavorPerMinute} × 发展速度 ÷ 6，因为 10 秒一轮、每分钟 6 轮）；
     * 好感 ≥ {@code courtshipMarryFavor} 且两人都还单身 → 直接成婚（保留血缘/性别取向检查）。
     */
    public void court(ServerWorld world) {
        if (!Config.getInstance().enableVillagerCourtship) {
            return;
        }
        List<VillagerEntityMCA> singles = singles(world);
        if (singles.size() < 2) {
            return;
        }

        // 战争村每 10 秒一轮（6 轮/分钟），和平村每 60 秒一轮（1 轮/分钟）→ 分母要跟着变，
        // 否则和平村的每分钟好感增量会被压成 1/6。
        int roundsPerMinute = net.mca.server.world.data.VillageGrowth.boosted(village) ? 6 : 1;
        int perRound = Math.max(1, Math.round(Config.getInstance().courtshipFavorPerMinute
                * net.mca.server.world.data.VillageGrowth.speed(village) / roundsPerMinute));
        int marryAt = Math.max(10, Config.getInstance().courtshipMarryFavor);
        int maxPairs = Math.max(1, Config.getInstance().courtshipPairsPerRound);

        Set<UUID> marriedThisRound = new HashSet<>();
        int handled = 0;
        for (VillagerEntityMCA suitor : singles) {
            if (handled >= maxPairs) {
                break;
            }
            if (marriedThisRound.contains(suitor.getUuid()) || suitor.getRelationships().isMarried()) {
                continue;
            }
            VillagerEntityMCA mate = null;
            int bestFavor = Integer.MIN_VALUE;
            for (VillagerEntityMCA other : singles) {
                if (other == suitor || other.getUuid().equals(suitor.getUuid())
                        || marriedThisRound.contains(other.getUuid()) || other.getRelationships().isMarried()) {
                    continue;
                }
                if (!suitor.canBeAttractedTo(other)) {
                    continue;
                }
                // 注意：血脉检查（isRelative）要遍历族谱、比好感比较贵得多，
                // 所以先按好感选出最合适的那一个，最后只对这一个做一次血缘判定。
                int favor = village.getResidentFavor(suitor.getUuid(), other.getUuid());
                if (favor > bestFavor) {
                    bestFavor = favor;
                    mate = other;
                }
            }
            if (mate == null || suitor.getRelationships().getFamilyEntry().isRelative(mate.getUuid())) {
                continue;
            }
            handled++;

            village.addResidentFavor(suitor.getUuid(), mate.getUuid(), perRound);
            village.addResidentFavor(mate.getUuid(), suitor.getUuid(), perRound);

            if (village.getResidentFavor(suitor.getUuid(), mate.getUuid()) >= marryAt) {
                marryPair(world, suitor, mate);
                marriedThisRound.add(suitor.getUuid());
                marriedThisRound.add(mate.getUuid());
            }
        }
        village.markDirty();
    }

    /** 村里的未婚成年人（未婚/未订婚/未许诺）。 */
    private List<VillagerEntityMCA> singles(ServerWorld world) {
        return village.getResidents(world).stream()
                // chs.105：只撮合成年人（isBaby() 看 breedingAge，TEEN 常常是 false → 会被拉去结婚）
                .filter(v -> v.getAgeState() == net.mca.entity.ai.relationship.AgeState.ADULT)
                .filter(v -> !v.getRelationships().isMarried())
                .filter(v -> !v.getRelationships().isEngaged())
                .filter(v -> !v.getRelationships().isPromised())
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private void marryPair(ServerWorld world, VillagerEntityMCA suitor, VillagerEntityMCA mate) {
        if (suitor.getUuid().equals(mate.getUuid()) || suitor.getRelationships().isMarried() || mate.getRelationships().isMarried()) {
            return;
        }
        suitor.getRelationships().marry(mate);
        mate.getRelationships().marry(suitor);

        // chs.82：跨村结婚 → 配偶**自动改成对方国家的国籍**（搬到 suitor 村里，阵营名同步）
        int suitorVillage = suitor.getResidency().getHomeVillage().map(Village::getId).orElse(-1);
        int mateVillage = mate.getResidency().getHomeVillage().map(Village::getId).orElse(-1);
        if (suitorVillage >= 0 && mateVillage >= 0 && suitorVillage != mateVillage) {
            Village target = suitor.getResidency().getHomeVillage().orElse(null);
            Village origin = mate.getResidency().getHomeVillage().orElse(null);
            if (target != null && origin != null) {
                origin.removeResident(mate);
                // 旧村的房子不再属于他（空房会被系统重新分配）
                mate.getBrain().forget(net.minecraft.entity.ai.brain.MemoryModuleType.HOME);
                mate.getResidency().joinVillage(target);
                target.getCivilRegistry().ifPresent(r -> r.addText(Text.literal(
                        mate.getName().getString() + " 嫁入 " + target.getName() + "，国籍变更。")));
            }
        }

        // tell everyone about it
        if (Config.getInstance().villagerMarriageNotification) {
            village.broadCastMessage(world, "events.marry", suitor, mate);
        }

        // civil entry
        village.getCivilRegistry().ifPresent(r -> r.addText(Text.translatable("events.marry", suitor.getName(), mate.getName())));
    }
}
