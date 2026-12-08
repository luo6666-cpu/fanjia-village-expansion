package net.mca.entity.ai;

import net.mca.Config;
import net.mca.entity.VillagerEntityMCA;
import net.mca.server.world.data.GraveyardManager;
import net.mca.server.world.data.Village;
import net.mca.server.world.data.VillageManager;
import net.mca.util.network.datasync.CDataManager;
import net.mca.util.network.datasync.CDataParameter;
import net.mca.util.network.datasync.CParameter;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ai.brain.MemoryModuleType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.GlobalPos;
import net.minecraft.village.VillagerProfession;
import net.minecraft.world.poi.PointOfInterestStorage;
import net.minecraft.world.poi.PointOfInterestTypes;

import java.util.Optional;
import java.util.stream.Stream;

/**
 * Villagers need a place to live too.
 */
public class Residency {
    private static final CDataParameter<Integer> VILLAGE = CParameter.create("buildings", -1);
    /**
     * 阵营名 = 所属村庄的名字（chs.81）。同步到客户端，供名牌/界面显示「[青石村] 张三」。
     * 客户端不能自己查村庄（渲染线程拿不到 ServerWorld），所以必须走同步标记。
     */
    private static final CDataParameter<String> FACTION_NAME = CParameter.create("factionName", "");

    public static <E extends Entity> CDataManager.Builder<E> createTrackedData(CDataManager.Builder<E> builder) {
        return builder.addAll(VILLAGE, FACTION_NAME);
    }

    /** 阵营名（村名）；没有村庄时为空串。 */
    public String getFactionName() {
        return entity.getTrackedValue(FACTION_NAME);
    }

    public void setFactionName(String name) {
        entity.setTrackedValue(FACTION_NAME, name == null ? "" : name);
    }

    private final VillagerEntityMCA entity;

    public Residency(VillagerEntityMCA entity) {
        this.entity = entity;
    }

    public BlockPos getWorkplace() {
        return entity.getBrain()
                .getOptionalMemory(MemoryModuleType.JOB_SITE)
                .map(GlobalPos::getPos)
                .orElse(BlockPos.ORIGIN);
    }

    public void setWorkplace(ServerPlayerEntity player) {
        PointOfInterestStorage pointOfInterestStorage = ((ServerWorld) player.getWorld()).getPointOfInterestStorage();
        // chs.80：工作地点不再独占。原版 HAS_SPACE 只给一台工作站留一个"位置"，
        // 只要有一个村民占了就变成"已被占用"，第二个村民就报 interaction.setworkplace.failed。
        // 改成 ANY = 不管有没有人用，最近的工作站都能指给他（多人共用一个工作站）。
        pointOfInterestStorage.getNearestPosition(VillagerProfession.NONE.acquirableWorkstation(), a -> true, entity.getBlockPos(), 8, PointOfInterestStorage.OccupationStatus.ANY).ifPresentOrElse(blockPos -> {
                    pointOfInterestStorage.getType(blockPos).ifPresent(pointOfInterestType -> {
                        pointOfInterestStorage.getPosition(VillagerProfession.NONE.acquirableWorkstation(), (registryEntry, blockPos2) -> {
                            return blockPos2.equals(blockPos);
                        }, blockPos, 1);

                        // Forget current site
                        entity.releaseTicketFor(MemoryModuleType.POTENTIAL_JOB_SITE);
                        entity.getBrain().forget(MemoryModuleType.POTENTIAL_JOB_SITE);
                        entity.releaseTicketFor(MemoryModuleType.JOB_SITE);
                        entity.getBrain().forget(MemoryModuleType.JOB_SITE);

                        // Set
                        GlobalPos globalPos = GlobalPos.create(player.getWorld().getRegistryKey(), blockPos);
                        entity.getBrain().remember(MemoryModuleType.JOB_SITE, globalPos);
                        player.getWorld().sendEntityStatus(entity, (byte) 14);
                        MinecraftServer minecraftServer = player.getWorld().getServer();
                        Optional.ofNullable(minecraftServer.getWorld(globalPos.getDimension())).flatMap(world -> {
                            return world.getPointOfInterestStorage().getType(globalPos.getPos());
                        }).flatMap(registryEntry -> {
                            return Registries.VILLAGER_PROFESSION.stream().filter(profession -> {
                                return profession.heldWorkstation().test(registryEntry);
                            }).findFirst();
                        }).ifPresent(profession -> {
                            VillagerProfession oldProfession = entity.getVillagerData().getProfession();
                            if (oldProfession == profession) {
                                return;
                            }
                            int level = entity.getVillagerData().getLevel();
                            entity.setVillagerData(entity.getVillagerData().withProfession(profession).withLevel(1));
                            entity.setOffers(null);
                            entity.getOffers();
                            for (int l = 1; l < level; l++) {
                                entity.customLevelUp();
                            }
                            entity.reinitializeBrain((ServerWorld) player.getWorld());
                        });

                        // Success
                        entity.sendChatMessage(player, "interaction.setworkplace.success");
                    });
                },
                () -> {
                    entity.sendChatMessage(player, "interaction.setworkplace.failed");
                });
    }

