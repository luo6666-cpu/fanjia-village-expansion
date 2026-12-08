package net.mca.entity.ai.brain;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.mojang.datafixers.util.Pair;
import net.mca.Config;
import net.mca.ProfessionsMCA;
import net.mca.entity.EntitiesMCA;
import net.mca.entity.EquipmentSet;
import net.mca.entity.VillagerEntityMCA;
import net.mca.entity.ai.ActivityMCA;
import net.mca.entity.ai.MemoryModuleTypeMCA;
import net.mca.entity.ai.SchedulesMCA;
import net.mca.entity.ai.brain.tasks.*;
import net.mca.entity.ai.brain.tasks.chore.ChoppingTask;
import net.mca.entity.ai.brain.tasks.chore.FishingTask;
import net.mca.entity.ai.brain.tasks.chore.HarvestingTask;
import net.mca.entity.ai.brain.tasks.chore.HuntingTask;
import net.mca.entity.ai.relationship.AgeState;
import net.mca.server.world.data.HouseRegions;
import net.mca.server.world.data.VillageManager;
import net.mca.server.world.data.villageComponents.VillageGuardsManager;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.SpawnGroup;
import net.minecraft.entity.ai.brain.*;
import net.minecraft.entity.ai.brain.sensor.Sensor;
import net.minecraft.entity.ai.brain.sensor.SensorType;
import net.minecraft.entity.ai.brain.task.*;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;
import net.minecraft.village.VillagerProfession;
import net.minecraft.world.poi.PointOfInterestTypes;

import java.util.Optional;

public class VillagerTasksMCA {
    public static final ImmutableList<MemoryModuleType<?>> MEMORY_TYPES = ImmutableList.of(
            MemoryModuleType.HOME,
            MemoryModuleType.JOB_SITE,
            MemoryModuleType.POTENTIAL_JOB_SITE,
            MemoryModuleType.MEETING_POINT,
            MemoryModuleType.MOBS,
            MemoryModuleType.VISIBLE_MOBS,
            MemoryModuleType.VISIBLE_VILLAGER_BABIES,
            MemoryModuleType.NEAREST_PLAYERS,
            MemoryModuleType.NEAREST_VISIBLE_PLAYER,
            MemoryModuleType.NEAREST_VISIBLE_TARGETABLE_PLAYER,
            MemoryModuleType.NEAREST_VISIBLE_WANTED_ITEM,
            MemoryModuleType.WALK_TARGET,
            MemoryModuleType.LOOK_TARGET,
            MemoryModuleType.INTERACTION_TARGET,
            MemoryModuleType.BREED_TARGET,
            MemoryModuleType.PATH,
            MemoryModuleType.DOORS_TO_CLOSE,
            MemoryModuleType.NEAREST_BED,
            MemoryModuleType.HURT_BY,
            MemoryModuleType.HURT_BY_ENTITY,
            MemoryModuleType.NEAREST_HOSTILE,
            MemoryModuleType.SECONDARY_JOB_SITE,
            MemoryModuleType.HIDING_PLACE,
            MemoryModuleType.HEARD_BELL_TIME,
            MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE,
            MemoryModuleType.LAST_SLEPT,
            MemoryModuleType.LAST_WOKEN,
            MemoryModuleType.LAST_WORKED_AT_POI,
            MemoryModuleType.GOLEM_DETECTED_RECENTLY,
            MemoryModuleType.ATTACK_TARGET,
            MemoryModuleType.ATTACK_COOLING_DOWN,
            MemoryModuleTypeMCA.PLAYER_FOLLOWING.get(),
            MemoryModuleTypeMCA.STAYING.get(),
            MemoryModuleTypeMCA.NEAREST_GUARD_ENEMY.get(),
            MemoryModuleTypeMCA.WEARS_ARMOR.get(),
            MemoryModuleTypeMCA.SMALL_BOUNTY.get(),
            MemoryModuleTypeMCA.HIT_BY_PLAYER.get(),
            MemoryModuleTypeMCA.LAST_GRIEVE.get(),
            MemoryModuleTypeMCA.FORCED_HOME.get()
    );

    public static final ImmutableList<SensorType<? extends Sensor<? super VillagerEntity>>> SENSOR_TYPES = ImmutableList.of(
            SensorType.NEAREST_PLAYERS,
            SensorType.NEAREST_ITEMS,
            SensorType.NEAREST_BED,
            SensorType.HURT_BY,
            SensorType.VILLAGER_HOSTILES,
            SensorType.SECONDARY_POIS,
            SensorType.GOLEM_DETECTED,
            ActivityMCA.VILLAGER_BABIES.get(),
            ActivityMCA.EXPLODING_CREEPER.get(),
            ActivityMCA.GUARD_ENEMIES.get()
    );

