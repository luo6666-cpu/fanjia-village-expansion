package net.mca.server.world.data;

import net.minecraft.block.BedBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.enums.BedPart;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.block.enums.SlabType;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtTagSizeTracker;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.state.property.Properties;
import net.minecraft.state.property.Property;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.zip.GZIPInputStream;

/** A bounded, validated structure from the server's data packs. */
record VillageBlueprint(int width, int height, int depth, List<BlockPos> cells, List<BlockState> states, int[] partners) {
    VillageBlueprint {
        partners = partners.clone();
    }

    @Override
    public int[] partners() {
        return partners.clone();
    }

    int partner(int index) {
        return partners[index];
    }

    static VillageBlueprint load(ServerWorld world, Identifier id) throws IOException {
        var path = new Identifier(id.getNamespace(), "structures/" + id.getPath() + ".nbt");
        var resource = world.getServer().getResourceManager().getResource(path);
        if (resource.isEmpty()) throw new IllegalArgumentException("NO_BLUEPRINT " + id);
        NbtCompound root;
        try (var input = new DataInputStream(new BufferedInputStream(new GZIPInputStream(resource.get().getInputStream())))) {
            root = NbtIo.read(input, new NbtTagSizeTracker(16L * 1024 * 1024));
        }
        var size = root.getList("size", NbtElement.INT_TYPE);
        if (size.size() != 3) throw new IllegalArgumentException("INVALID_SIZE " + id);
        int w = size.getInt(0), h = size.getInt(1), d = size.getInt(2);
        if (Math.min(w, Math.min(h, d)) < 1 || Math.max(w, Math.max(h, d)) > 64) {
            throw new IllegalArgumentException("SIZE_LIMIT 64 per axis");
        }
        if (!root.getList("entities", NbtElement.COMPOUND_TYPE).isEmpty()) {
            throw new IllegalArgumentException("UNSUPPORTED_BLUEPRINT_ENTITIES");
        }
        var palette = root.getList("palette", NbtElement.COMPOUND_TYPE);
        var blocks = root.getList("blocks", NbtElement.COMPOUND_TYPE);
        if (palette.isEmpty() || blocks.isEmpty() || blocks.size() > 32768) {
            throw new IllegalArgumentException("INVALID_BLUEPRINT or SIZE_LIMIT 32768 cells");
        }
        VillageRecipes recipes = new VillageRecipes(world);
        List<BlockPos> cells = new ArrayList<>();
        List<BlockState> states = new ArrayList<>();
        var used = new HashSet<BlockPos>();
        var checked = new HashSet<BlockState>();
        BlockState[] resolved = new BlockState[palette.size()];
        for (int i = 0; i < blocks.size(); i++) {
            NbtCompound entry = blocks.getCompound(i);
            var coords = entry.getList("pos", NbtElement.INT_TYPE);
            int index = entry.getInt("state");
            if (coords.size() != 3 || !entry.contains("state", NbtElement.INT_TYPE) || index < 0 || index >= palette.size()) {
                throw new IllegalArgumentException("INVALID_BLUEPRINT_CELL " + i);
            }
            BlockPos p = new BlockPos(coords.getInt(0), coords.getInt(1), coords.getInt(2));
            if (p.getX() < 0 || p.getX() >= w || p.getY() < 0 || p.getY() >= h || p.getZ() < 0 || p.getZ() >= d
                    || !used.add(p)) throw new IllegalArgumentException("INVALID_BLUEPRINT_POSITION " + p.toShortString());
            if (resolved[index] == null) resolved[index] = readState(palette.getCompound(index));
            BlockState state = resolved[index];
            if (state.isAir()) continue;
            if (checked.add(state)) {
                if (state.getBlock().asItem() == Items.AIR || !recipes.hasRecipe(state.getBlock().asItem())) {
                    throw new IllegalArgumentException("NO_RECIPE " + Registries.BLOCK.getId(state.getBlock()));
                }
                // Doors (and beds) are now allowed. Keep rejecting fluids and every
                // other two-block-tall state (tall plants, etc.) that we cannot pair.
                if (!state.getFluidState().isEmpty()
                        || (state.contains(Properties.DOUBLE_BLOCK_HALF) && !(state.getBlock() instanceof DoorBlock))) {
                    throw new IllegalArgumentException("UNSUPPORTED_BLOCK_STATE " + state);
                }
            }
            checkNbt(entry, p);
            cells.add(p);
            states.add(state);
        }
        if (cells.isEmpty()) throw new IllegalArgumentException("EMPTY_BLUEPRINT " + id);
        int[] partners = pairCells(cells, states, id);
        return new VillageBlueprint(w, h, d, List.copyOf(cells), List.copyOf(states), partners);
    }

    /**
     * A block entity entry is tolerated only when it carries a bare string "id" and
     * nothing else. Real payloads (commands, containers, spawners, ...) are rejected;
     * this NBT is never applied to placed blocks anyway (VillageWork.place is state-only).
     */
    private static void checkNbt(NbtCompound entry, BlockPos p) {
        if (!entry.contains("nbt")) return;
        NbtCompound nbt = entry.getCompound("nbt");
        if (nbt.getKeys().size() != 1 || !nbt.contains("id", NbtElement.STRING_TYPE)) {
            throw new IllegalArgumentException("UNSUPPORTED_BLOCK_ENTITY_DATA " + p.toShortString());
        }
    }

