package net.mca.entity.ai.brain.tasks.chore;

import net.mca.MCA;
import net.mca.entity.VillagerEntityMCA;
import net.minecraft.entity.ai.FuzzyTargeting;
import net.minecraft.entity.ai.brain.MemoryModuleState;
import net.minecraft.entity.ai.brain.MemoryModuleType;
import net.minecraft.entity.ai.brain.WalkTarget;
import net.minecraft.entity.ai.brain.task.MultiTickTask;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Vec3d;

import java.util.Map;
import java.util.Optional;

public abstract class AbstractChoreTask extends MultiTickTask<VillagerEntityMCA> {
    protected VillagerEntityMCA villager;
    protected int failedTicks, walkingTicks;
    protected int lastAge;
    protected static final int FAILED_COOLDOWN = 100;
    protected static final int WALKING_THRESHOLD = 200;

    public AbstractChoreTask(Map<MemoryModuleType<?>, MemoryModuleState> requirements) {
        super(requirements, 400);
    }

    @Override
    protected boolean shouldRun(ServerWorld world, VillagerEntityMCA entity) {
        // chs.204：被建造/采集系统接管的村民不要再跑家务。
        // 实测同一秒里既有 [MCA/HouseMotion]（建造控制）又有 [MCA/Farm] 扫描（家务），
        // 两套 AI 同时给导航 → 村民被来回拉扯，看起来就是"想走又走回来"。
        if (entity.isConstructionControlled()) {
            return false;
        }
        // chs.204：玩家命令「跟随我 / 留在此地」时也不跑家务 —— 否则村民一边跟随一边去种地。
        if (entity.getVillagerBrain().getMoveState() != net.mca.entity.ai.MoveState.MOVE) {
            return false;
        }
        int diff = Math.max(0, entity.age - lastAge);
        lastAge = entity.age;

        // wander around
        if (failedTicks > 0) {
            failedTicks -= diff;
            walkingTicks += diff;

            if (walkingTicks > WALKING_THRESHOLD) {
                Optional<Vec3d> optional = Optional.ofNullable(FuzzyTargeting.find(entity, 10, 5));
                entity.getBrain().remember(MemoryModuleType.WALK_TARGET, optional.map(vec3d -> new WalkTarget(vec3d, 0.4f, 0)));
                walkingTicks = 0;
            }

            return false;
        }

        return villager == null || !villager.getVillagerBrain().isPanicking();
    }

    @Override
    protected void keepRunning(ServerWorld world, VillagerEntityMCA entity, long time) {
        // 修复（自动家务完全失效）：原来是 `if (getAssigningPlayer().isEmpty()) abandonJob()`。
        // 而 VillagerBrain.assignJobAuto（系统自动指派，chs.182）**故意**把 CHORE_ASSIGNING_PLAYER
        // 置成 Optional.empty() —— 于是 VillageUpkeep.autoAssignFarming 每 200 tick 派一次活，
        // 下一 tick keepRunning 就把它放弃：HarvestingTask / ChoppingTask / FishingTask / HuntingTask
        // 四个家务只有玩家手动点才跑，autoAssignFarming 成了死代码。
        // 现在只放弃「指派者是个已经不存在的玩家」的情况；系统指派（本来就没有指派者）照常跑。
        villager.getVillagerBrain().getChoreAssigningPlayerId().ifPresent(id -> {
            PlayerEntity assigner = villager.getWorld().getPlayerByUuid(id);
            if (assigner == null || assigner.isRemoved()) {
                MCA.LOGGER.info("Force-stopped chore because assigning player was not present.");
                villager.getVillagerBrain().abandonJob();
            }
        });
    }

    @Override
    protected void run(ServerWorld world, VillagerEntityMCA entity, long time) {
        this.villager = entity;
    }

    Optional<PlayerEntity> getAssigningPlayer() {
        return villager.getVillagerBrain().getJobAssigner();
    }

    void abandonJobWithMessage(String message) {
        getAssigningPlayer().ifPresent(player -> villager.sendChatMessage(player, message));
        villager.getVillagerBrain().abandonJob();
    }
}
