package net.mca.server.world.data;

import net.mca.Config;
import net.mca.MCA;
import net.mca.advancement.criterion.CriterionMCA;
import net.mca.resources.BuildingTypes;
import net.mca.resources.data.BuildingType;
import net.mca.server.ReaperSpawner;
import net.mca.server.SpawnQueue;
import net.mca.util.NbtHelper;
import net.mca.util.WorldUtils;
import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.SpawnRestriction;
import net.minecraft.entity.mob.IllagerEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.registry.Registries;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.Difficulty;
import net.minecraft.world.Heightmap;
import net.minecraft.world.PersistentState;
import net.minecraft.world.SpawnHelper;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class VillageManager extends PersistentState implements Iterable<Village> {
    private final Map<Integer, Village> villages = new HashMap<>();

    public final Set<BlockPos> cache = ConcurrentHashMap.newKeySet();

    private final List<BlockPos> buildingQueue = new LinkedList<>();

    private int lastBuildingId;
    private int lastVillageId;

    private final ServerWorld world;

    private final ReaperSpawner reapers;

    private int buildingCooldown = 21;

    public static VillageManager get(ServerWorld world) {
        return WorldUtils.loadData(world, nbt -> new VillageManager(world, nbt), VillageManager::new, "mca_villages");
    }

    VillageManager(ServerWorld world) {
        this.world = world;
        reapers = new ReaperSpawner(this);
    }

    VillageManager(ServerWorld world, NbtCompound nbt) {
        this.world = world;
        lastBuildingId = nbt.getInt("lastBuildingId");
        lastVillageId = nbt.getInt("lastVillageId");
        reapers = nbt.contains("reapers", NbtElement.COMPOUND_TYPE) ? new ReaperSpawner(this, nbt.getCompound("reapers")) : new ReaperSpawner(this);

        NbtList villageList = nbt.getList("villages", NbtElement.COMPOUND_TYPE);
        for (int i = 0; i < villageList.size(); i++) {
            Village village = new Village(villageList.getCompound(i), world);
            if (village.getBuildings().isEmpty()) {
                MCA.LOGGER.warn("Empty village detected (" + village.getName() + "), removing...");
                markDirty();
            } else {
                villages.put(village.getId(), village);
            }
        }
    }

    public ReaperSpawner getReaperSpawner() {
        return reapers;
    }

    public Optional<Village> getOrEmpty(int id) {
        return Optional.ofNullable(villages.get(id));
    }

    public boolean removeVillage(int id) {
        if (villages.remove(id) != null) {
            cache.clear();
            return true;
        }
        return false;
    }

    @Override
    public Iterator<Village> iterator() {
        return villages.values().iterator();
    }

    public Stream<Village> findVillages(Predicate<Village> predicate) {
        return villages.values().stream().filter(predicate);
    }

    public Optional<Village> findNearestVillage(Entity entity) {
        BlockPos p = entity.getBlockPos();
        // chs.113 修复：原来 (int)(double 差) 当比较器，差 < 1 时判相等 → 边界上选错村
        return findVillages(v -> v.isWithinBorder(entity))
                .min(Comparator.comparingDouble(v -> v.getCenter().getSquaredDistance(p)));
    }

    public Optional<Village> findNearestVillage(BlockPos p, int margin) {
        return findVillages(v -> v.isWithinBorder(p, margin))
                .min(Comparator.comparingDouble(v -> v.getCenter().getSquaredDistance(p)));
    }

    public boolean isWithinHorizontalBoundaries(BlockPos p) {
        return villages.values().stream().anyMatch(v -> v.getBox().expand(0, 1000, 0).contains(p));
    }

    @Override
    public NbtCompound writeNbt(NbtCompound nbt) {
        nbt.putInt("lastBuildingId", lastBuildingId);
        nbt.putInt("lastVillageId", lastVillageId);
        nbt.put("villages", NbtHelper.fromList(villages.values(), Village::save));
        nbt.put("reapers", reapers.writeNbt());
        return nbt;
    }

    /**
     * 战争调度（chs.82）：摩擦累积 → 自动宣战；停火超时；战败并国。
     *
     * <p>每 200 tick（10 秒）跑一次轻量检查，每天（24000 tick）结算一次摩擦。
     */
    private void warTick(long time) {
        // —— 每 10 秒：停火超时 / 对手消失 / 战败 ——
        if (time % 200 == 0) {
            for (Village village : new ArrayList<>(villages.values())) {
                if (!village.isAtWar()) {
                    continue;
                }
                long maxTicks = (long) Math.max(1, Config.getInstance().warMaxDays) * 24000L;
                if (village.getWarStartedAt() > 0 && time - village.getWarStartedAt() > maxTicks) {
                    peaceAll(village, "战争久拖不决，双方停火");
                    continue;
                }
                boolean anyOpponent = false;
                for (int target : village.getWarTargets()) {
                    if (getOrEmpty(target).isPresent()) {
                        anyOpponent = true;
                        break;
                    }
                }
                if (!anyOpponent) {
                    village.makePeace();
                    continue;
                }
                // 战败判定：伤亡 ≥ 战前人口 × warDefeatCasualtyRatio → 并入对方
                if (village.isWarDefeated()) {
                    defeat(village);
                }
            }
        }

        // —— 每天：摩擦累积 / 自动宣战 ——
        int threshold = Config.getInstance().warTensionThreshold;
        if (threshold <= 0) {
            return;
        }
        long day = time / 24000L;
        List<Village> list = new ArrayList<>(villages.values());
        for (Village village : list) {
            if (village.getLastTensionDay() == day) {
                continue;
            }
            village.setLastTensionDay(day);
            Village bestTarget = null;
            for (Village other : list) {
                if (other.getId() == village.getId() || village.isAtWarWith(other.getId())) {
                    continue;
                }
                int delta = tensionDelta(village, other);
                if (delta == 0) {
                    continue;
                }
                village.addTension(other.getId(), delta);
                if (village.getTension(other.getId()) >= threshold) {
                    if (bestTarget == null || village.getTension(other.getId()) > village.getTension(bestTarget.getId())) {
                        bestTarget = other;
                    }
                }
            }
            if (bestTarget != null) {
                declareWar(village, bestTarget, "长期摩擦（边境/资源/摩擦累积）");
            }
        }
    }

    /** 一天的摩擦增量（负值 = 缓和）。设计目标：日子过得好就降温，地挨地、人变多就升温。 */
    private int tensionDelta(Village village, Village other) {
        var centerA = village.getCenter();
        var centerB = other.getCenter();
        double distance = Math.sqrt(centerA.getSquaredDistance(centerB));
        if (distance > Config.getInstance().warTensionRange) {
            return 0;
        }
        int delta = 0;
        // 1) 挨得近就有摩擦（近邻天然紧张）
        delta += distance < 256 ? 2 : 1;
        // 2) 村界扩张到互相贴近（外扩 32 格后有交集）
        var boxA = village.getBox().expand(32);
        var boxB = other.getBox().expand(32);
        if (boxA.intersects(boxB)) {
            delta += 2;
        }
        // 3) 人口压力：两边都上规模就抢地
        if (village.getPopulation() >= 25 && other.getPopulation() >= 25) {
            delta += 1;
        }
        // 4) 跨村联姻是稳定器
        if (hasCrossMarriage(village, other)) {
            delta -= 3;
        }
        // 5) 边境小摩擦（概率事件）
        if (world.random.nextFloat() < 0.08f) {
            delta += 4;
        }
        // 6) 自然缓和：没有上面的事就慢慢降
        if (delta == 1) {
            delta = -1;
        }
        return delta;
    }

    /** 两村之间有没有跨村婚姻（只看村民的配偶所在村，成本可接受：只在每天结算时跑）。 */
    private boolean hasCrossMarriage(Village village, Village other) {
        for (Village v : new Village[]{village, other}) {
            for (net.mca.entity.VillagerEntityMCA resident : v.getResidents(world)) {
                var spouse = resident.getRelationships().getPartner().orElse(null);
                if (spouse instanceof net.mca.entity.VillagerEntityMCA spouseVillager) {
                    int spouseVillage = spouseVillager.getResidency().getHomeVillage()
                            .map(Village::getId).orElse(-1);
                    if (spouseVillage == village.getId() || spouseVillage == other.getId()) {
                        if (spouseVillage != v.getId()) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** 宣战（互相置位）+ 广播 + 编年史。 */
    public void declareWar(Village attacker, Village defender, String reason) {
        long now = world.getTime();
        attacker.declareWar(defender.getId(), now);
        defender.declareWar(attacker.getId(), now);
        attacker.clearTension(defender.getId());
        defender.clearTension(attacker.getId());
        attacker.markDirty();
        defender.markDirty();

        String msg = "【战争】" + attacker.getName() + " 向 " + defender.getName() + " 宣战（" + reason
                + "）！双方进入战时状态。";
        world.getServer().getPlayerManager().broadcast(Text.literal(msg), false);
        MCA.LOGGER.info("[MCA/War] {}", msg);
        attacker.getCivilRegistry().ifPresent(r -> r.addText(Text.literal(msg)));
        defender.getCivilRegistry().ifPresent(r -> r.addText(Text.literal(msg)));
    }

    /** 停火（双向清理）。 */
    private void peaceAll(Village village, String reason) {
        for (int target : village.getWarTargets()) {
            getOrEmpty(target).ifPresent(other -> {
                other.endWarWith(village.getId());
                other.markDirty();
            });
        }
        village.makePeace();
        String msg = "【战争】" + village.getName() + " " + reason + "，发展速度回到常态。";
        world.getServer().getPlayerManager().broadcast(Text.literal(msg), false);
        village.getCivilRegistry().ifPresent(r -> r.addText(Text.literal(msg)));
    }

    /**
     * 战败并国（chs.82）：伤亡达到 60% → 把战败方**整体并入**胜方（居民/建筑/声望/编年史全保留），
     * 然后从村庄列表里移除。这是"我的国家归并给对方"的实现。
     */
    private void defeat(Village loser) {
        int[] targets = loser.getWarTargets();
        if (targets.length == 0) {
            return;
        }
        Village winner = getOrEmpty(targets[0]).orElse(null);
        if (winner == null) {
            loser.makePeace();
            return;
        }
        // 先记下要接收的居民，再并（merge 会把 residents/buildings 全搬过去）
        winner.merge(loser);
        // 居民归属改到胜方（tracked VILLAGE + 阵营名）
        for (net.mca.entity.VillagerEntityMCA resident : loser.getResidents(world)) {
            resident.getResidency().joinVillage(winner);
        }
        // 解除其它交战关系，避免别的村还指着这个已经不存在的 id
        for (Village other : this) {
            if (other.isAtWarWith(loser.getId())) {
                other.endWarWith(loser.getId());
            }
            other.clearTension(loser.getId());
        }
        String msg = "【战争】" + loser.getName() + " 伤亡过半（" + loser.getWarCasualties() + "/"
                + loser.getWarStartPopulation() + "），已并入 " + winner.getName() + "。";
        world.getServer().getPlayerManager().broadcast(Text.literal(msg), false);
        MCA.LOGGER.info("[MCA/War] {}", msg);
        winner.getCivilRegistry().ifPresent(r -> r.addText(Text.literal(msg)));
        removeVillage(loser.getId());
    }

    /**
     * Updates all the villages in the world.
     */
    public void tick() {
        //keep track of where player are currently
        if (world.getTimeOfDay() % 100 == 0) {
            world.getPlayers().forEach(player ->
                    PlayerSaveData.get(player).updateLastSeenVillage(this, player)
            );
        }

        //send bounty hunters
        if (world.getTimeOfDay() % Math.max(1, Config.getInstance().bountyHunterInterval / 10) == 0 && world.getDifficulty() != Difficulty.PEACEFUL) {
            world.getPlayers().forEach(player -> {
                if (world.random.nextInt(10) == 0 && !isWithinHorizontalBoundaries(player.getBlockPos()) && !player.isCreative()) {
                    villages.values().stream()
                            .filter(v -> v.getPopulation() >= 3)
                            .filter(v -> v.getReputation(player) < Config.getInstance().bountyHunterHearts)
                            .min(Comparator.comparingInt(v -> v.getReputation(player)))
                            .ifPresent(buildings -> startBountyHunterWave(player, buildings));
                }
            });
        }

        long time = world.getTime();

        for (Village v : this) {
            v.tick(world, time);
        }

        // chs.82：战争调度放在**全局**这里 —— 不管村子区块有没有加载，停火/战败/宣战都会推进
        // （原来超时判断写在 Village.tick 里，而那个方法第一行就因未加载 return 了，
        //  导致村子一走出加载范围战争状态就永远挂着）
        warTick(time);

        //process a single building
        if (time % buildingCooldown == 0 && !buildingQueue.isEmpty()) {
            processBuilding(buildingQueue.remove(0));
        }

        reapers.tick(world);
        SpawnQueue.getInstance().tick();
    }

    private void startBountyHunterWave(ServerPlayerEntity player, Village sender) {
        int count = Math.min(30, -sender.getReputation(player) / 100 + 2);

        if (sender.getPopulation() == 0) {
            //the village has been wiped out, lets send one last wave
            sender.cleanReputation();
            sender.resetHearts(player);

            count *= 2;
        } else {
            //slightly increase your reputation
            sender.pushHearts(player, count * 50);
        }

        //trigger advancement
        CriterionMCA.GENERIC_EVENT_CRITERION.trigger(player, "bounty_hunter");

        //spawn the bois
        for (int c = 0; c < count; c++) {
            if (world.random.nextBoolean()) {
                spawnBountyHunter(EntityType.PILLAGER, player);
            } else {
                spawnBountyHunter(EntityType.VINDICATOR, player);
            }
        }

        //warn the player
        player.sendMessage(Text.translatable(sender.getPopulation() == 0 ? "events.bountyHuntersFinal" : "events.bountyHunters", sender.getName()).formatted(Formatting.RED), false);

        //civil entry
        sender.getCivilRegistry().ifPresent(r -> r.addText(Text.translatable("civil_registry.bounty_hunters", player.getName())));
    }

    private <T extends IllagerEntity> void spawnBountyHunter(EntityType<T> t, ServerPlayerEntity player) {
        IllagerEntity pillager = t.create(world);
        if (pillager != null) {
            for (int attempt = 0; attempt < 32; attempt++) {
                float f = this.world.random.nextFloat() * 6.2831855F;
                int x = (int)(player.getX() + MathHelper.cos(f) * 32.0f);
                int z = (int)(player.getZ() + MathHelper.sin(f) * 32.0f);
                int y = world.getTopY(Heightmap.Type.WORLD_SURFACE, x, z);
                BlockPos pos = new BlockPos(x, y, z);
                if (SpawnHelper.canSpawn(SpawnRestriction.Location.ON_GROUND, world, pos, t)) {
                    pillager.setPosition(x, y, z);
                    pillager.setTarget(player);
                    WorldUtils.spawnEntity(world, pillager, SpawnReason.EVENT);
                    break;
                }
            }
        }
    }

    //adds a potential block to the processing queue
    public void reportBuilding(BlockPos pos) {
        //mark in cache
        cache.add(pos);

        buildingQueue.add(pos);
    }

    public Building.validationResult processBuilding(BlockPos pos) {
        return processBuilding(pos, false, true);
    }

    //checks weather the given block contains a grouped building block, e.g., a town bell or gravestone
    private BuildingType getGroupedBuildingType(BlockPos pos) {
        Block block = world.getBlockState(pos).getBlock();
        Identifier blockId = Registries.BLOCK.getId(block);
        for (BuildingType bt : BuildingTypes.getInstance()) {
            if (bt.grouped() && bt.matchesBlock(blockId)) {
                return bt;
            }
        }
        return null;
    }

    //returns the scan-source blocks of all buildings, used to check for overlaps
    private Set<BlockPos> getBlockedSet(Village village) {
        return village.getBuildings().values().stream()
                .filter(b -> !b.getBuildingType().grouped())
                .map(Building::getSourceBlock)
                .collect(Collectors.toSet());
    }

    //processed a building at given position
    public Building.validationResult processBuilding(BlockPos pos, boolean enforce, boolean strictScan) {
        //find the closest village
        Optional<Village> optionalVillage = findNearestVillage(pos, Village.MERGE_MARGIN);

        //check if this might be a grouped building
        BuildingType groupedBuildingType = getGroupedBuildingType(pos);

        //block existing buildings to prevent overlaps
        Set<BlockPos> blocked = new HashSet<>();

        //look for existing building
        boolean found = false;
        List<Integer> toRemove = new LinkedList<>();
        if (optionalVillage.isPresent()) {
            Village village = optionalVillage.get();

            blocked = getBlockedSet(village);
            if (groupedBuildingType != null) {
                String name = groupedBuildingType.name();
                double range = groupedBuildingType.mergeRange() * groupedBuildingType.mergeRange();

                //add POI to the nearest one
                Optional<Building> building = village.getBuildings().values().stream()
                        .filter(b -> b.getType().equals(name))
                        .min((a, b) -> (int)(a.getCenter().getSquaredDistance(pos) - b.getCenter().getSquaredDistance(pos)))
                        .filter(b -> b.getCenter().getSquaredDistance(pos) < range);

                if (building.isPresent()) {
                    found = true;
                    building.get().addPOI(world, pos);
                    markDirty();
                }
            } else {
                //verify affected buildings
                for (Building b : village.getBuildings().values()) {
                    if (b.containsPos(pos)) {
                        if (!enforce) {
                            found = true;
                        }
                        if ((enforce || world.getTime() - b.getLastScan() > Building.SCAN_COOLDOWN) && b.validateBuilding(world, blocked) != Building.validationResult.SUCCESS) {
                            toRemove.add(b.getId());
                        }
                    }
                }
            }

            //remove buildings, which became invalid for whatever reason
            for (int id : toRemove) {
                village.removeBuilding(id);
                markDirty();
            }

            //village is empty
            if (village.getBuildings().isEmpty()) {
                villages.remove(village.getId());
                optionalVillage = Optional.empty();
                markDirty();
            }
        }

        //add a new building, if no overlap has been found or the player enforced a full add
        if (!found && !blocked.contains(pos)) {
            //create new village
            Village village = optionalVillage.orElse(new Village(lastVillageId++, world));

            //create new building
            Building building = new Building(pos, strictScan);
            if (groupedBuildingType != null) {
                //add initial poi
                building.setType(groupedBuildingType.name());
                building.addPOI(world, pos);
            } else {
                //check its boundaries, count the blocks, etc
                Building.validationResult result = building.validateBuilding(world, blocked);
                if (result == Building.validationResult.SUCCESS) {
                    //the building is valid, but might be identical to an old one with an existing one
                    if (village.getBuildings().values().stream().anyMatch(b -> b.isIdentical(building))) {
                        return Building.validationResult.IDENTICAL;
                    }
                } else {
                    //not valid
                    return result;
                }
            }

            //add to building list
            villages.put(village.getId(), village);
            building.setId(lastBuildingId++);
            village.getBuildings().put(building.getId(), building);
            // 和已有建筑交叉就直接并成一栋（地图上不会再出现互相插进去的框）
            // chs.204：**扫描到的建筑不扩张村界**。
            // 规则：只有"村民真的盖完一栋新建筑"（VillageUpkeep.finishCompletedBuild）才允许村界变大。
            // 原来这里无条件 calculateDimensions()，村民路过村外一栋老房子就会把它登记进来、村界随之膨胀，
            // 看起来就像"没盖东西村界自己长了"。首次发现（村里还没有任何建筑）时仍然要算一次，否则没有盒。
            if (village.getBuildings().size() <= 1) {
                village.calculateDimensions();
            }

            //attempt to merge
            villages.values().stream()
                    .filter(v -> v != village)
                    .filter(v -> v.getBox().expand(Village.MERGE_MARGIN).intersects(village.getBox()))
                    .findAny()
                    .ifPresent(v -> {
                                if (v.getPopulation() > village.getPopulation()) {
                                    merge(v, village);
                                    villages.remove(village.getId());
                                } else {
                                    merge(village, v);
                                    villages.remove(v.getId());
                                }
                            }
                    );

            markDirty();
        }

        return Building.validationResult.SUCCESS;
    }

    /**
     * 直接登记一栋由模组自己放置的建筑（农库/税库/图书馆/教堂…），跳过门、方块数量、类型判定。
     *
     * 为什么要绕：村庄自建的房子来自用户 litematic 转出的结构，屋里没有门、也不含
     * building_types/*.json 要求的方块（例如农库要求 composter+hay_block），走 validateBuilding
     * 会一直 INVALID_TYPE —— 结果就是「结构放进世界了但没登记」，VillageUpkeep 认定村子还缺，
     * 过 10 秒再盖一栋，屏幕上就出现两个一模一样的农库。
     */
    public Building registerPlacedBuilding(ServerWorld world, String type, BlockPos origin, int[] footprint) {
        // 注意：BuildingFiles.SIZE 里存的是 {X, Z} 两个数（没有高度），别再当成 {x,y,z}
        int sx = Math.max(footprint[0], 1);
        int sz = Math.max(footprint.length > 1 ? footprint[1] : footprint[0], 1);
        // 结构最底层可能是空气：把框底抬到第一层真实方块，避免框底落在空气里被判“悬空”
        BlockPos base = origin;
        while (base.getY() + 9 < world.getTopY() && isLayerAir(world, base, sx, sz)) {
            base = base.up();
        }
        int sy = Math.max(measureStructureHeight(world, base, sx, sz), 1);
        BlockPos corner = base.add(sx - 1, sy - 1, sz - 1);
        BlockPos center = base.add(sx / 2, 0, sz / 2);

        Village village = findNearestVillage(center, Village.MERGE_MARGIN)
                .orElseGet(() -> new Village(lastVillageId++, world));

        Building building = new Building(center, false);
        building.setTypeForced(true);
        building.setType(type);
        building.forceBounds(base, corner);
        building.collectBlocks(world);

        villages.put(village.getId(), village);
        building.setId(lastBuildingId++);
        village.getBuildings().put(building.getId(), building);
        village.mergeOverlappingBuildings();
        village.calculateDimensions();
        markDirty();
        return building;
    }

    /** 这一整层（sx×sz）是否全是空气。 */
    private boolean isLayerAir(ServerWorld world, BlockPos base, int sx, int sz) {
        for (int x = 0; x < sx; x++) {
            for (int z = 0; z < sz; z++) {
                if (!world.getBlockState(base.add(x, 0, z)).isAir()) {
                    return false;
                }
            }
        }
        return true;
    }

    /** 量一栋已放置结构的实际高度：从 origin 向上扫，取最高非空气方块。 */
    private int measureStructureHeight(ServerWorld world, BlockPos origin, int sx, int sz) {
        int maxY = origin.getY();
        for (int x = 0; x < sx; x++) {
            for (int z = 0; z < sz; z++) {
                for (int y = 0; y < 40; y++) {
                    BlockPos p = origin.add(x, y, z);
                    if (!world.getBlockState(p).isAir()) {
                        maxY = Math.max(maxY, p.getY());
                    }
                }
            }
        }
        return maxY - origin.getY() + 1;
    }

    public void setBuildingCooldown(int buildingCooldown) {
        this.buildingCooldown = buildingCooldown;
    }

    public void merge(Village into, Village from) {
        into.merge(from);
    }
}