    /** Door lower->upper, bed foot->head along FACING; mutual, same block, all but the half/part property equal. */
    private static int[] pairCells(List<BlockPos> cells, List<BlockState> states, Identifier id) {
        int[] partners = new int[cells.size()];
        Arrays.fill(partners, -1);
        var indices = new java.util.HashMap<BlockPos, Integer>();
        for (int i = 0; i < cells.size(); i++) indices.put(cells.get(i), i);
        for (int i = 0; i < cells.size(); i++) {
            BlockState state = states.get(i);
            BlockPos pos = cells.get(i);
            BlockPos companion;
            Property<?> varying;
            if (state.getBlock() instanceof DoorBlock) {
                varying = Properties.DOUBLE_BLOCK_HALF;
                companion = state.get(Properties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER ? pos.down() : pos.up();
            } else if (state.getBlock() instanceof BedBlock) {
                varying = BedBlock.PART;
                companion = pos.offset(BedBlock.getOppositePartDirection(state));
            } else {
                continue;
            }
            Integer partner = indices.get(companion);
            if (partner == null) {
                throw new IllegalArgumentException("INVALID_PAIRED_BLOCK " + id + " missing companion at " + companion.toShortString());
            }
            BlockState other = states.get(partner);
            if (!sameExcept(state, other, varying)
                    || state.getEntries().get(varying).equals(other.getEntries().get(varying))) {
                throw new IllegalArgumentException("INVALID_PAIRED_BLOCK " + id + " mismatched companion at " + companion.toShortString());
            }
            partners[i] = partner;
        }
        return partners;
    }

    private static boolean sameExcept(BlockState a, BlockState b, Property<?> exclude) {
        if (a.getBlock() != b.getBlock()) return false;
        var ma = a.getEntries();
        var mb = b.getEntries();
        if (ma.size() != mb.size()) return false;
        for (var e : ma.entrySet()) {
            if (e.getKey() == exclude) continue;
            if (!Objects.equals(e.getValue(), mb.get(e.getKey()))) return false;
        }
        return true;
    }

    /** Door UPPER half / bed HEAD: the cell that is placed second and not charged separately. */
    static boolean isSecondHalf(BlockState state) {
        if (state.getBlock() instanceof DoorBlock) {
            return state.get(Properties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER;
        }
        if (state.getBlock() instanceof BedBlock) {
            return state.get(BedBlock.PART) == BedPart.HEAD;
        }
        return false;
    }

    /** Vanilla item count for one cell. Door/bed pairs are charged once via isSecondHalf. */
    static int itemCount(BlockState state) {
        if (state.contains(Properties.SLAB_TYPE) && state.get(Properties.SLAB_TYPE) == SlabType.DOUBLE) return 2;
        if (state.contains(Properties.CANDLES)) return state.get(Properties.CANDLES);
        if (state.contains(Properties.EGGS)) return state.get(Properties.EGGS);
        if (state.contains(Properties.PICKLES)) return state.get(Properties.PICKLES);
        if (state.contains(Properties.LAYERS)) return state.get(Properties.LAYERS);
        return 1;
    }

    private static BlockState readState(NbtCompound tag) {
        String name = tag.getString("Name");
        if (name.equals("minecraft:short_grass")) name = "minecraft:grass";
        Identifier id = Identifier.tryParse(name);
        if (id == null || !Registries.BLOCK.containsId(id)) throw new IllegalArgumentException("UNKNOWN_BLOCK " + name);
        var block = Registries.BLOCK.get(id);
        BlockState state = block.getDefaultState();
        NbtCompound props = tag.getCompound("Properties");
        for (String key : props.getKeys()) {
            var property = block.getStateManager().getProperty(key);
            String value = props.getString(key);
            if (property == null) throw new IllegalArgumentException("INVALID_BLOCK_PROPERTY " + name + " " + key);
            state = withProperty(state, property, value);
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState withProperty(BlockState state,
            net.minecraft.state.property.Property<T> property, String value) {
        return state.with(property, property.parse(value).orElseThrow(() ->
                new IllegalArgumentException("INVALID_BLOCK_VALUE " + property.getName() + "=" + value)));
    }

    BlockPos align(ServerWorld world, BlockPos origin) {
        int y = origin.getY();
        var columns = new java.util.HashMap<BlockPos, Integer>();
        for (BlockPos p : cells) columns.merge(new BlockPos(p.getX(), 0, p.getZ()), p.getY(), Math::min);
        for (var e : columns.entrySet()) {
            int x = origin.getX() + e.getKey().getX(), z = origin.getZ() + e.getKey().getZ();
            BlockPos column = new BlockPos(x, origin.getY(), z);
            if (!world.getWorldBorder().contains(column) || !world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) {
                throw new IllegalArgumentException("UNAVAILABLE_SITE " + column.toShortString());
            }
            y = Math.max(y, world.getTopY(Heightmap.Type.MOTION_BLOCKING, x, z) - e.getValue());
        }
        BlockPos at = new BlockPos(origin.getX(), y, origin.getZ());
        if (!world.isInBuildLimit(at) || !world.isInBuildLimit(at.up(height - 1))) {
            throw new IllegalArgumentException("WORLD_HEIGHT_LIMIT " + at.toShortString());
        }
        return at;
    }
}