    /**
     * 村民所属村庄。
     *
     * <p>chs.103 **客户端安全**：这个方法以前直接 {@code (ServerWorld) entity.getWorld()}，
     * 而客户端的世界是 {@code ClientLevel} —— 任何客户端路径调用它都会
     * {@code ClassCastException: ClientLevel cannot be cast to ServerLevel} 崩客户端。
     * 已知踩雷点：{@code VillagerEntityMCA.tick} 的每 100 tick 阵营同步、
     * 以及 {@code VillagerLikeEntityMCARenderer.renderLabelIfPresent} 的名签渲染（chs.79 就崩过）。
     *
     * <p>客户端没有服务端村庄对象，直接返回空即可 —— 显示用的阵营名/村长标记本来就走
     * {@code FACTION_NAME} / {@code IS_MAYOR} 这些同步过的 tracked value，不依赖这里。
     */
    public Optional<Village> getHomeVillage() {
        if (!(entity.getWorld() instanceof ServerWorld serverWorld)) {
            return Optional.empty();
        }
        return VillageManager.get(serverWorld).getOrEmpty(entity.getTrackedValue(VILLAGE));
    }

    /**
     * Joins the closest village, if in range
     */
    public void seekHome() {
        if (entity.requiresHome() && entity.getWorld() instanceof ServerWorld serverWorld) {
            VillageManager manager = VillageManager.get(serverWorld);
            Optional<Village> current = getHomeVillage();
            Optional<Village> target = getHome()
                    .filter(home -> home.getDimension() == entity.getWorld().getRegistryKey())
                    .flatMap(home -> manager.findNearestVillage(home.getPos(), Village.BORDER_MARGIN))
                    .or(() -> current)
                    .or(() -> manager.findNearestVillage(entity));

            target.ifPresent(v -> {
                if (current.filter(existing -> existing.getId() == v.getId()).isEmpty()) {
                    leaveHome();
                }
                v.updateResident(entity);
                entity.setTrackedValue(VILLAGE, v.getId());
                setFactionName(v.getName());
            });
        }
    }

    /**
     * 直接入籍到指定村庄（chs.82）：战争并国、跨村结婚时用。
     * 会同步 VILLAGE 追踪值、登记居民、刷新阵营名。
     */
    public void joinVillage(net.mca.server.world.data.Village village) {
        if (village == null) {
            return;
        }
        entity.setTrackedValue(VILLAGE, village.getId());
        village.updateResident(entity);
        setFactionName(village.getName());
    }

    public void leaveHome() {
        Optional<Village> village = getHomeVillage();
        village.ifPresent(v -> {
            v.removeResident(entity);
        });
        entity.setTrackedValue(VILLAGE, -1);
        setFactionName("");
    }

