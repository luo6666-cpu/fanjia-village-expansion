package net.mca.server.world.data;

import net.minecraft.block.BedBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.BedPart;
import net.minecraft.entity.ai.brain.MemoryModuleType;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtString;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.GlobalPos;
import net.minecraft.world.PersistentState;
import net.minecraft.world.World;
import net.minecraft.world.poi.PointOfInterestStorage;
import net.minecraft.world.poi.PointOfInterestTypes;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 玩家用「房屋地界桩」划出来的房屋区域，带**主人**和**进入规则**：
 * - 白名单模式（默认）：名单里的村民才能进；
 * - 黑名单模式：名单里的村民不能进，其他人随便进；
 * - 主人永远能进。
 * 拦截在 VillagerLandPathNodeMaker（寻路层），所以没门、门开着、废墟小屋一样进不去。
 * **认床也查权限**（chs.39）：床在别人的区域里且没进名单，村民不会去认（详见 bedAllowedFor）。
 * 没有划进任何区域的屋子/空地保持原样，谁都能走。
 */
public class HouseRegions extends PersistentState {
    private static final String DATA_ID = "mca_house_regions";

    public static final class Region {
        private BlockPos min;
        private BlockPos max;
        private final Set<UUID> members = new LinkedHashSet<>();
        /** 家属：同住在这栋房里的人（自动按床的位置推导）。家属能进出，但没有房屋设置权/房权。 */
        private final Set<UUID> family = new LinkedHashSet<>();
        private UUID owner;
        /** true = 黑名单（名单里的人不许进）；false = 白名单（只有名单里的人能进）。chs.64 默认黑名单。 */
        private boolean blacklist = true;
        /** 旧存档（chs.20 之前）划的区域没有主人/模式，按“床在里面就能进”的旧规则处理。 */
        private boolean legacy;

        Region(BlockPos a, BlockPos b) {
            this.min = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
            this.max = new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
        }

        /** 两个区域在 X/Y/Z 三个轴上都有交集。 */
        public boolean intersects(Region other) {
            return min.getX() <= other.max.getX() && other.min.getX() <= max.getX()
                    && min.getY() <= other.max.getY() && other.min.getY() <= max.getY()
                    && min.getZ() <= other.max.getZ() && other.min.getZ() <= max.getZ();
        }

        /** 把另一块地并进来：范围取并集，白名单取并集，主人只在原本没有时继承。 */
        void absorb(Region other) {
            min = new BlockPos(Math.min(min.getX(), other.min.getX()),
                    Math.min(min.getY(), other.min.getY()),
                    Math.min(min.getZ(), other.min.getZ()));
            max = new BlockPos(Math.max(max.getX(), other.max.getX()),
                    Math.max(max.getY(), other.max.getY()),
                    Math.max(max.getZ(), other.max.getZ()));
            members.addAll(other.members);
            family.addAll(other.family);
            if (owner == null) {
                owner = other.owner;
            }
            legacy = legacy && other.legacy;
        }

        public boolean contains(int x, int y, int z) {
            return x >= min.getX() && x <= max.getX()
                    && y >= min.getY() && y <= max.getY()
                    && z >= min.getZ() && z <= max.getZ();
        }

        public boolean contains(BlockPos pos) {
            return contains(pos.getX(), pos.getY(), pos.getZ());
        }

        /**
         * 这个村民能不能进。ownBed = 他睡觉的床的位置（可能为空，仅旧存档用）。
         * chs.39：**不再因为“床在里面”就永远放行**——限权要真生效：
         * 被移出名单/被拉黑的住户由 VillageUpkeep 的巡查清掉 HOME 记忆（真搬走），不会一直溜回来；
         * 旧存档（chs.20 之前）划的区域没有主人/模式，仍按“床在里面就能进”的老规则处理。
         */
        public boolean permits(UUID uuid, BlockPos ownBed) {
            if (legacy) {
                return ownBed != null && contains(ownBed);
            }
            if (owner != null && owner.equals(uuid)) {
                return true;
            }
            // 黑名单优先：被拉黑的人不能靠"床在这里（家属）"绕过限制，否则限权永远不生效
            if (blacklist && members.contains(uuid)) {
                return false;
            }
            // 家属同住，必须能进出；但没有房权（不能改房屋设置、不能当房主）
            if (family.contains(uuid)) {
                return true;
            }
            return blacklist != members.contains(uuid);
        }

        public Set<UUID> family() {
            return family;
        }