    public static Brain.Profile<VillagerEntityMCA> createProfile() {
        return Brain.createProfile(MEMORY_TYPES, SENSOR_TYPES);
    }

    public static Brain<VillagerEntityMCA> initializeTasks(VillagerEntityMCA villager, Brain<VillagerEntityMCA> brain) {
        VillagerProfession profession = villager.getVillagerData().getProfession();
        AgeState age = AgeState.byCurrentAge(villager.getBreedingAge());

        boolean noDefault = false;

        if (brain.getOptionalMemory(MemoryModuleTypeMCA.STAYING.get()).isPresent()) {
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getStayingPackage());
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getImportantCorePackage(0.5f));
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getSelfDefencePackage());
            brain.setTaskList(Activity.PANIC, VillagerTasksMCA.getPanicPackage(0.5F));
            noDefault = true;
        } else if (brain.getOptionalMemory(MemoryModuleTypeMCA.PLAYER_FOLLOWING.get()).isPresent()) {
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getFollowingPackage());
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getImportantCorePackage(0.5f));
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getSelfDefencePackage());
            brain.setTaskList(Activity.PANIC, VillagerTasksMCA.getPanicPackage(0.5F));
            noDefault = true;
        } else if (profession == ProfessionsMCA.MERCENARY.get()) {
            brain.setSchedule(SchedulesMCA.GUESTS);
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getImportantCorePackage(0.5F));
            brain.setTaskList(Activity.IDLE, VillagerTasksMCA.getMercenaryPackage(0.5f));
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getGuardCorePackage(villager));
            brain.setTaskList(Activity.PANIC, VillagerTasksMCA.getPanicPackage(0.5F));
            brain.setTaskList(Activity.REST, VillagerTasksMCA.getRestPackage(0.5F), ImmutableSet.of(Pair.of(MemoryModuleType.ATTACK_TARGET, MemoryModuleState.VALUE_ABSENT)));
            brain.setTaskList(ActivityMCA.CHORE.get(), VillagerTasksMCA.getChorePackage());
            noDefault = true;
        } else if (!villager.requiresHome()) {
            brain.setSchedule(SchedulesMCA.GUESTS);
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getImportantCorePackage(0.5F));
            brain.setTaskList(Activity.IDLE, VillagerTasksMCA.getAdventurerPackage(0.5f));
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getSelfDefencePackage());
            brain.setTaskList(Activity.PANIC, VillagerTasksMCA.getPanicPackage(0.5F));
            brain.setTaskList(Activity.REST, VillagerTasksMCA.getRestPackage(0.5F), ImmutableSet.of(Pair.of(MemoryModuleType.ATTACK_TARGET, MemoryModuleState.VALUE_ABSENT)));
            noDefault = true;
        } else if (age == AgeState.BABY) {
            // chs.113 修复：原来这里直接 return brain —— 跳过下面的 setCoreActivities / setDefaultActivity /
            // refreshActivities 和全部任务包，婴儿的 Brain 一个任务都不会启动（不会走、不会玩、不会睡）。
            brain.setSchedule(Schedule.VILLAGER_BABY);
            brain.setTaskList(Activity.PLAY, VillagerTasksMCA.getPlayPackage(0.5F));
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getSelfDefencePackage());
            //todo babies may get a little bit more AI
        } else if (age != AgeState.ADULT) {
            brain.setSchedule(Schedule.VILLAGER_BABY);
            brain.setTaskList(Activity.PLAY, VillagerTasksMCA.getPlayPackage(1.0F));
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getSelfDefencePackage());
        } else if (villager.isWarrior()) {
            brain.setSchedule(SchedulesMCA.getTypeSchedule(villager, SchedulesMCA.GUARD, SchedulesMCA.GUARD_NIGHT));
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getGuardCorePackage(villager));
            brain.setTaskList(Activity.WORK, VillagerTasksMCA.getGuardWorkPackage());
            brain.setTaskList(Activity.PANIC, VillagerTasksMCA.getGuardPanicPackage(0.5f));
            brain.setTaskList(Activity.RAID, VillagerTasksMCA.getGuardWorkPackage());
        } else {
            brain.setSchedule(SchedulesMCA.getTypeSchedule(villager));
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getWorkingCorePackage(profession, 0.5F));
            brain.setTaskList(Activity.WORK, VillagerTasksMCA.getWorkPackage(profession, 0.5F), ImmutableSet.of(Pair.of(MemoryModuleType.JOB_SITE, MemoryModuleState.VALUE_PRESENT)));
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getSelfDefencePackage());
            brain.setTaskList(Activity.RAID, VillagerTasksMCA.getRaidPackage(0.5F));
        }

        brain.setTaskList(ActivityMCA.GRIEVE.get(), VillagerTasksMCA.getGrievingPackage());

        if (!noDefault) {
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getImportantCorePackage(0.5F));
            brain.setTaskList(Activity.CORE, VillagerTasksMCA.getCorePackage(0.5F));
            brain.setTaskList(Activity.MEET, VillagerTasksMCA.getMeetPackage(0.5F), ImmutableSet.of(Pair.of(MemoryModuleType.MEETING_POINT, MemoryModuleState.VALUE_PRESENT)));
            brain.setTaskList(Activity.REST, VillagerTasksMCA.getRestPackage(0.5F), ImmutableSet.of(Pair.of(MemoryModuleType.ATTACK_TARGET, MemoryModuleState.VALUE_ABSENT)));
            brain.setTaskList(Activity.IDLE, VillagerTasksMCA.getIdlePackage(0.5F));
            brain.setTaskList(Activity.PANIC, VillagerTasksMCA.getPanicPackage(0.5F));
            brain.setTaskList(Activity.PRE_RAID, VillagerTasksMCA.getPreRaidPackage(0.5F));
            brain.setTaskList(Activity.HIDE, VillagerTasksMCA.getHidePackage(0.5F));
            brain.setTaskList(ActivityMCA.CHORE.get(), VillagerTasksMCA.getChorePackage());
        }

        brain.setCoreActivities(ImmutableSet.of(Activity.CORE));
        brain.setDefaultActivity(Activity.IDLE);
        brain.doExclusively(Activity.IDLE);
        brain.refreshActivities(villager.getWorld().getTimeOfDay(), villager.getWorld().getTime());

        return brain;
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getStayingPackage() {
        return ImmutableList.of(
                Pair.of(0, new StayTask()),
                getFullLookBehavior()
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getFollowingPackage() {
        return ImmutableList.of(
                Pair.of(0, new FollowTask()),
                getMinimalLookBehavior()
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getImportantCorePackage(float speedModifier) {
        return ImmutableList.of(
                Pair.of(0, new StayAboveWaterTask(0.8F)),
                Config.getInstance().useSmarterDoorAI ? Pair.of(0, new SmarterOpenDoorsTask()) : Pair.of(0, OpenDoorsTask.create()),
                Pair.of(0, new LookAroundTask(45, 90)),
                Pair.of(0, WakeUpTask.create()),
                Pair.of(0, new DeliverMessageTask()),
                Pair.of(1, new WanderOrTeleportToTargetTask()),
                Pair.of(3, new InteractTask(speedModifier)),
                // chs.82：认床/认房改由系统统一分配（VillageUpkeep.assignHouses），这里保留任务但谓词恒 false，不再由"谁靠近谁认"。
                Pair.of(10, new ExtendedFindPointOfInterestTask(registryEntry -> registryEntry.matchesKey(PointOfInterestTypes.HOME), MemoryModuleType.HOME, false, Optional.of((byte) 14), (villager) -> {
                    // update villagers home/bed position
                    villager.getResidency().seekHome();
                }, (entity, pos) -> {
                    // chs.82：不再允许村民自己认床（用户要求：系统分配空房）
                    if (true) {
                        return false;
                    }
                    // chs.39：床在别人划的房屋区域里且没权限 → 不许认（没房的村民不能随便住进别人的房子）
                    if (!HouseRegions.bedAllowedFor((ServerWorld) entity.getWorld(), entity, pos)) {
                        return false;
                    }
                    // verify that this bed is not blocked
                    VillageManager manager = VillageManager.get((ServerWorld) entity.getWorld());
                    if (entity.requiresHome()) {
                        return manager.findNearestVillage(entity).filter(v -> !v.isPositionValidBed(pos)).isEmpty();
                    } else {
                        //villagers without the need of a home may only settle in inns
                        return manager.findNearestVillage(entity).filter(v -> v.getBuildingAt(pos).filter(b -> b.getBuildingType().name().equals("inn")).isPresent()).isPresent();
                    }
                }))
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getCorePackage(float speedModifier) {
        return ImmutableList.of(
                Pair.of(0, new GreetPlayerTask()),
                Pair.of(0, HideWhenBellRingsTask.create()),
                Pair.of(0, StartRaidTask.create()),
                Pair.of(5, WalkToNearestVisibleWantedItemTask.create(speedModifier, false, 4)),
                // chs.82：认床/认房改由系统统一分配（VillageUpkeep.assignHouses），这里保留任务但谓词恒 false，不再由"谁靠近谁认"。
                Pair.of(10, new ExtendedFindPointOfInterestTask(registryEntry -> registryEntry.matchesKey(PointOfInterestTypes.HOME), MemoryModuleType.HOME, false, Optional.of((byte) 14), (villager) -> {
                    // update villagers home/bed position
                    villager.getResidency().seekHome();
                }, (entity, pos) -> {
                    // chs.82：同上，认床一律交给系统
                    if (true) {
                        return false;
                    }
                    // chs.39：床在别人划的房屋区域里且没权限 → 不许认
                    if (!HouseRegions.bedAllowedFor((ServerWorld) entity.getWorld(), entity, pos)) {
                        return false;
                    }
                    // verify that this bed is not blocked
                    VillageManager manager = VillageManager.get((ServerWorld) entity.getWorld());
                    return manager.findNearestVillage(entity).filter(v -> {
                        return v.getBuildingAt(pos).filter(b -> b.getBuildingType().noBeds()).isPresent();
                    }).isEmpty();
                })),
                Pair.of(10, new ExtendedFindPointOfInterestTask(registryEntry -> registryEntry.matchesKey(PointOfInterestTypes.MEETING), MemoryModuleType.MEETING_POINT, true, Optional.of((byte) 14), (villager) -> {
                    //report a town bell, the only building always added
                    villager.getBrain().getOptionalMemory(MemoryModuleType.MEETING_POINT).ifPresent(p -> {
                        if (villager.getWorld().getRegistryKey() == p.getDimension()) {
                            VillageManager manager = VillageManager.get((ServerWorld) villager.getWorld());
                            if (!manager.cache.contains(p.getPos())) {
                                manager.cache.add(p.getPos());
                                manager.processBuilding(p.getPos());
                            }

                            villager.getResidency().seekHome();
                        }
                    });
                }))
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getWorkingCorePackage(VillagerProfession profession, float speedModifier) {
        return ImmutableList.of(
                Pair.of(0, ForgetCompletedPointOfInterestTask.create(profession.heldWorkstation(), MemoryModuleType.JOB_SITE)),
                Pair.of(0, ForgetCompletedPointOfInterestTask.create(profession.acquirableWorkstation(), MemoryModuleType.POTENTIAL_JOB_SITE)),
                // chs.80：删掉原版「工作站点竞争」——它会让同一个工作站上的村民互相比距离，
                // 只有最近的一个能保留 JOB_SITE，其余人被清记忆。多人共用一个工作站必须去掉这条。
                Pair.of(3, new FollowCustomerTask(speedModifier)),
                Pair.of(6, LazyFindPointOfInterestTask.create(profession.acquirableWorkstation(), MemoryModuleType.JOB_SITE, MemoryModuleType.POTENTIAL_JOB_SITE, true, Optional.empty())),
                Pair.of(7, new WalkTowardJobSiteTask(speedModifier)),
                Pair.of(8, TakeJobSiteTask.create(speedModifier)),
                Pair.of(10, GoToWorkTask.create()),
                Pair.of(10, LoseUnimportantJobTask.create())
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getSelfDefencePackage() {
        return ImmutableList.of(
                Pair.of(0, new PanicTask()),
                Pair.of(1, new EquipmentTask(VillagerTasksMCA::isInDanger)),
                Pair.of(2, new ExtendedMeleeAttackTask(15, 2.5F, MemoryModuleType.NEAREST_HOSTILE))
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getGuardCorePackage(VillagerEntityMCA villager) {
        return ImmutableList.of(
                Pair.of(0, new ConditionalTask<>(
                        new PanicTask(),
                        VillagerTasksMCA::guardTooHurt
                )),
                Pair.of(0,
                        new SayTask("villager.retreat", 100, e -> VillagerTasksMCA.guardTooHurt(e) && e.getVillagerBrain().isPanicking())
                ),
                Pair.of(0,
                        new SayTask("villager.attack", 160, e -> !VillagerTasksMCA.guardTooHurt(e) && VillagerTasksMCA.getPreferredTarget(e).isPresent())
                ),
                // self-defence while fleeing
                Pair.of(0, new ConditionalTask<>(
                        new ExtendedMeleeAttackTask(15, 2.5F, MemoryModuleType.NEAREST_HOSTILE),
                        VillagerTasksMCA::guardTooHurt
                )),
                // chs.80：删掉这条「自动发装备」——它会给战士凭空套一套铁甲/铁剑，还会把手里从
                // 军械库拿的枪顶成剑或空手。装备现在由 VillageUpkeep.warriorGear 从军械库取，或捡地上的。
                Pair.of(2, UpdateAttackTargetTask.create(t -> true, VillagerTasksMCA::getPreferredTarget)),
                Pair.of(3, ForgetAttackTargetTask.create(livingEntity -> !VillagerTasksMCA.isPreferredTarget(villager, livingEntity))),
                Pair.of(4, new BowTask<>(20, 12)),
                Pair.of(5, TaskTriggerer.runIf(v -> v.isHolding(Items.CROSSBOW),
                        AttackTask.create(5, 0.75F)
                )),
                // chs.80：拿着枪（且背包里有弹）的战士不再贴脸肉搏——以前会一路走到 3 格内用拳头/剑打，
                // 看起来就像「拿枪却只会近战」。近战任务只在没枪或没弹时才启用。
                Pair.of(6, RangedApproachTask.create(0.75F)),
                Pair.of(7, new ConditionalTask<VillagerEntityMCA>(
                        new ExtendedMeleeAttackTask(20, 2.0F),
                        v -> !v.isArmedWithGun()
                )),
                Pair.of(8, new CrossbowAttackTask<VillagerEntityMCA, VillagerEntityMCA>())
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getGuardWorkPackage() {
        return ImmutableList.of(
                Pair.of(10, new PatrolVillageTask(4, 0.4f)),
                Pair.of(99, ScheduleActivityTask.create())
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getGuardPanicPackage(float speedModifier) {
        float f = speedModifier * 1.5F;
        return ImmutableList.of(
                Pair.of(1, StopPanickingTask.create()),
                Pair.of(2, GoToRememberedPositionTask.createEntityBased(MemoryModuleType.NEAREST_HOSTILE, f, 6, false)),
                Pair.of(2, GoToRememberedPositionTask.createEntityBased(MemoryModuleType.HURT_BY_ENTITY, f, 6, false)),
                Pair.of(3, FindWalkTargetTask.create(f, 2, 2)),
                getMinimalLookBehavior()
        );
    }

    private static boolean guardTooHurt(VillagerEntityMCA villager) {
        return villager.getHealth() < villager.getMaxHealth() * 0.25;
    }

    private static Optional<? extends LivingEntity> getPreferredTarget(VillagerEntityMCA villager) {
        if (guardTooHurt(villager)) {
            return Optional.empty();
        } else {
            Optional<LivingEntity> current = villager.getBrain().getOptionalMemory(MemoryModuleType.ATTACK_TARGET);
            if (current.isPresent() && shouldKeepAttackTarget(villager, current.get())) {
                return current;
            }

            Optional<LivingEntity> primary = villager.getBrain().getOptionalMemory(MemoryModuleTypeMCA.NEAREST_GUARD_ENEMY.get());
            if (primary.isPresent() && shouldRespondToGuardEnemy(villager, primary.get())) {
                return primary;
            } else {
                return Optional.empty();
            }
        }
    }

    private static boolean shouldKeepAttackTarget(VillagerEntityMCA villager, LivingEntity target) {
        return target.isAlive()
               && !target.isRemoved()
               && target.getWorld() == villager.getWorld()
               && villager.canTarget(target)
               && shouldRespondToGuardEnemy(villager, target);
    }

    private static boolean shouldRespondToGuardEnemy(VillagerEntityMCA villager, LivingEntity target) {
        return getActivity(villager) != Activity.REST
               || target.distanceTo(villager) < 8.0
               || villager.getResidency().getHomeVillage().filter(village -> village.isWithinBorder(villager)).isEmpty();
    }

    private static boolean isPreferredTarget(VillagerEntityMCA villager, LivingEntity entity) {
        Optional<? extends LivingEntity> target = getPreferredTarget(villager);
        return target.filter(livingEntity -> livingEntity == entity).isPresent();
    }

    public static boolean isOnDuty(VillagerEntityMCA villager) {
        return getActivity(villager) == Activity.WORK
               || villager.getBrain().getOptionalMemory(MemoryModuleType.ATTACK_TARGET).isPresent()
               || getPreferredTarget(villager).isPresent();
    }

    public static boolean isInDanger(VillagerEntityMCA villager) {
        return villager.getVillagerBrain().isPanicking()
               || villager.getBrain().getOptionalMemory(MemoryModuleType.ATTACK_TARGET).isPresent();
    }

    private static Activity getActivity(VillagerEntityMCA villager) {
        return villager.getBrain().getSchedule().getActivityForTime((int) (villager.getWorld().getTimeOfDay() % 24000L));
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getGrievingPackage() {
        return ImmutableList.of(
                Pair.of(0, new SequenceTask<>(
                        ImmutableMap.of(MemoryModuleType.WALK_TARGET, MemoryModuleState.VALUE_ABSENT),
                        ImmutableList.of(
                                new EnterBuildingTask("graveyard", 0.5f),
                                // chs.204：只拿背包里真实存在的花，不再凭空生成（原来每次哀悼都 new 一朵郁金香）
                                new HoldFlowerTask(),
                                new WanderOrTeleportToTargetTask(),
                                new WaitTask(100, 300),
                                new SayTask("villager.grieving"),
                                new WaitTask(100, 300),
                                new SayTask("villager.grieving"),
                                new WaitTask(100, 300),
                                new SayTask("villager.grieving"),
                                // 修复（物品凭空消失）：原来这里是 HoldItemTask(MAIN_HAND, ItemStack.EMPTY) ——
                                // 它直接 setStackInHand(hand, EMPTY)，而 HoldFlowerTask 刚刚把背包里**真花**
                                // removeStack 到了主手（chs.204 修"无限生成花"时改的）。
                                // 结果：玩家送的花每哀悼一次就蒸发一朵。
                                // 现在把主手的花放回背包（放不下就掉在脚边），不凭空销毁。
                                new LambdaTask<>((v) -> {
                                    ItemStack held = v.getStackInHand(Hand.MAIN_HAND);
                                    if (!held.isEmpty()) {
                                        v.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
                                        ItemStack rest = v.getInventory().addStack(held);
                                        if (!rest.isEmpty()) {
                                            net.minecraft.block.Block.dropStack(v.getWorld(), v.getBlockPos(), rest);
                                        }
                                    }
                                }),
                                new LambdaTask<>((v) -> {
                                    v.getVillagerBrain().justGrieved();
                                    v.getBrain().refreshActivities(v.getWorld().getTimeOfDay(), v.getWorld().getTime());
                                })

                        )
                ))
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getWorkPackage(VillagerProfession profession, float speedModifier) {
        VillagerWorkTask villagerWorkTask;
        if (profession == VillagerProfession.FARMER) {
            villagerWorkTask = new FarmerWorkTask();
        } else {
            villagerWorkTask = new VillagerWorkTask();
        }

        return ImmutableList.of(
                getMinimalLookBehavior(),
                Pair.of(5, new RandomTask<>(
                        ImmutableList.of(Pair.of(villagerWorkTask, 7),
                                Pair.of(GoToIfNearbyTask.create(MemoryModuleType.JOB_SITE, 0.4F, 4), 2),
                                Pair.of(GoToNearbyPositionTask.create(MemoryModuleType.JOB_SITE, 0.4F, 1, 10), 5),
                                Pair.of(GoToSecondaryPositionTask.create(MemoryModuleType.SECONDARY_JOB_SITE, speedModifier, 1, 6, MemoryModuleType.JOB_SITE), 5),
                                Pair.of(new FarmerVillagerTask(), profession == VillagerProfession.FARMER ? 2 : 5),
                                Pair.of(new BoneMealTask(), profession == VillagerProfession.FARMER ? 4 : 7))
                )),
                Pair.of(10, new HoldTradeOffersTask(400, 1600)),
                Pair.of(10, FindInteractionTargetTask.create(EntityType.PLAYER, 4)),
                Pair.of(2, VillagerWalkTowardsTask.create(MemoryModuleType.JOB_SITE, speedModifier, 9, 100, 1200)),
                Pair.of(3, new GiveGiftsToHeroTask(100)),
                Pair.of(99, ScheduleActivityTask.create())
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getPlayPackage(float speedModifier) {
        return ImmutableList.of(
                Pair.of(0, new WanderAroundTask(80, 120)),
                getFullLookBehavior(),
                Pair.of(5, PlayWithVillagerBabiesTask.create()),
                Pair.of(5, new RandomTask<>(
                        ImmutableMap.of(MemoryModuleType.VISIBLE_VILLAGER_BABIES, MemoryModuleState.VALUE_ABSENT),
                        ImmutableList.of(
                                Pair.of(FindEntityTask.create(EntityType.VILLAGER, 8, MemoryModuleType.INTERACTION_TARGET, speedModifier, 2), 2),
                                Pair.of(FindEntityTask.create(EntityType.CAT, 8, MemoryModuleType.INTERACTION_TARGET, speedModifier, 2), 1),
                                Pair.of(FindWalkTargetTask.create(speedModifier), 1),
                                Pair.of(GoTowardsLookTargetTask.create(speedModifier, 2), 1),
                                Pair.of(new JumpInBedTask(speedModifier), 2),
                                Pair.of(new WaitTask(20, 40), 2)
                        ))),
                Pair.of(99, ScheduleActivityTask.create())
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getRestPackage(float speed) {
        return ImmutableList.of(
                // try to reach the bed, and if not a set home, forget if out of range
                Pair.of(2, ExtendedWalkTowardsTask.create(MemoryModuleType.HOME, speed, 1, Config.getInstance().getVillagerPathfindingDistance(), 1200, (v) -> {
                    Optional<Boolean> memory = v.getBrain().getOptionalMemory(MemoryModuleTypeMCA.FORCED_HOME.get());
                    boolean forced = memory != null && memory.isPresent();
                    if (forced) {
                        v.sendChatToAllAround("villager.cant_find_bed");
                    }
                    return !forced;
                }, v -> {
                    v.getResidency().seekHome();
                }, ExtendedWalkTowardsTask::findBedStandPosition)),
                //verify the bed, occupancies state and similar
                Pair.of(3, new ConditionalSingleTickTask<>(ExtendedForgetCompletedPointOfInterestTask.create(
                        registryEntry -> registryEntry.matchesKey(PointOfInterestTypes.HOME), MemoryModuleType.HOME, (entity) -> {
                            // update villagers home/bed position
                            if (entity instanceof VillagerEntityMCA villager) {
                                villager.getResidency().seekHome();
                            }
                        }), (v) -> {
                    Optional<Boolean> memory = v.getBrain().getOptionalMemory(MemoryModuleTypeMCA.FORCED_HOME.get());
                    //noinspection OptionalAssignedToNull
                    return memory == null || memory.isEmpty();
                })),
                Pair.of(3, new SleepTask()),
                Pair.of(5, new RandomTask<>(ImmutableMap.of(MemoryModuleType.HOME, MemoryModuleState.VALUE_ABSENT), ImmutableList.of(
                        Pair.of(WalkHomeTask.create(speed), 1),
                        Pair.of(WanderIndoorsTask.create(speed), 4),
                        Pair.of(GoToPointOfInterestTask.create(speed, 4), 2),
                        // 无家可归的村民夜里也要走动：以前这里只有“等”能跑，于是他们会傻站在原地
                        Pair.of(new WanderAroundTask(), 3),
                        Pair.of(new WaitTask(20, 40), 2)))),
                Pair.of(99, ScheduleActivityTask.create()));
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getMeetPackage(float speedModifier) {
        return ImmutableList.of(
                Pair.of(2, new RandomTask<>(ImmutableList.of(
                        Pair.of(GoToIfNearbyTask.create(MemoryModuleType.MEETING_POINT, 0.4F, 40), 2),
                        Pair.of(MeetVillagerTask.create(), 2))
                )),
                Pair.of(10, new HoldTradeOffersTask(400, 1600)),
                Pair.of(10, FindInteractionTargetTask.create(EntityType.PLAYER, 4)),
                Pair.of(2, VillagerWalkTowardsTask.create(MemoryModuleType.MEETING_POINT, speedModifier, 6, 100, 200)),
                Pair.of(3, new GiveGiftsToHeroTask(100)),
                Pair.of(3, ForgetCompletedPointOfInterestTask.create(registryEntry -> registryEntry.matchesKey(PointOfInterestTypes.MEETING), MemoryModuleType.MEETING_POINT)),
                Pair.of(3, new CompositeTask<>(
                        ImmutableMap.of(),
                        ImmutableSet.of(MemoryModuleType.INTERACTION_TARGET),
                        CompositeTask.Order.ORDERED,
                        CompositeTask.RunMode.RUN_ONE,
                        ImmutableList.of(Pair.of(new GatherItemsVillagerTask(), 1)) // GOSSIP TASK
                )),
                getFullLookBehavior(),
                Pair.of(99, ScheduleActivityTask.create())
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getIdlePackage(float speedModifier) {
        return ImmutableList.of(
                Pair.of(1, new EnterFavoredBuildingTask(0.5f)),
                Pair.of(2, new RandomTask<>(ImmutableList.of(
                        Pair.of(FindEntityTask.create(EntitiesMCA.FEMALE_VILLAGER.get(), 8, MemoryModuleType.INTERACTION_TARGET, speedModifier, 2), 2),
                        Pair.of(FindEntityTask.create(EntitiesMCA.MALE_VILLAGER.get(), 8, MemoryModuleType.INTERACTION_TARGET, speedModifier, 2), 2),
                        Pair.of(FindEntityTask.create(EntityType.CAT, 8, MemoryModuleType.INTERACTION_TARGET, speedModifier, 2), 1),
                        Pair.of(FindWalkTargetTask.create(speedModifier), 1),
                        Pair.of(GoTowardsLookTargetTask.create(speedModifier, 2), 1),
                        Pair.of(new JumpInBedTask(speedModifier), 1),
                        Pair.of(new WaitTask(30, 60), 1))
                )),
                Pair.of(3, new GiveGiftsToHeroTask(100)),
                Pair.of(3, FindInteractionTargetTask.create(EntityType.PLAYER, 4)),
                Pair.of(3, new HoldTradeOffersTask(400, 1600)),
                Pair.of(3, new GrieveTask()),
                Pair.of(3, new CompositeTask<>(ImmutableMap.of(),
                        ImmutableSet.of(MemoryModuleType.INTERACTION_TARGET),
                        CompositeTask.Order.ORDERED,
                        CompositeTask.RunMode.RUN_ONE,
                        ImmutableList.of(
                                Pair.of(new GatherItemsVillagerTask(), 1))
                )),
                getFullLookBehavior(),
                Pair.of(99, ScheduleActivityTask.create())
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getPanicPackage(float speedModifier) {
        float f = speedModifier * 1.5F;
        return ImmutableList.of(
                Pair.of(0, StopPanickingTask.create()),
                Pair.of(1, GoToRememberedPositionTask.createEntityBased(MemoryModuleType.NEAREST_HOSTILE, f, 6, false)),
                Pair.of(1, GoToRememberedPositionTask.createEntityBased(MemoryModuleType.HURT_BY_ENTITY, f, 6, false)),
                Pair.of(3, FindWalkTargetTask.create(f, 2, 2)),
                getMinimalLookBehavior()
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getPreRaidPackage(float speedModifier) {
        return ImmutableList.of(
                Pair.of(0, RingBellTask.create()),
                Pair.of(0, new RandomTask<>(ImmutableList.of(
                        Pair.of(VillagerWalkTowardsTask.create(MemoryModuleType.MEETING_POINT, speedModifier * 1.5F, 2, 150, 200), 6),
                        Pair.of(FindWalkTargetTask.create(speedModifier * 1.5F), 2))
                )),
                getMinimalLookBehavior(),
                Pair.of(99, EndRaidTask.create())
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getRaidPackage(float speedModifier) {
        return ImmutableList.of(
                Pair.of(0, new RandomTask<>(ImmutableList.of(
                        Pair.of(SeekSkyTask.create(speedModifier), 5),
                        Pair.of(FindWalkTargetTask.create(speedModifier * 1.1F), 2)
                ))),
                Pair.of(0, new CelebrateRaidWinTask(600, 600)),
                Pair.of(2, HideInHomeTask.create(24, speedModifier * 1.4F, 1)),
                getMinimalLookBehavior(),
                Pair.of(99, EndRaidTask.create())
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getHidePackage(float speedModifier) {
        return ImmutableList.of(
                Pair.of(0, ForgetBellRingTask.create(15, 3)),
                Pair.of(1, HideInHomeTask.create(32, speedModifier * 1.25F, 2)),
                getMinimalLookBehavior()
        );
    }

    public static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getChorePackage() {
        return ImmutableList.of(
                Pair.of(0, new ChoppingTask()),
                Pair.of(0, new FishingTask()),
                Pair.of(0, new HarvestingTask()),
                Pair.of(0, new HuntingTask())
        );
    }

    private static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getAdventurerPackage(float speedModifier) {
        return ImmutableList.of(
                Pair.of(5, FindEntityTask.create(EntitiesMCA.FEMALE_VILLAGER.get(), 8, MemoryModuleType.INTERACTION_TARGET, speedModifier, 2)),
                Pair.of(5, FindEntityTask.create(EntitiesMCA.MALE_VILLAGER.get(), 8, MemoryModuleType.INTERACTION_TARGET, speedModifier, 2)),
                Pair.of(5, FindEntityTask.create(EntityType.CAT, 8, MemoryModuleType.INTERACTION_TARGET, speedModifier, 2)),
                Pair.of(5, FindWalkTargetTask.create(speedModifier)),
                Pair.of(5, GoTowardsLookTargetTask.create(speedModifier, 2)),
                Pair.of(5, new EnterBuildingTask("inn", 0.5f))
        );
    }

    private static ImmutableList<Pair<Integer, ? extends Task<? super VillagerEntityMCA>>> getMercenaryPackage(float speedModifier) {
        return ImmutableList.of(
                Pair.of(5, FindWalkTargetTask.create(speedModifier)),
                Pair.of(5, GoTowardsLookTargetTask.create(speedModifier, 2))
        );
    }

    // Reference: VillagerTaskListProvider#createFreeFollowTask
    private static Pair<Integer, Task<LivingEntity>> getFullLookBehavior() {
        return Pair.of(5, new RandomTask<>(ImmutableList.of(
                Pair.of(LookAtMobTask.create(EntityType.CAT, 8.0F), 8),
                Pair.of(LookAtMobTask.create(EntityType.VILLAGER, 8.0F), 2),
                Pair.of(LookAtMobTask.create(EntityType.PLAYER, 8.0F), 2),
                Pair.of(LookAtMobTask.create(SpawnGroup.CREATURE, 8.0F), 1),
                Pair.of(LookAtMobTask.create(SpawnGroup.WATER_CREATURE, 8.0F), 1),
                Pair.of(LookAtMobTask.create(SpawnGroup.WATER_AMBIENT, 8.0F), 1),
                Pair.of(LookAtMobTask.create(SpawnGroup.MONSTER, 8.0F), 1),
                Pair.of(new WaitTask(30, 60), 2)))
        );
    }

    // Reference: VillagerTaskListProvider#createBusyFollowTask
    private static Pair<Integer, Task<LivingEntity>> getMinimalLookBehavior() {
        return Pair.of(5, new RandomTask<>(ImmutableList.of(
                Pair.of(LookAtMobTask.create(EntityType.VILLAGER, 8.0F), 2),
                Pair.of(LookAtMobTask.create(EntityType.PLAYER, 8.0F), 2),
                Pair.of(new WaitTask(30, 60), 8)))
        );
    }
}
