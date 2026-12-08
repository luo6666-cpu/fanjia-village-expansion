package net.mca.server.world.data.villageComponents;

import net.mca.Config;
import net.mca.ProfessionsMCA;
import net.mca.entity.EquipmentSet;
import net.mca.entity.VillagerEntityMCA;
import net.mca.server.world.data.Village;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;
import net.minecraft.village.VillagerProfession;

import java.util.LinkedList;
import java.util.List;

public class VillageGuardsManager {
    private final Village village;

    public VillageGuardsManager(Village village) {
        this.village= village;
    }

    public void spawnGuards(ServerWorld world) {
        // chs.82：战争状态让"战争"真的有军事含义 —— 战时战士比例 ×warGuardMultiplier（默认 2 倍）
        float fraction = Config.getInstance().guardSpawnFraction
                * (village.isAtWar() ? Config.getInstance().warGuardMultiplier : 1.0f);
        int guardCapacity = (int)Math.ceil(village.getPopulation() * fraction);

        // Count up the guards
        int guards = 0;
        int citizen = 0;
        List<VillagerEntityMCA> villagers = village.getResidents(world);
        List<VillagerEntityMCA> nonGuards = new LinkedList<>();
        for (VillagerEntityMCA villager : villagers) {
            if (villager.isWarrior()) {
                guards++;
            } else {
                // 只征召“无业”村民。已经有职业的人（尤其是玩家在编辑器里手动设的原版职业）不再被改成警卫/弓箭手，
                // 否则手动设的职业过一分钟就被这段逻辑盖掉。
                if (!villager.isBaby() && villager.getProfession() == VillagerProfession.NONE && !villager.isProfessionImportant() && villager.getExperience() == 0 && villager.getVillagerData().getLevel() <= 1) {
                    nonGuards.add(villager);
                }
                citizen++;
            }
        }

        // Count all unloaded villagers against the guard limit
        // This is statistical and may not be accurate, but it's better than nothing
        guards += Math.ceil((village.getPopulation() - guards - citizen) * fraction);

        // Spawn a new guard if we don't have enough
        if (nonGuards.size() > 0 && guards < guardCapacity) {
            VillagerEntityMCA villager = nonGuards.get(world.random.nextInt(nonGuards.size()));
            // 只保留"战士"一个战斗职业（警卫/弓箭手已合并）
            villager.setProfession(ProfessionsMCA.WARRIOR.get());
        }
    }


    /** 战士的基础装备（弓/枪由军械库任务另行覆盖）。 */
    public EquipmentSet getWarriorEquipment(Hand dominantHand) {
        if (village.hasBuilding("armory")) {
            if (village.hasBuilding("blacksmith")) {
                return EquipmentSet.GUARD_2;
            } else {
                return EquipmentSet.GUARD_1;
            }
        } else {
            return getEquipmentFor(dominantHand, EquipmentSet.GUARD_0, EquipmentSet.GUARD_0_LEFT);
        }
    }

    public static EquipmentSet getEquipmentFor(Hand dominantHand, EquipmentSet rightSet, EquipmentSet leftSet) {
        return dominantHand == Hand.OFF_HAND && leftSet != null ? leftSet : rightSet;
    }
}
