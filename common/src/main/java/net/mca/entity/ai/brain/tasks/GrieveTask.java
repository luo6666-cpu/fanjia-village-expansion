package net.mca.entity.ai.brain.tasks;

import com.google.common.collect.ImmutableMap;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.ActivityMCA;
import net.minecraft.entity.ai.brain.Brain;
import net.minecraft.entity.ai.brain.MemoryModuleType;
import net.minecraft.entity.ai.brain.task.MultiTickTask;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.server.world.ServerWorld;

public class GrieveTask extends MultiTickTask<VillagerEntityMCA> {
    public GrieveTask() {
        super(ImmutableMap.of());
    }

    protected boolean shouldRun(ServerWorld world, VillagerEntityMCA entity) {
        return entity.getVillagerBrain().shouldGrieve() && entity.getResidency().getHomeVillage().filter(v -> v.hasBuilding("graveyard")).isPresent();
    }

    @Override
    protected void run(ServerWorld serverWorld, VillagerEntityMCA villager, long l) {
        // chs.204：哀悼一开始就把冷却记上。
        // 原来只在整段序列**最后**的 LambdaTask 里调 justGrieved()，一旦序列被打断
        // （走路目标被换、惊慌、被攻击），冷却永远不开始 → shouldGrieve() 恒为 true →
        // 村民无限重进哀悼活动，每次都凭空生成一朵郁金香（用户看到"花一直刷新"）。
        villager.getVillagerBrain().justGrieved();
        Brain<VillagerEntity> brain = villager.getBrain();
        if (!brain.hasActivity(ActivityMCA.GRIEVE.get())) {
            brain.forget(MemoryModuleType.PATH);
            brain.forget(MemoryModuleType.WALK_TARGET);
            brain.forget(MemoryModuleType.LOOK_TARGET);
            brain.forget(MemoryModuleType.BREED_TARGET);
            brain.forget(MemoryModuleType.INTERACTION_TARGET);
        }
        villager.getMCABrain().doExclusively(ActivityMCA.GRIEVE.get());
    }
}