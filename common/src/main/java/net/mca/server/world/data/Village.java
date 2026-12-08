package net.mca.server.world.data;

import net.mca.Config;
import net.mca.entity.VillagerEntityMCA;
import net.mca.resources.API;
import net.mca.resources.BuildingTypes;
import net.mca.server.world.data.villageComponents.*;
import net.mca.util.BlockBoxExtended;
import net.mca.util.NbtHelper;
import net.mca.util.WorldUtils;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.*;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.GlobalPos;
import net.minecraft.util.math.Vec3i;
import net.minecraft.world.poi.PointOfInterestStorage;
import net.minecraft.world.poi.PointOfInterestTypes;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class Village implements Iterable<Building> {
    private static final int MOVE_IN_COOLDOWN = 1200;
    /** 村界在边缘建筑/区域外侧再留的地盘（chs.36）：边界建筑后 15 格都算村庄。 */
    public static final int BORDER_PADDING = 15;
    public static final int PLAYER_BORDER_MARGIN = 32;
    public static final int BORDER_MARGIN = 48;
    public static final int MERGE_MARGIN = 64;
    private static final long BED_SYNC_TIME = 200;

    private final ServerWorld world;

    private String name = API.getVillagePool().pickVillageName("village");

    public final List<ItemStack> storageBuffer = new LinkedList<>();

    private final Map<Integer, Building> buildings = new HashMap<>();
    private Map<UUID, Integer> unspentHearts = new HashMap<>();
    private Map<UUID, Map<UUID, Integer>> reputation = new HashMap<>();
    private int unspentMood = 0;

    private int beds;
    private long lastBedSync;
    /** chs.81：区块未加载期间攒下的移民名额（回读后一次性补）。 */
    private int pendingImmigrants;
    /** chs.81：战争状态 —— 交战中的村庄 id（互指），空 = 和平。随存档持久化。 */
    private int[] warTargets = new int[0];
    /** 开战时间（世界 tick，0 = 未开战）。 */
    private long warStartedAt;
    /** chs.82：对各个村庄的摩擦值（0..100）。到阈值就自动宣战。 */
    private final Map<Integer, Integer> tension = new HashMap<>();
    /** chs.82：开战时的居民数（战败判定用分母）。 */
    private int warStartPopulation;
    /** chs.82：本场战争累计伤亡。 */
    private int warCasualties;
    /** chs.82：上次结算摩擦的游戏日。 */
    private long lastTensionDay;
    /** chs.82：村庄公库的 EMC 余额（装了等价交换时用它代替铁锭/金锭作为货币）。 */
    private long emcTreasury;

    private Map<UUID, String> residentNames = new HashMap<>();
    private Map<UUID, Long> residentHomes = new HashMap<>();

    public long lastMoveIn;
    private final int id;

    /** 终身村长；只在首次生成或现任死亡后重选。 */
    private UUID mayor;
    private boolean mayorEstablished;
    private boolean mayorVacant;
    private Map<UUID, Map<UUID, Integer>> residentFavor = new HashMap<>();
    private Set<String> initializedFavorPairs = new HashSet<>();
    private Set<String> initializedPlayerHearts = new HashSet<>();
    private Map<UUID, Integer> electionScoreFloor = new HashMap<>();
    private transient Map<String, Long> lastConversationFavorTick = new HashMap<>();
    private final List<String> buildingTasks = new ArrayList<>();
    private final List<String> workTasks = new ArrayList<>();
    private final Set<UUID> mayorAssignedJobs = new HashSet<>();
    private final Set<UUID> mayoralCandidates = new HashSet<>();

    private float taxes = 0;
    private float populationThreshold = 0.75f;
    private float marriageThreshold = 0.5f;

    private boolean autoScan = Config.getInstance().enableAutoScanByDefault;

    private BlockBoxExtended box = new BlockBoxExtended(0, 0, 0, 0, 0, 0);

    private final VillageGuardsManager villageGuardsManager = new VillageGuardsManager(this);
    private final VillageInnManager villageInnManager = new VillageInnManager(this);
    private final VillageMarriageManager villageMarriageManager = new VillageMarriageManager(this);
    private final VillageProcreationManager villageProcreationManager = new VillageProcreationManager(this);
    private final VillageTaxesManager villageTaxesManager = new VillageTaxesManager(this);

    public Village(int id, ServerWorld world) {
        this.id = id;

        this.world = world;
    }

    public Village(NbtCompound v, ServerWorld world) {
        id = v.getInt("id");
        name = v.getString("name");
        taxes = v.getFloat("taxesFloat");
        beds = v.getInt("beds");
        pendingImmigrants = v.getInt("pendingImmigrants");
        warStartedAt = v.getLong("warStartedAt");
        if (v.contains("warTargets")) {
            warTargets = v.getIntArray("warTargets");
        }
        warStartPopulation = v.getInt("warStartPopulation");
        warCasualties = v.getInt("warCasualties");
        lastTensionDay = v.getLong("lastTensionDay");
        emcTreasury = v.getLong("emcTreasury");
        if (v.contains("tension", NbtElement.COMPOUND_TYPE)) {
            NbtCompound tensionNbt = v.getCompound("tension");
            for (String key : tensionNbt.getKeys()) {
                try {
                    tension.put(Integer.parseInt(key), tensionNbt.getInt(key));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        // chs.81：这些字段原来是裸强转（(NbtInt)/(NbtLong)/(NbtCompound)）。
        // 存档被第三方工具或其它模组改写一次（int/long 混用、嵌套写成列表），构造函数就抛
        // ClassCastException —— 整个存档读不进来。现在逐字段兜底，坏的字段跳过并记一条日志。
        unspentHearts = safeMap(v.getCompound("unspentHearts"), i -> ((NbtInt) i).intValue());
        reputation = safeMap(v.getCompound("reputation"), i ->
                safeMap((NbtCompound) i, i2 -> ((NbtInt) i2).intValue())
        );
        residentNames = safeMap(v.getCompound("residentNames"), NbtElement::asString);
        residentHomes = safeMap(v.getCompound("residentHomes"), i -> ((NbtLong) i).longValue());
        unspentMood = v.getInt("unspentMood");

        // 采集任务产出的缓冲必须跟着存档走，否则读档后这些物品凭空消失
        NbtList storageList = v.getList("storageBuffer", NbtElement.COMPOUND_TYPE);
        for (int i = 0; i < storageList.size(); i++) {
            ItemStack buffered = ItemStack.fromNbt(storageList.getCompound(i));
            if (!buffered.isEmpty() && storageBuffer.size() < 1024) {
                storageBuffer.add(buffered);
            }
        }

        if (v.contains("populationThresholdFloat")) {
            populationThreshold = v.getFloat("populationThresholdFloat");
        }
        if (v.contains("marriageThresholdFloat")) {
            marriageThreshold = v.getFloat("marriageThresholdFloat");
        }
        this.world = world;

        if (v.contains("mayor")) {
            try {
                mayor = UUID.fromString(v.getString("mayor"));
            } catch (IllegalArgumentException ignored) {
            }
        }
        mayorEstablished = v.getBoolean("mayorEstablished") || mayor != null;
        mayorVacant = v.getBoolean("mayorVacant");
        if (v.contains("residentFavor", NbtElement.COMPOUND_TYPE)) {
            residentFavor = safeMap(v.getCompound("residentFavor"), value ->
                    safeMap((NbtCompound) value, score -> ((NbtInt) score).intValue()));
            residentFavor.forEach((from, map) -> map.keySet().forEach(to -> initializedFavorPairs.add(favorPairKey(from, to))));
        }
        if (v.contains("initializedFavorPairs", NbtElement.LIST_TYPE)) {
            NbtList pairs = v.getList("initializedFavorPairs", NbtElement.STRING_TYPE);
            for (int i = 0; i < pairs.size(); i++) initializedFavorPairs.add(pairs.getString(i));
        }
        if (v.contains("initializedPlayerHearts", NbtElement.LIST_TYPE)) {
            NbtList pairs = v.getList("initializedPlayerHearts", NbtElement.STRING_TYPE);
            for (int i = 0; i < pairs.size(); i++) initializedPlayerHearts.add(pairs.getString(i));
        }
        if (v.contains("electionScoreFloor", NbtElement.COMPOUND_TYPE)) {
            // chs.113 修复：这里原来直接 NbtHelper.toMap + UUID::fromString，没有兜底；
            // 一条脏数据就会让 Village 构造抛异常 → 整个存档永久读不进来。统一走 safeMap。
            electionScoreFloor = safeMap(v.getCompound("electionScoreFloor"),
                    score -> ((NbtInt) score).intValue());
        }
        if (v.contains("buildingTasks", NbtElement.LIST_TYPE)) {
            NbtList taskList = v.getList("buildingTasks", NbtElement.STRING_TYPE);
            for (int i = 0; i < taskList.size(); i++) buildingTasks.add(taskList.getString(i));
        }
        if (v.contains("workTasks", NbtElement.LIST_TYPE)) {
            NbtList tasks = v.getList("workTasks", NbtElement.STRING_TYPE);
            for (int i = 0; i < tasks.size(); i++) workTasks.add(tasks.getString(i));
        }
        if (v.contains("mayorAssignedJobs", NbtElement.LIST_TYPE)) {
            NbtList jobs = v.getList("mayorAssignedJobs", NbtElement.STRING_TYPE);
            for (int i = 0; i < jobs.size(); i++) {
                try { mayorAssignedJobs.add(UUID.fromString(jobs.getString(i))); } catch (IllegalArgumentException ignored) { }
            }
        }
        if (v.contains("mayoralCandidates", NbtElement.LIST_TYPE)) {
            NbtList candidates = v.getList("mayoralCandidates", NbtElement.STRING_TYPE);
            for (int i = 0; i < candidates.size(); i++) {
                try { mayoralCandidates.add(UUID.fromString(candidates.getString(i))); } catch (IllegalArgumentException ignored) { }
            }
        }

        if (v.contains("autoScan")) {
            autoScan = v.getBoolean("autoScan");
        } else {
            autoScan = true;
        }

        NbtList b = v.getList("buildings", NbtElement.COMPOUND_TYPE);
        for (int i = 0; i < b.size(); i++) {
            Building building = new Building(b.getCompound(i));

            if (world == null || BuildingTypes.getInstance().getBuildingTypes().containsKey(building.getType())) {
                buildings.put(building.getId(), building);
            }
        }

        if (v.contains("boxMinX")) {
            // 新存档：村界直接用存下来的（服务端算好了含房屋区域；客户端 world 为 null 也拿得到）
            box = new BlockBoxExtended(v.getInt("boxMinX"), v.getInt("boxMinY"), v.getInt("boxMinZ"),
                    v.getInt("boxMaxX"), v.getInt("boxMaxY"), v.getInt("boxMaxZ"));
        } else if (!buildings.isEmpty()) {
            calculateDimensions();
        }
    }

    public static Optional<Village> findNearest(Entity entity) {
        return VillageManager.get((ServerWorld) entity.getWorld()).findNearestVillage(entity);
    }

    public boolean isWithinBorder(Entity entity) {
        return isWithinBorder(entity.getBlockPos(), entity instanceof PlayerEntity ? PLAYER_BORDER_MARGIN : BORDER_MARGIN);
    }

    public boolean isWithinBorder(BlockPos pos, int margin) {
        return box.expand(margin).contains(pos);
    }

    @Override
    public Iterator<Building> iterator() {
        return buildings.values().iterator();
    }

    public void removeBuilding(int id) {
        Building removed = buildings.remove(id);
        if (removed != null) {
            // 修复（内存泄漏 + 被拆建筑永不重扫）：VillageManager.cache（已上报 POI 集合）只增不减，
            // 唯一清理点是 removeVillage。建筑被拆后它的 sourceBlock 仍留在 cache 里，
            // Residency.reportBuildings 的 `!manager.cache.contains(p)` 就永远为 false ——
            // 原址重建的房子再也不会被登记，而且这个 Set 会随游玩时间无限增长。
            if (world != null) {
                VillageManager.get(world).cache.remove(removed.getSourceBlock());
            }
            // 修复（引用残留）：residentHomes 里指向这栋楼的住户条目没清 ——
            // getResidents(int building) 会继续把人算进一栋已经不存在的楼。
            residentHomes.entrySet().removeIf(e -> removed.containsPos(BlockPos.fromLong(e.getValue())));
        }
        if (!buildings.isEmpty()) {
            calculateDimensions();
        }
        // 修复（僵尸村）：删掉最后一栋后这个 Village 还留在 VillageManager.villages 里，
        // box 保留旧值（上面提前 return 不重算），findNearestVillage 仍然命中它、
        // getCenter() 还是旧坐标 —— 直到下次重启才被 "Empty village detected" 清掉。
        if (buildings.isEmpty() && world != null) {
            VillageManager.get(world).removeVillage(id);
            return;
        }
        markDirty();
    }

    public Stream<Building> getBuildingsOfType(String type) {
        return getBuildings().values().stream().filter(b -> b.getType().equals(type));
    }

    public Optional<Building> getBuildingAt(Vec3i pos) {
        return getBuildings().values().stream().filter(b -> b.containsPos(pos)).findAny();
    }

    /**
     * 有真实交叉的建筑并成一栋（chs.34）：范围取并集、方块清单取并集，大的吃小的。
     * 连锁交叉（A∩B、B∩C）会并到最后只剩互不交叉的几栋。返回合并了几次。
     */
    public int mergeOverlappingBuildings() {
        int merges = 0;
        boolean changed = true;
        while (changed) {
            changed = false;
            List<Building> snapshot = new ArrayList<>(buildings.values());
            outer:
            for (int i = 0; i < snapshot.size(); i++) {
                for (int j = i + 1; j < snapshot.size(); j++) {
                    Building a = snapshot.get(i);
                    Building b = snapshot.get(j);
                    if (a.rawOverlaps(b)) {
                        Building target = a.getSize() > b.getSize()
                                || (a.getSize() == b.getSize() && a.getId() < b.getId()) ? a : b;
                        Building other = target == a ? b : a;
                        target.absorb(other);
                        buildings.remove(other.getId());
                        merges++;
                        changed = true;
                        break outer;
                    }
                }
            }
        }
        if (merges > 0) {
            calculateDimensions();
            markDirty();
        }
        return merges;
    }

    /** 解析失败就返回空表（chs.81：坏档不该让整个存档读不进来）。 */
    private static <V> java.util.Map<UUID, V> safeMap(NbtCompound compound, java.util.function.Function<NbtElement, V> mapper) {
        // chs.113 修复：原来一条坏数据就让整张表回退成空表（全村声望/好感/住户名单清零，
        // 下一次 save 还会把空表写回存档，不可恢复）。现在逐条跳过坏条目。
        java.util.Map<UUID, V> result = new HashMap<>();
        for (String key : compound.getKeys()) {
            try {
                UUID id = UUID.fromString(key);
                V value = mapper.apply(compound.get(key));
                if (value != null) {
                    result.put(id, value);
                }
            } catch (RuntimeException e) {
                net.mca.MCA.LOGGER.warn("[MCA] 村庄数据条目解析失败，已跳过：{}（{}）", key, e.toString());
            }
        }
        return result;
    }

    public void calculateDimensions() {        if (buildings.isEmpty()) {
            // chs.81：一栋建筑都没有时，原来会把 MAX_VALUE / MIN_VALUE 各加减 15 格，
            // 整数溢出成"反向盒"（minX > maxX）：该村 isWithinBorder 恒 false、
            // getCenter 溢出、建造子系统停摆，而且坏盒会被 save() 落盘。
            // 这里直接保留上一次的边界（从没算过就用 1 格空盒），不覆盖成垃圾值。
            return;
        }

        int sx = Integer.MAX_VALUE;
        int sy = Integer.MAX_VALUE;
        int sz = Integer.MAX_VALUE;
        int ex = Integer.MIN_VALUE;
        int ey = Integer.MIN_VALUE;
        int ez = Integer.MIN_VALUE;

        for (Building building : buildings.values()) {
            ex = Math.max(building.getPos1().getX(), ex);
            sx = Math.min(building.getPos0().getX(), sx);

            ey = Math.max(building.getPos1().getY(), ey);
            sy = Math.min(building.getPos0().getY(), sy);

            ez = Math.max(building.getPos1().getZ(), ez);
            sz = Math.min(building.getPos0().getZ(), sz);
        }

        // 已划的房屋区域也并进村界（chs.35）：玩家手划的地界/扫描失败的老房同样把村界撑开，
        // 否则村界只认 MCA 建筑，建筑群外围划了地的房子会留在界外（“村庄一直没变大”就是这个）。
        if (world != null) {
            for (HouseRegions.Region region : HouseRegions.get(world).regions()) {
                BlockPos c = region.getCenter();
                if (c.getX() >= sx - MERGE_MARGIN && c.getX() <= ex + MERGE_MARGIN
                        && c.getZ() >= sz - MERGE_MARGIN && c.getZ() <= ez + MERGE_MARGIN) {
                    sx = Math.min(sx, region.getMin().getX());
                    ex = Math.max(ex, region.getMax().getX());
                    sy = Math.min(sy, region.getMin().getY());
                    ey = Math.max(ey, region.getMax().getY());
                    sz = Math.min(sz, region.getMin().getZ());
                    ez = Math.max(ez, region.getMax().getZ());
                }
            }
        }

        // 边缘建筑/区域外侧再留 15 格地盘：边界建筑后 15 格都算村庄
        sx -= BORDER_PADDING;
        ex += BORDER_PADDING;
        sz -= BORDER_PADDING;
        ez += BORDER_PADDING;

        box = new BlockBoxExtended(sx, sy, sz, ex, ey, ez);
    }

    public Vec3i getCenter() {
        return box.getCenter();
    }

    public BlockBoxExtended getBox() {
        return box;
    }

    public List<String> getResidents(int building) {
        return getBuilding(building).map(value -> residentHomes.entrySet().stream().filter(e -> {
            return value.containsPos(BlockPos.fromLong(e.getValue()));
        }).map(k -> residentNames.getOrDefault(k.getKey(), "Unknown")).collect(Collectors.toList())).orElseGet(List::of);
    }

    public float getTaxes() {
        return taxes;
    }

    public void setTaxes(float taxes) {
        this.taxes = taxes;
    }

    public float getPopulationThreshold() {
        return populationThreshold;
    }

    public void setPopulationThreshold(float populationThreshold) {
        this.populationThreshold = populationThreshold;
    }

    public float getMarriageThreshold() {
        return marriageThreshold;
    }

    public void setMarriageThreshold(float marriageThreshold) {
        this.marriageThreshold = marriageThreshold;
    }

    public boolean isAutoScan() {
        return autoScan;
    }

    public void setAutoScan(boolean autoScan) {
        this.autoScan = autoScan;
    }

    public void toggleAutoScan() {
        setAutoScan(!isAutoScan());
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Map<Integer, Building> getBuildings() {
        return buildings;
    }

    public Optional<Building> getBuilding(int id) {
        return Optional.ofNullable(buildings.get(id));
    }

    public int getId() {
        return id;
    }

    /** 当前村长。没有村长时为空。 */
    public Optional<UUID> getMayor() {
        return Optional.ofNullable(mayor);
    }

    public boolean isMayor(PlayerEntity player) {
        return mayor != null && mayor.equals(player.getUuid());
    }

    public void setMayor(@Nullable UUID mayor) {
        this.mayor = mayor;
        mayorEstablished |= mayor != null;
        // 清空村长必须同时把"空缺"打开，否则这个村会永远不再选举
        if (mayor != null) {
            mayorVacant = false;
        } else if (mayorEstablished) {
            mayorVacant = true;
        }
        markDirty();
    }

    public boolean hasEstablishedMayor() {
        return mayorEstablished;
    }

    public boolean isMayorVacant() {
        return mayorVacant;
    }

    public void declareMayorDead() {
        mayor = null;
        mayorVacant = true;
        mayorEstablished = true;
        markDirty();
    }

    public boolean publishBuildingTask(String type) {
        if (type == null || type.equals("house") || !BuildingTypes.getInstance().getServerBuildingTypes().containsKey(type)
                || hasBuilding(type) || buildingTasks.contains(type)) return false;
        buildingTasks.add(type);
        markDirty();
        return true;
    }

    @Nullable
    public String peekBuildingTask() {
        return buildingTasks.isEmpty() ? null : buildingTasks.get(0);
    }

    public void completeBuildingTask(String type) {
        if (buildingTasks.remove(type)) markDirty();
    }

    public List<String> getBuildingTasks() {
        return List.copyOf(buildingTasks);
    }

    public boolean hasBuildingTask(String type) {
        return buildingTasks.contains(type);
    }

    public boolean publishWorkTask(String task) {
        if (task == null || !task.startsWith("gather:") && !task.equals("farmland")) return false;
        if (workTasks.contains(task)) return false;
        workTasks.add(task);
        markDirty();
        return true;
    }

    public List<String> getWorkTasks() {
        return List.copyOf(workTasks);
    }

    public boolean hasWorkTask(String task) {
        return workTasks.contains(task);
    }

    public void completeWorkTask(String task) {
        if (workTasks.remove(task)) markDirty();
    }

    public Set<UUID> getMayoralCandidates() {
        return Set.copyOf(mayoralCandidates);
    }

    public void registerMayoralCandidate(UUID villager) {
        if (mayoralCandidates.add(villager)) markDirty();
    }

    public void removeMayoralCandidate(UUID villager) {
        if (mayoralCandidates.remove(villager)) markDirty();
    }

    public void setMayorAssignedJob(UUID villager, boolean assigned) {
        if (assigned) mayorAssignedJobs.add(villager);
        else mayorAssignedJobs.remove(villager);
        markDirty();
    }

    public boolean hasMayorAssignedJob(UUID villager) {
        return mayorAssignedJobs.contains(villager);
    }

    public int getElectionScoreFloor(UUID candidate) {
        return electionScoreFloor.getOrDefault(candidate, 0);
    }

    public void setElectionScoreFloor(UUID candidate, int score) {
        electionScoreFloor.put(candidate, Math.max(0, score));
        markDirty();
    }

    public int getResidentFavor(UUID from, UUID to) {
        return residentFavor.getOrDefault(from, Map.of()).getOrDefault(to, 0);
    }

    private static String favorPairKey(UUID from, UUID to) {
        return from + ">" + to;
    }

    public void initializeResidentFavor(UUID from, UUID to) {
        if (from.equals(to)) return;
        String key = favorPairKey(from, to);
        if (initializedFavorPairs.add(key)) {
            residentFavor.computeIfAbsent(from, ignored -> new HashMap<>()).put(to, 15);
            markDirty();
        }
    }

    public void setResidentFavor(UUID from, UUID to, int value) {
        if (from.equals(to)) return;
        initializedFavorPairs.add(favorPairKey(from, to));
        residentFavor.computeIfAbsent(from, ignored -> new HashMap<>()).put(to, Math.max(0, Math.min(100, value)));
        markDirty();
    }

    public int addResidentFavor(UUID from, UUID to, int delta) {
        int value = Math.max(0, Math.min(100, getResidentFavor(from, to) + delta));
        setResidentFavor(from, to, value);
        return value;
    }

    public boolean initializePlayerHearts(UUID resident, UUID player) {
        String key = favorPairKey(resident, player);
        if (!initializedPlayerHearts.add(key)) return false;
        markDirty();
        return true;
    }

    public boolean rewardConversation(UUID speaker, UUID receiver, long time) {
        if (speaker.equals(receiver)) return false;
        String pair = favorPairKey(speaker, receiver);
        Long previous = lastConversationFavorTick.get(pair);
        if (previous != null && time - previous < 1200) return false;
        lastConversationFavorTick.put(pair, time);
        addResidentFavor(speaker, receiver, 2);
        addResidentFavor(receiver, speaker, 2);
        return true;
    }

    public int getFavorScore(UUID candidate, Collection<UUID> candidates) {
        return candidates.stream().filter(other -> !other.equals(candidate))
                .mapToInt(other -> getResidentFavor(other, candidate)).sum();
    }

    public boolean hasSpace() {
        return getPopulation() < getMaxPopulation();
    }

    public int getPopulation() {
        return residentNames.size();
    }

    public Stream<UUID> getResidentsUUIDs() {
        return residentNames.keySet().stream();
    }

    // verify that this bed is not blocked
    public boolean isPositionValidBed(BlockPos pos) {
        return getBuildingAt(pos).filter(b -> b.getBuildingType().noBeds()).isEmpty();
    }

    public List<VillagerEntityMCA> getResidents(ServerWorld world) {
        return getResidentsUUIDs()
                .map(world::getEntity)
                .filter(VillagerEntityMCA.class::isInstance)
                .map(VillagerEntityMCA.class::cast)
                .collect(Collectors.toList());
    }

    public void updateMaxPopulation() {
        if (world != null) {
            Vec3i dimensions = box.getDimensions();
            int radius = (int) Math.sqrt(dimensions.getX() * dimensions.getX() + dimensions.getY() * dimensions.getY() + dimensions.getZ() * dimensions.getZ());
            beds = (int) world.getPointOfInterestStorage().getPositions(
                    registryEntry -> registryEntry.matchesKey(PointOfInterestTypes.HOME),
                    this::isPositionValidBed,
                    new BlockPos(getCenter()),
                    radius + BORDER_MARGIN,
                    PointOfInterestStorage.OccupationStatus.ANY).count();
        }
    }

    public int getMaxPopulation() {
        if (world != null && world.getTime() - lastBedSync > BED_SYNC_TIME) {
            lastBedSync = world.getTime();
            updateMaxPopulation();
        }
        return beds;
    }

    public boolean hasStoredResource() {
        return !storageBuffer.isEmpty();
    }

    public boolean hasBuilding(String building) {
        return buildings.values().stream().anyMatch(b -> b.getType().equals(building) && b.isComplete());
    }

    public void tick(ServerWorld world, long time) {
        // spread performance to avoid lag spikes
        time += getId();

        // chs.81：**区块没加载的村子也要发育**。
        // 原来整段成长逻辑都被 isChunkLoaded 挡住 —— 玩家走开、村子出加载范围后就再不长人，
        // 于是"其他村庄"永远停在几个人。现在没加载时只记"移民欠账"（1 分钟 1 笔，上限 8），
        // 玩家回来时由 VillageUpkeep.immigrationTick 一次性补出来。
        // 注意：欠账只在**参战**时记 —— 和平村子按原版节奏（见 VillageGrowth）。
        if (!WorldUtils.isChunkLoaded(world, getCenter())) {
            if (isAtWar() && time % 1200 == 0) {
                int beds = Math.min(getCachedBedCount(), Config.getInstance().villageMaxPopulation);
                if (getPopulation() < beds * Config.getInstance().villagePopulateThreshold) {
                    pendingImmigrants = Math.min(8,
                            pendingImmigrants + Math.max(1, Config.getInstance().villageImmigrantsPerBatch));
                    markDirty();
                }
            }
            return;
        }

        // 战争超时 / 对手消失 → 自动停火（否则战争状态会永久挂着，村子永远加速）
        if (isAtWar() && time % 1200 == 0) {
            long maxTicks = (long) Math.max(1, Config.getInstance().warMaxDays) * 24000L;
            if (warStartedAt > 0 && time - warStartedAt > maxTicks) {
                // chs.113 修复：原来只清自己，对方仍处于交战（持续战时加速，战败时还会把已停火的村并吞）
                makePeaceBothSides();
                world.getServer().getPlayerManager().broadcast(Text.literal(
                        "【战争】" + getName() + " 的战争久拖不决，双方停火（已停火，发展速度回到常态）。"), false);
            } else {
                boolean opponentExists = false;
                for (int target : warTargets) {
                    if (VillageManager.get(world).getOrEmpty(target).isPresent()) {
                        opponentExists = true;
                        break;
                    }
                }
                if (!opponentExists) {
                    makePeace();
                }
            }
        }

        boolean isTaxSeason = time % Math.max(1, Config.getInstance().taxSeason) == 0;
        boolean isVillageUpdateTime = time % MOVE_IN_COOLDOWN == 0;

        if (isTaxSeason && hasBuilding("storage")) {
            villageTaxesManager.taxes(world);
        }

        if (time % 24000 == 0) {
            cleanReputation();
        }

        // chs.81：村庄发展速度 —— 征召 / 生育 / 恋爱结婚改成每 10 秒检查一次（原来和婚姻/旅店一起挤在
        // 60 秒那一档，等于全村每分钟只有 5% 的生育机会、5% 的结婚机会）。
        // 旅店仍是 60 秒一次（要跑全量建筑方块，开销大）。
        // 发展节奏：**参战的村子**每 10 秒一轮（征召/生育/恋爱），和平村子回到原版每 60 秒一轮。
        boolean boosted = VillageGrowth.boosted(this);
        if (boosted ? time % 200 == 0 : isVillageUpdateTime) {
            villageGuardsManager.spawnGuards(world);
            villageProcreationManager.procreate(world);
            villageMarriageManager.court(world);
        }

        if (isVillageUpdateTime && lastMoveIn + MOVE_IN_COOLDOWN < time) {
            villageInnManager.updateInn(world);
            villageMarriageManager.marry(world);
        }
    }

    /** 缓存的床位统计（不触发 POI 重扫，未加载村庄用得到）。 */
    public int getCachedBedCount() {
        return beds;
    }

    // —— 战争状态（chs.81，M0 骨架）——
    // 目前只做"谁和谁在打仗"这一层：它是 VillageGrowth 判定"要不要加速"的依据，
    // 战斗/围城/赔款留给后续版本（见《战争玩法-大纲.md》M1 之后）。

    public boolean isAtWar() {
        return warTargets.length > 0;
    }

    public long getWarStartedAt() {
        return warStartedAt;
    }

    public int[] getWarTargets() {
        return warTargets.clone();
    }

    public boolean isAtWarWith(int villageId) {
        for (int target : warTargets) {
            if (target == villageId) {
                return true;
            }
        }
        return false;
    }

    /** 宣战（幂等）：把自己这边的交战列表加上对方，并记开战时间。 */
    public void declareWar(int targetId, long time) {
        if (targetId == getId() || isAtWarWith(targetId)) {
            return;
        }
        if (warTargets.length == 0) {
            warStartedAt = time;
            // chs.82：记录战前人口，作为"伤亡 60% = 战败"的分母
            warStartPopulation = getPopulation();
            warCasualties = 0;
        }
        int[] next = java.util.Arrays.copyOf(warTargets, warTargets.length + 1);
        next[next.length - 1] = targetId;
        warTargets = next;
        markDirty();
    }

    /** 只解除对某一个村的交战关系（对方被吞并/删除时用）。 */
    public void endWarWith(int villageId) {
        if (!isAtWarWith(villageId)) {
            return;
        }
        int[] next = new int[warTargets.length - 1];
        int i = 0;
        for (int target : warTargets) {
            if (target != villageId) {
                next[i++] = target;
            }
        }
        warTargets = next;
        if (warTargets.length == 0) {
            warStartedAt = 0;
        }
        markDirty();
    }

    /** 停战：清空所有交战方。 */
    public void makePeace() {
        if (warTargets.length == 0 && warStartedAt == 0) {
            return;
        }
        // 修复（停火无效）：原来停火只清 warTargets，**不清 tension**。
        // 摩擦值只在 declareWar 时清（VillageManager:262-263），所以 20 天超时停火后，
        // 双方摩擦仍然是 60（阈值），第二天 warTick 一累加立刻重新宣战 —— 停火形同虚设，
        // 村子永远在打仗、永远吃战时加速。
        for (int target : warTargets) {
            clearTension(target);
        }
        warTargets = new int[0];
        warStartedAt = 0;
        warStartPopulation = 0;
        warCasualties = 0;
        markDirty();
    }

    /**
     * 双向停火（chs.113）：先让对手解除对本站的交战关系，再清自己。
     *
     * <p>原来 {@code Village.tick} 里的超时分支只调 {@link #makePeace()}，对手的 {@code warTargets}
     * 还指着本站 —— 对手会一直吃"战时加速"，伤亡到阈值时 {@code VillageManager.defeat()} 还会
     * 把已经停火的这一方当成战败方并吞。
     */
    public void makePeaceBothSides() {
        if (world != null) {
            for (int target : warTargets) {
                VillageManager.get(world).getOrEmpty(target).ifPresent(other -> {
                    other.endWarWith(getId());
                    other.markDirty();
                });
            }
        }
        makePeace();
    }

    // —— 摩擦 / 战损 / 战败（chs.82）——

    public int getTension(int villageId) {
        return tension.getOrDefault(villageId, 0);
    }

    public Map<Integer, Integer> getTensions() {
        return tension;
    }

    /** 加减摩擦（0..100 夹紧）。 */
    public void addTension(int villageId, int delta) {
        if (villageId == getId() || delta == 0) {
            return;
        }
        int value = Math.max(0, Math.min(100, getTension(villageId) + delta));
        tension.put(villageId, value);
        markDirty();
    }

    public void setTension(int villageId, int value) {
        tension.put(villageId, Math.max(0, Math.min(100, value)));
        markDirty();
    }

    public void clearTension(int villageId) {
        if (tension.remove(villageId) != null) {
            markDirty();
        }
    }

    public long getLastTensionDay() {
        return lastTensionDay;
    }

    public void setLastTensionDay(long day) {
        lastTensionDay = day;
    }

    /** 村庄公库 EMC 余额（chs.82）。 */
    public long getEmc() {
        return emcTreasury;
    }

    public void addEmc(long amount) {
        if (amount <= 0) {
            return;
        }
        emcTreasury += amount;
        markDirty();
    }

    /** 扣款；不够就返回 false 且不扣。 */
    public boolean takeEmc(long amount) {
        if (amount <= 0 || emcTreasury < amount) {
            return false;
        }
        emcTreasury -= amount;
        markDirty();
        return true;
    }

    public int getWarStartPopulation() {
        return warStartPopulation;
    }

    public int getWarCasualties() {
        return warCasualties;
    }

    /** 战损统计：只在交战期间累计。 */
    public void addWarCasualty() {
        if (!isAtWar()) {
            return;
        }
        warCasualties++;
        markDirty();
    }

    /** 伤亡是否已达到"战败"比例（默认 60%）。 */
    public boolean isWarDefeated() {
        if (!isAtWar() || warStartPopulation <= 0) {
            return false;
        }
        int threshold = Math.max(2, (int) Math.ceil(warStartPopulation
                * Config.getInstance().warDefeatCasualtyRatio));
        return warCasualties >= threshold;
    }

    /** 未加载期间攒下的移民名额（Java 内存 + NBT 各一份）。 */
    public int getPendingImmigrants() {
        return pendingImmigrants;
    }

    /** 取走最多 max 个欠账名额（剩下的留着下次补，避免上限被一次清空）。 */
    public int takePendingImmigrants(int max) {
        int take = Math.min(pendingImmigrants, Math.max(0, max));
        if (take > 0) {
            pendingImmigrants -= take;
            markDirty();
        }
        return take;
    }

    public void onEnter(ServerWorld world) {
        villageTaxesManager.deliverTaxes(world);
    }

    public void broadCastMessage(ServerWorld world, String event, VillagerEntityMCA suitor, VillagerEntityMCA mate) {
        world.getPlayers().stream().filter(p -> PlayerSaveData.get(p).getLastSeenVillageId().orElse(-2) == getId()
                                                || suitor.getVillagerBrain().getMemoriesForPlayer(p).getHearts() > Config.getInstance().heartsToBeConsideredAsFriend
                                                || mate.getVillagerBrain().getMemoriesForPlayer(p).getHearts() > Config.getInstance().heartsToBeConsideredAsFriend)
                .forEach(player -> player.sendMessage(Text.translatable(event, suitor.getName(), mate.getName()), !Config.getInstance().showNotificationsAsChat));
    }

    public void broadCastMessage(ServerWorld world, String event, String targetName) {
        world.getPlayers().stream().filter(p -> PlayerSaveData.get(p).getLastSeenVillageId().orElse(-2) == getId())
                .forEach(player -> player.sendMessage(Text.translatable(event, targetName), !Config.getInstance().showNotificationsAsChat));
    }

    public void markDirty() {
        VillageManager.get(world).markDirty();
    }

    // removes all villagers no longer living here
    public void cleanReputation() {
        Set<UUID> residents = getResidentsUUIDs().collect(Collectors.toSet());
        for (Map<UUID, Integer> map : reputation.values()) {
            Set<UUID> toRemove = map.keySet().stream().filter(v -> !residents.contains(v)).collect(Collectors.toSet());
            for (UUID uuid : toRemove) {
                map.remove(uuid);
            }
        }
    }

    public void setReputation(PlayerEntity player, VillagerEntityMCA villager, int rep) {
        reputation.computeIfAbsent(player.getUuid(), i -> new HashMap<>()).put(villager.getUuid(), rep);
        markDirty();
    }

    public int getReputation(PlayerEntity player) {
        return reputation.getOrDefault(player.getUuid(), Collections.emptyMap()).values().stream().mapToInt(i -> i).sum()
               + unspentHearts.getOrDefault(player.getUuid(), 0);
    }

    public int getResidentReputation(UUID player, UUID resident) {
        return reputation.getOrDefault(player, Collections.emptyMap()).getOrDefault(resident, 0);
    }

    public void resetHearts(PlayerEntity player) {
        unspentHearts.remove(player.getUuid());
        markDirty();
    }

    public void pushHearts(PlayerEntity player, int rep) {
        pushHearts(player.getUuid(), rep);
        markDirty();
    }

    public void pushHearts(UUID player, int rep) {
        unspentHearts.put(player, unspentHearts.getOrDefault(player, 0) + rep);
        markDirty();
    }

    public int popHearts(PlayerEntity player) {
        int v = unspentHearts.getOrDefault(player.getUuid(), 0);
        // chs.81：人口 0 时 v/0.0 = Infinity，Math.ceil 后强转 int 会饱和成 Integer.MAX_VALUE，
        // 玩家好感被写成天文数字/溢出（不可逆）。这里人口为 0 就按 1 算（一次全给）。
        int step = (int) Math.ceil(Math.abs(((double) v) / Math.max(1, getPopulation())));
        if (v > 0) {
            v -= step;
            if (v == 0) {
                unspentHearts.remove(player.getUuid());
            } else {
                unspentHearts.put(player.getUuid(), v);
            }
            markDirty();
            return step;
        } else if (v < 0) {
            v += step;
            if (v == 0) {
                unspentHearts.remove(player.getUuid());
            } else {
                unspentHearts.put(player.getUuid(), v);
            }
            markDirty();
            return -step;
        } else {
            return 0;
        }
    }

    public void pushMood(int m) {
        unspentMood += m;
        markDirty();
    }

    public int popMood() {
        // chs.81：同上，人口 0 时除零 → Integer.MAX_VALUE。
        int step = (int) Math.ceil(Math.abs(((double) unspentMood) / Math.max(1, getPopulation())));
        if (unspentMood > 0) {
            unspentMood -= step;
            markDirty();
            return step;
        } else if (unspentMood < 0) {
            unspentMood += step;
            markDirty();
            return -step;
        } else {
            return 0;
        }
    }

    public NbtCompound save() {
        NbtCompound v = new NbtCompound();
        v.putInt("id", id);
        v.putString("name", name);
        v.putFloat("taxesFloat", taxes);
        v.putInt("beds", beds);
        if (pendingImmigrants > 0) {
            v.putInt("pendingImmigrants", pendingImmigrants);
        }
        if (warStartedAt > 0) {
            v.putLong("warStartedAt", warStartedAt);
        }
        if (warTargets.length > 0) {
            v.putIntArray("warTargets", warTargets);
        }
        if (warCasualties > 0) {
            v.putInt("warCasualties", warCasualties);
        }
        if (warStartPopulation > 0) {
            v.putInt("warStartPopulation", warStartPopulation);
        }
        if (lastTensionDay > 0) {
            v.putLong("lastTensionDay", lastTensionDay);
        }
        if (emcTreasury > 0) {
            v.putLong("emcTreasury", emcTreasury);
        }
        if (!tension.isEmpty()) {
            NbtCompound tensionNbt = new NbtCompound();
            tension.forEach((id, value) -> tensionNbt.putInt(Integer.toString(id), value));
            v.put("tension", tensionNbt);
        }
        v.put("unspentHearts", NbtHelper.fromMap(new NbtCompound(), unspentHearts, UUID::toString, NbtInt::of));
        v.put("reputation", NbtHelper.fromMap(new NbtCompound(), reputation, UUID::toString, i ->
                NbtHelper.fromMap(new NbtCompound(), i, UUID::toString, NbtInt::of)
        ));
        v.put("residentNames", NbtHelper.fromMap(new NbtCompound(), residentNames, Object::toString, NbtString::of));
        v.put("residentHomes", NbtHelper.fromMap(new NbtCompound(), residentHomes, Object::toString, NbtLong::of));
        v.putInt("unspentMood", unspentMood);
        v.putFloat("populationThresholdFloat", populationThreshold);
        v.putFloat("marriageThresholdFloat", marriageThreshold);
        if (!buildings.isEmpty()) {
            // 村界持久化 + 随网络发给客户端：客户端没有 world，算不了区域合并，必须直接带过去
            v.putInt("boxMinX", box.getMinX());
            v.putInt("boxMinY", box.getMinY());
            v.putInt("boxMinZ", box.getMinZ());
            v.putInt("boxMaxX", box.getMaxX());
            v.putInt("boxMaxY", box.getMaxY());
            v.putInt("boxMaxZ", box.getMaxZ());
        }
        v.put("buildings", NbtHelper.fromList(buildings.values(), Building::save));

        NbtList storageList = new NbtList();
        for (ItemStack buffered : storageBuffer) {
            if (buffered != null && !buffered.isEmpty()) {
                storageList.add(buffered.writeNbt(new NbtCompound()));
            }
        }
        v.put("storageBuffer", storageList);
        v.putBoolean("autoScan", autoScan);
        v.putBoolean("mayorEstablished", mayorEstablished);
        v.putBoolean("mayorVacant", mayorVacant);
        if (mayor != null) v.putString("mayor", mayor.toString());
        v.put("residentFavor", NbtHelper.fromMap(new NbtCompound(), residentFavor, UUID::toString,
                scores -> NbtHelper.fromMap(new NbtCompound(), scores, UUID::toString, NbtInt::of)));
        v.put("initializedFavorPairs", NbtHelper.fromList(initializedFavorPairs, NbtString::of));
        v.put("initializedPlayerHearts", NbtHelper.fromList(initializedPlayerHearts, NbtString::of));
        v.put("electionScoreFloor", NbtHelper.fromMap(new NbtCompound(), electionScoreFloor, UUID::toString, NbtInt::of));
        v.put("buildingTasks", NbtHelper.fromList(buildingTasks, NbtString::of));
        v.put("workTasks", NbtHelper.fromList(workTasks, NbtString::of));
        v.put("mayorAssignedJobs", NbtHelper.fromList(mayorAssignedJobs, id -> NbtString.of(id.toString())));
        v.put("mayoralCandidates", NbtHelper.fromList(mayoralCandidates, id -> NbtString.of(id.toString())));
        return v;
    }

    public void merge(Village village) {
        buildings.putAll(village.buildings);
        unspentMood += village.unspentMood;
        // 并村不能把居民/声望/好感/村长/任务扔掉：否则被并进别的村的村民会变成无村黑户
        residentNames.putAll(village.residentNames);
        residentHomes.putAll(village.residentHomes);
        village.reputation.forEach((player, map) ->
                reputation.computeIfAbsent(player, ignored -> new HashMap<>()).putAll(map));
        village.residentFavor.forEach((from, map) ->
                residentFavor.computeIfAbsent(from, ignored -> new HashMap<>()).putAll(map));
        initializedFavorPairs.addAll(village.initializedFavorPairs);
        initializedPlayerHearts.addAll(village.initializedPlayerHearts);
        village.electionScoreFloor.forEach((id, score) -> electionScoreFloor.merge(id, score, Math::max));
        village.unspentHearts.forEach((id, hearts) -> unspentHearts.merge(id, hearts, Integer::sum));
        village.mayoralCandidates.stream().filter(id -> !mayoralCandidates.contains(id)).forEach(mayoralCandidates::add);
        village.buildingTasks.stream().filter(task -> !buildingTasks.contains(task)).forEach(buildingTasks::add);
        village.workTasks.stream().filter(task -> !workTasks.contains(task)).forEach(workTasks::add);
        village.mayorAssignedJobs.stream().filter(id -> !mayorAssignedJobs.contains(id)).forEach(mayorAssignedJobs::add);
        if (mayor == null) {
            mayor = village.mayor;
            mayorVacant = village.mayorVacant;
            mayorEstablished |= village.mayorEstablished;
        }
        storageBuffer.addAll(village.storageBuffer);
        // 修复（并国丢账）：原来 merge 搬了 15 个字段，唯独漏了 emcTreasury / pendingImmigrants，
        // 而 defeat() 紧接着就 removeVillage(loser) —— 战败村的 EMC 公库余额与移民欠账凭空蒸发。
        emcTreasury += village.emcTreasury;
        pendingImmigrants += village.pendingImmigrants;
        // 修复（并国后生育/移民全停）：beds 是 POI 床位计数的**缓存**，原来不处理它 ——
        // 战败方的建筑一起搬过来了，但胜方的 beds 还是旧值，getMaxPopulation() 偏小，
        // 而 residentNames 多了全部战败方人口 → hasSpace() 立刻 false。
        // 注意不能写 `beds += village.beds`：那样只是把两个陈旧缓存相加，下次重扫会被覆盖，
        // 结果不可预测。这里只需作废缓存，让 getMaxPopulation() 按合并后的建筑重新数一遍。
        lastBedSync = 0;
        // 被并掉的村 id 不再存在：胜方对它的摩擦条目必须清掉，否则会随存档永久残留、
        // 每天 warTick 还对着一个死 id 累加。
        village.tension.keySet().forEach(tension::remove);
        calculateDimensions();
    }

    public boolean isVillage() {
        return getBuildings().size() >= Config.getInstance().minimumBuildingsToBeConsideredAVillage;
    }

    public void updateResident(VillagerEntityMCA e) {
        UUID id = e.getUuid();
        residentNames.put(id, e.getName().getString());
        if (!e.isBaby()) registerMayoralCandidate(id);
        // 15 is applied only to newly observed resident pairs, never overriding saved relationship progress.
        for (UUID other : residentNames.keySet()) {
            if (other.equals(id)) continue;
            initializeResidentFavor(id, other);
            initializeResidentFavor(other, id);
        }
        residentFavor.computeIfAbsent(id, ignored -> new HashMap<>());
        markDirty();

        Optional<GlobalPos> home = e.getResidency().getHome();
        // chs.113 修复：residentHomes 只存坐标不存维度，跨维度同坐标会串成"幽灵住户"。
        // 这里只登记与本村同维度的住址（不同维度的床不算本村住房）。
        if (home.isPresent() && (world == null || home.get().getDimension() == world.getRegistryKey())) {
            residentHomes.put(e.getUuid(), home.get().getPos().asLong());
        } else {
            residentHomes.remove(e.getUuid());
        }
    }

    public Map<UUID, String> getResidentNames() {
        return residentNames;
    }

    public boolean hasResident(UUID id) {
        return residentNames.containsKey(id);
    }

    public void removeResident(VillagerEntityMCA villager) {
        removeResident(villager.getUuid());
    }

    public void removeResident(UUID uuid) {
        residentNames.remove(uuid);
        residentHomes.remove(uuid);
        mayoralCandidates.remove(uuid);
        mayorAssignedJobs.remove(uuid);
        residentFavor.remove(uuid);
        // 同时清掉别人对他的好感、已初始化标记与竞选分，避免“已故村民”还占着房屋/选举数据
        residentFavor.values().forEach(map -> map.remove(uuid));
        initializedFavorPairs.removeIf(key -> key.startsWith(uuid + ">") || key.endsWith(">" + uuid));
        initializedPlayerHearts.removeIf(key -> key.startsWith(uuid + ">") || key.endsWith(">" + uuid));
        electionScoreFloor.remove(uuid);
        if (mayor != null && mayor.equals(uuid)) {
            declareMayorDead();
        }
        // 房屋区域里残留的屋主/住户一并清掉，地图和房屋设置里不会再显示已离开（或已故）的村民
        if (world != null) {
            HouseRegions.get(world).purgeMember(uuid);
        }
        cleanReputation();
        markDirty();
    }

    public VillageGuardsManager getVillageGuardsManager() {
        return villageGuardsManager;
    }

    public Optional<CivilRegistryManager> getCivilRegistry() {
        return world != null ? Optional.of(CivilRegistryManager.get(world, this)) : Optional.empty();
    }
}