        public void addFamily(UUID uuid) {
            // 登记家属不能顺手把 legacy 清掉：旧档区域要一直按"床在里面才能进"的规则走，
            // 否则第一次刷新就会变成"黑名单+空名单"（等于谁都能进）。
            if (uuid != null) {
                family.add(uuid);
            }
        }

        /** 旧档区域升级成新规则（补房主/改名单时调用）。 */
        public void clearLegacy() {
            legacy = false;
        }

        public void clearFamily() {
            family.clear();
        }

        public boolean isMember(UUID uuid) {
            return members.contains(uuid);
        }

        public Set<UUID> members() {
            return members;
        }


        public void setMembers(Set<UUID> uuids) {
            members.clear();
            members.addAll(uuids);
            legacy = false;
        }

        public void addMember(UUID uuid) {
            members.add(uuid);
            legacy = false;
        }

        public UUID getOwner() {
            return owner;
        }

        public void setOwner(UUID owner) {
            this.owner = owner;
            this.legacy = false;
        }

        public boolean isBlacklist() {
            return blacklist;
        }

        public void setBlacklist(boolean blacklist) {
            this.blacklist = blacklist;
            this.legacy = false;
        }

        public boolean isLegacy() {
            return legacy;
        }

        public BlockPos getMin() {
            return min;
        }

        public BlockPos getMax() {
            return max;
        }

        public BlockPos getCenter() {
            return new BlockPos((min.getX() + max.getX()) / 2, (min.getY() + max.getY()) / 2, (min.getZ() + max.getZ()) / 2);
        }

        NbtCompound save() {
            NbtCompound nbt = new NbtCompound();
            nbt.putLong("min", min.asLong());
            nbt.putLong("max", max.asLong());
            nbt.putBoolean("blacklist", blacklist);
            nbt.putBoolean("legacy", legacy);
            NbtList list = new NbtList();
            for (UUID uuid : members) {
                list.add(NbtString.of(uuid.toString()));
            }
            // 旧档区域不写 allowed，load 才能继续把它认成 legacy
            if (!legacy) {
                nbt.put("allowed", list);
            }
            NbtList familyList = new NbtList();
            for (UUID uuid : family) {
                familyList.add(NbtString.of(uuid.toString()));
            }
            nbt.put("family", familyList);
            if (owner != null) {
                nbt.putString("owner", owner.toString());
            }
            return nbt;
        }