    public void tick() {
        //report buildings close by
        if (entity.age % 600 == 0 && entity.requiresHome()) {
            Optional<Village> village = getHomeVillage();
            if (village.isEmpty() && Config.getInstance().enableAutoScanByDefault || village.filter(Village::isAutoScan).isPresent()) {
                reportBuildings();
            }

            //seek a home
            if (village.isEmpty()) {
                seekHome();
            }
        }

        //slowly inject village boni
        if (entity.age % 1200 == 0) {
            getHomeVillage().ifPresentOrElse(village -> {
                //fetch mood from the village storage
                int mood = village.popMood();
                if (mood != 0) {
                    entity.getVillagerBrain().modifyMoodValue(mood);
                }

                //fetch hearts
                entity.getWorld().getPlayers().forEach(player -> {
                    int rep = village.popHearts(player);
                    if (rep != 0) {
                        entity.getVillagerBrain().getMemoriesForPlayer(player).modHearts(rep);
                    }
                });

                //update the reputation
                entity.getWorld().getPlayers().forEach(player -> {
                    //currently, only hearts are considered, maybe additional factors can affect that too
                    int hearts = entity.getVillagerBrain().getMemoriesForPlayer(player).getHearts();
                    village.setReputation(player, entity, hearts);
                });
            }, this::leaveHome);
        }
    }

    //report potential buildings within this villagers reach
    private void reportBuildings() {
        VillageManager manager = VillageManager.get((ServerWorld) entity.getWorld());

        //fetch all near POIs
        Stream<BlockPos> stream = ((ServerWorld) entity.getWorld()).getPointOfInterestStorage().getPositions(
                type -> true,
                p -> !manager.cache.contains(p),
                entity.getBlockPos(),
                48,
                PointOfInterestStorage.OccupationStatus.ANY);

        //check if it is a building
        stream.forEach(manager::reportBuilding);

        // also add tombstones
        GraveyardManager.get((ServerWorld) entity.getWorld()).reportToVillageManager(entity);
    }

    public void setHome(ServerPlayerEntity player) {
        if (!entity.requiresHome()) {
            entity.sendChatMessage(player, "interaction.sethome.temporary");
            return;
        }

        // also trigger a building refresh, because why not
        VillageManager manager = VillageManager.get((ServerWorld) player.getWorld());
        manager.processBuilding(player.getBlockPos(), true, false);

        seekHome();

        //check if a bed can be found
        PointOfInterestStorage pointOfInterestStorage = ((ServerWorld) player.getWorld()).getPointOfInterestStorage();
        Optional<BlockPos> position = pointOfInterestStorage.getPositions(registryEntry -> registryEntry.matchesKey(PointOfInterestTypes.HOME), p -> true, player.getBlockPos(), 8, PointOfInterestStorage.OccupationStatus.HAS_SPACE).findAny();
        if (position.isPresent()) {
            entity.sendChatMessage(player, "interaction.sethome.success");

            // Forget the old one
            entity.getBrain().getOptionalMemory(MemoryModuleType.HOME).ifPresent(p -> {
                entity.releaseTicketFor(MemoryModuleType.HOME);
                entity.getBrain().forget(MemoryModuleType.HOME);
            });

            // Remember the new one
            pointOfInterestStorage.getPosition(registryEntry -> registryEntry.matchesKey(PointOfInterestTypes.HOME), (p, q) -> true, position.get(), 1);
            entity.getBrain().remember(MemoryModuleType.HOME, GlobalPos.create(entity.getWorld().getRegistryKey(), position.get()));
            entity.getBrain().remember(MemoryModuleTypeMCA.FORCED_HOME.get(), true);

            seekHome();
        } else {
            entity.getBrain().forget(MemoryModuleTypeMCA.FORCED_HOME.get());

            getHomeVillage().map(v -> v.getBuildingAt(entity.getBlockPos())).filter(Optional::isPresent).map(Optional::get).filter(b -> b.getBuildingType().noBeds()).ifPresentOrElse(building -> {
                entity.sendChatMessage(player, "interaction.sethome.bedfail." + building.getBuildingType().name());
            }, () -> {
                entity.sendChatMessage(player, "interaction.sethome.bedfail");
            });
        }
    }

    public Optional<GlobalPos> getHome() {
        return entity.getMCABrain().getOptionalMemory(MemoryModuleType.HOME);
    }

    public void goHome(PlayerEntity player) {
        entity.getVillagerBrain().setMoveState(MoveState.MOVE, player);
        entity.getInteractions().stopInteracting();
        getHome().filter(p -> p.getDimension() == entity.getWorld().getRegistryKey()).ifPresentOrElse(home -> {
            entity.moveTowards(home.getPos());
            entity.sendChatMessage(player, "interaction.gohome.success");
        }, () -> entity.sendChatMessage(player, "interaction.gohome.fail.nohome"));
    }
}
