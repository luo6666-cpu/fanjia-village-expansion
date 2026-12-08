package net.mca.server.world.data.villageComponents;

import net.mca.Config;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.relationship.Gender;
import net.mca.resources.PoolUtil;
import net.mca.server.world.data.FamilyTree;
import net.mca.server.world.data.Village;
import net.minecraft.server.world.ServerWorld;

public class VillageProcreationManager {
    private final Village village;

    public VillageProcreationManager(Village village) {
        this.village= village;
    }

    // if the population is low, find a couple and let them have a child
    public void procreate(ServerWorld world) {
        // chs.81：村庄发展速度 —— 生育几率乘以倍率（上限 0.5，避免一秒一个娃）
        // chs.81：倍率按"这个村是否参战"取（和平村 = 1.0 原版节奏）
        double chance = Math.min(0.5, Config.getInstance().villagerProcreationChancePerMinute
                * net.mca.server.world.data.VillageGrowth.speed(village));
        if (world.random.nextFloat() >= chance) {
            return;
        }

        int population = village.getPopulation();
        int maxPopulation = Math.min(village.getMaxPopulation(), Config.getInstance().villageMaxPopulation);
        if (population >= maxPopulation * Config.getInstance().villagePopulateThreshold) {
            return;
        }

        // look for married women without baby
        PoolUtil.pick(village.getResidents(world), world.random)
                // chs.105：未成年不生育
                .filter(villager -> villager.getAgeState() == net.mca.entity.ai.relationship.AgeState.ADULT)
                .filter(villager -> villager.getGenetics().getGender() == Gender.FEMALE)
                // chs.81：孩子越多越难再怀（原公式 1/(n+0.1) 在 n=3 时只有 0.32，
                // 大村几乎生不动）。系数减半后 n=3 是 0.59，大村仍能慢慢补人。
                .filter(villager -> world.random.nextFloat()
                        < 1.0 / (FamilyTree.get(world).getOrCreate(villager).getChildren().count() * 0.5 + 0.1))
                .filter(villager -> villager.getRelationships().getPregnancy().tryStartGestation())
                .ifPresent(villager ->
                        villager.getRelationships().getPartner().ifPresent(spouse -> {
                                    // tell everyone about it
                                    if (Config.getInstance().villagerBirthNotification && spouse instanceof VillagerEntityMCA spouseVillager) {
                                        village.broadCastMessage(world, "events.baby", villager, spouseVillager);
                                    }
                                }
                        )
                );
    }
}