        static Region load(NbtCompound nbt) {
            Region region = new Region(BlockPos.fromLong(nbt.getLong("min")), BlockPos.fromLong(nbt.getLong("max")));
            if (nbt.contains("allowed")) {
                region.blacklist = nbt.getBoolean("blacklist");
                NbtList list = nbt.getList("allowed", NbtElement.STRING_TYPE);
                for (int i = 0; i < list.size(); i++) {
                    try {
                        region.members.add(UUID.fromString(list.getString(i)));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                if (nbt.contains("owner")) {
                    try {
                        region.owner = UUID.fromString(nbt.getString("owner"));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                if (nbt.contains("family")) {
                    NbtList familyList = nbt.getList("family", NbtElement.STRING_TYPE);
                    for (int i = 0; i < familyList.size(); i++) {
                        try {
                            region.family.add(UUID.fromString(familyList.getString(i)));
                        } catch (IllegalArgumentException ignored) {
                        }
                    }
                }
            } else {
                region.legacy = true;
            }
            if (nbt.contains("legacy")) {
                region.legacy = nbt.getBoolean("legacy");
            }
            return region;
        }
    }

    private final List<Region> regions = new ArrayList<>();

    public HouseRegions() {
    }

    public HouseRegions(NbtCompound nbt) {
        NbtList list = nbt.getList("regions", NbtElement.COMPOUND_TYPE);
        for (int i = 0; i < list.size(); i++) {
            regions.add(Region.load(list.getCompound(i)));
        }
    }

    public static HouseRegions get(ServerWorld world) {
        return world.getPersistentStateManager().getOrCreate(HouseRegions::new, HouseRegions::new, DATA_ID);
    }

    @Override
    public NbtCompound writeNbt(NbtCompound nbt) {
        NbtList list = new NbtList();
        for (Region region : regions) {
            list.add(region.save());
        }
        nbt.put("regions", list);
        return nbt;
    }

    public List<Region> regions() {
        return regions;
    }

    public void purgeMember(UUID uuid) {
        boolean changed = false;
        for (Region region : regions) {
            if (region.owner != null && region.owner.equals(uuid)) {
                region.owner = null;
                changed = true;
            }
            if (region.members.remove(uuid)) changed = true;
            if (region.family.remove(uuid)) changed = true;
        }
        if (changed) markDirty();
    }

    public boolean isEmpty() {
        return regions.isEmpty();
    }

    public Region regionAt(BlockPos pos) {
        for (Region region : regions) {
            if (region.contains(pos)) {
                return region;
            }
        }
        return null;
    }

    public Region add(BlockPos a, BlockPos b) {
        Region region = new Region(a, b);
        regions.add(region);
        markDirty();
        return region;
    }

    /** 和已有区域在 X/Y/Z 三个轴上都有交集就算重叠。 */
    public Region overlapping(BlockPos a, BlockPos b) {
        Region probe = new Region(a, b);
        for (Region region : regions) {
            if (region.intersects(probe)) {
                return region;
            }
        }
        return null;
    }

    /**
     * 划一块地：和已有区域重叠就**强制合并成一块**（范围取并集、白名单取并集、主人继承），
     * 不会留下两块互相盖住的地界。返回最终的那块区域；merged[0] 表示这次是否发生了合并。
     */
    public Region mark(BlockPos a, BlockPos b, boolean[] merged) {
        Region probe = new Region(a, b);
        List<Region> hits = new ArrayList<>();
        for (Region region : regions) {
            if (region.intersects(probe)) {
                hits.add(region);
            }
        }

        if (hits.isEmpty()) {
            regions.add(probe);
            markDirty();
            if (merged != null) {
                merged[0] = false;
            }
            return probe;
        }

        Region target = hits.get(0);
        target.absorb(probe);
        for (int i = 1; i < hits.size(); i++) {
            target.absorb(hits.get(i));
            regions.remove(hits.get(i));
        }
        markDirty();
        if (merged != null) {
            merged[0] = true;
        }
        return target;
    }

    public boolean removeAt(BlockPos pos) {
        Region region = regionAt(pos);
        if (region == null) {
            return false;
        }
        regions.remove(region);
        markDirty();
        return true;
    }

    /** 村庄范围（用于“住房设置”里列本村的房子）。 */
    public List<Region> within(BlockPos min, BlockPos max) {
        List<Region> result = new ArrayList<>();
        for (Region region : regions) {
            BlockPos c = region.getCenter();
            if (c.getX() >= min.getX() && c.getX() <= max.getX() && c.getZ() >= min.getZ() && c.getZ() <= max.getZ()) {
                result.add(region);
            }
        }
        return result;
    }

    /**
     * 这张床这个村民能不能认领（chs.39）：床落在房屋区域里时，必须有区域的进入权限，
     * 没房的村民不能随便住进别人的房子/自己以前被限权的房子。
     */
    public static boolean bedAllowedFor(ServerWorld world, net.mca.entity.VillagerEntityMCA villager, BlockPos bed) {
        Region region = get(world).regionAt(bed);
        // 必须把床的位置传进去：legacy（旧档）区域的规则就是"床在里面才能认"
        return region == null || region.permits(villager.getUuid(), bed);
    }

    /**
     * 区域里的**所有**床（只取床头那半格，一张床算一张）。
     *
     * <p>chs.106：房子容量 = 床位数。旧实现只找"第一张床"，于是多个人可以认到同一张床上 ——
     * 这就是"一栋房住好几个人"的根源。
     */
    public static java.util.List<BlockPos> beds(World world, Region region) {
        java.util.List<BlockPos> list = new java.util.ArrayList<>();
        BlockPos.Mutable mutable = new BlockPos.Mutable();
        for (int x = region.min.getX(); x <= region.max.getX(); x++) {
            for (int y = region.min.getY(); y <= region.max.getY(); y++) {
                for (int z = region.min.getZ(); z <= region.max.getZ(); z++) {
                    if (world instanceof ServerWorld serverWorld
                            && !serverWorld.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    BlockState state = world.getBlockState(mutable.set(x, y, z));
                    if (state.getBlock() instanceof BedBlock
                            && state.contains(BedBlock.PART)
                            && state.get(BedBlock.PART) == BedPart.HEAD) {
                        list.add(new BlockPos(x, y, z));
                    }
                }
            }
        }
        return list;
    }

    /** 这栋房子有几张床（= 能住几个人）。 */
    public static int bedCount(World world, Region region) {
        return beds(world, region).size();
    }

    /** HOME 落在这个区域里的村民（加载中的）。 */
    public static java.util.List<net.mca.entity.VillagerEntityMCA> occupants(ServerWorld world, Region region) {
        net.minecraft.util.math.Box box = new net.minecraft.util.math.Box(
                region.min.getX(), region.min.getY() - 1, region.min.getZ(),
                region.max.getX() + 1, region.max.getY() + 2, region.max.getZ() + 1);
        return world.getEntitiesByClass(net.mca.entity.VillagerEntityMCA.class, box,
                e -> e.isAlive() && e.getResidency().getHome()
                        .map(home -> home.getPos())
                        .map(region::contains)
                        .orElse(false));
    }

    /**
     * 占床人数 —— **婴儿/幼儿不算**（MCA 里他们跟父母睡一张床），
     * 其余（儿童/少年/成年）每人都要有一张自己的床。
     */
    public static int residentCount(ServerWorld world, Region region) {
        int n = 0;
        for (net.mca.entity.VillagerEntityMCA occupant : occupants(world, region)) {
            net.mca.entity.ai.relationship.AgeState age = occupant.getAgeState();
            if (age == net.mca.entity.ai.relationship.AgeState.BABY
                    || age == net.mca.entity.ai.relationship.AgeState.TODDLER) {
                continue;
            }
            n++;
        }
        return n;
    }

    /** 还空着的床（没有任何村民的 HOME 指着它）；没有就返回 null。 */
    public static BlockPos findFreeBed(ServerWorld world, Region region) {
        java.util.Set<Long> claimed = new java.util.HashSet<>();
        for (net.mca.entity.VillagerEntityMCA occupant : occupants(world, region)) {
            occupant.getResidency().getHome()
                    .filter(home -> home.getDimension() == world.getRegistryKey())
                    .ifPresent(home -> claimed.add(home.getPos().asLong()));
        }
        for (BlockPos bed : beds(world, region)) {
            if (!claimed.contains(bed.asLong())) {
                return bed;
            }
        }
        return null;
    }
    /** 区域里的一格床（床头那半格），没有就返回 null。 */
    public static BlockPos findBed(World world, Region region) {
        BlockPos.Mutable mutable = new BlockPos.Mutable();
        for (int x = region.min.getX(); x <= region.max.getX(); x++) {
            for (int y = region.min.getY(); y <= region.max.getY(); y++) {
                for (int z = region.min.getZ(); z <= region.max.getZ(); z++) {
                    // chs.81：没有这个判断时，未加载区块上的 getBlockState 会**同步加载/生成区块**，
                    // 大区域 + 每 10 秒巡查一遍 = 硬卡顿。
                    if (world instanceof net.minecraft.server.world.ServerWorld serverWorld
                            && !serverWorld.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    BlockState state = world.getBlockState(mutable.set(x, y, z));
                    if (state.getBlock() instanceof BedBlock
                            && state.contains(BedBlock.PART)
                            && state.get(BedBlock.PART) == BedPart.HEAD) {
                        return new BlockPos(x, y, z);
                    }
                }
            }
        }
        return null;
    }

    /**
     * 把一个村民“搬进”这个区域：认领区域里的床，写 HOME 记忆并登记为居民。
     * 已经有房子的村民不处理（返回 false）。
     */
    public static boolean moveVillagerIn(ServerWorld world, Region region, net.mca.entity.VillagerEntityMCA villager) {
        if (villager.getResidency().getHome().isPresent()) {
            return false;
        }
        // chs.106：容量 = 床数（婴儿/幼儿跟父母睡，不占名额）。住满了就拒绝。
        int capacity = bedCount(world, region);
        if (capacity <= 0 || residentCount(world, region) >= capacity) {
            return false;
        }
        // 必须是**空床**：旧写法永远拿"第一张床"，多个人会认到同一张床上
        BlockPos bed = findFreeBed(world, region);
        if (bed == null) {
            return false;
        }

        PointOfInterestStorage poi = world.getPointOfInterestStorage();
        poi.getPosition(type -> type.matchesKey(PointOfInterestTypes.HOME), (a, b) -> true, bed, 1);
        villager.getBrain().getOptionalMemory(MemoryModuleType.HOME).ifPresent(old -> {
            villager.releaseTicketFor(MemoryModuleType.HOME);
            villager.getBrain().forget(MemoryModuleType.HOME);
        });
        villager.getBrain().remember(MemoryModuleType.HOME, GlobalPos.create(world.getRegistryKey(), bed));
        villager.getResidency().seekHome();
        return true;
    }
}
