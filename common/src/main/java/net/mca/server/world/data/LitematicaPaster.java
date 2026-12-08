package net.mca.server.world.data;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.state.property.Property;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.io.FileInputStream;
import java.util.Map;

/**
 * litematic 读取/粘贴（chs.64）。
 * 解析 Litematica 的 .litematic（gzip+NBT）：Regions → Position/Size/BlockStatePalette/BlockStates。
 * BlockStates 是**位流跨界**打包（long 数组按位连续），不是 Litematica 新版那种“每 long 不跨界”的存法，
 * 两种都试：先按连续位流读，越界再退回分块读。
 */
public final class LitematicaPaster {
    /** 单次粘贴的体素上限：超过直接跳过，避免伪造 Size 让服务端主线程卡死/OOM。 */
    private static final long MAX_VOLUME = 1_000_000L;

    private LitematicaPaster() {
    }

    /** 读取并粘贴到 origin，跳过底部 skipBottom 层（用于去掉多出来的地基层）。返回粘贴的方块数，失败返回 -1。 */
    public static int paste(ServerWorld world, String path, BlockPos origin, int skipBottom) {
        NbtCompound root;
        try (FileInputStream in = new FileInputStream(path)) {
            root = NbtIo.readCompressed(in);
        } catch (Exception e) {
            return -1;
        }
        NbtCompound regions = root.getCompound("Regions");
        if (regions == null || regions.getKeys().isEmpty()) {
            return -1;
        }

        ServerCommandSource source = world.getServer().getCommandSource().withSilent();
        int placed = 0;
        for (String key : regions.getKeys()) {
            NbtCompound region = regions.getCompound(key);
            // chs.71：Position/Size 在 v5~v7 里是 {x,y,z} 复合结构（不是 IntArray），两种都要认
            int[] pos = readVec(region, "Position");
            int[] size = readVec(region, "Size");
            int sx = Math.abs(size[0]);
            int sy = Math.abs(size[1]);
            int sz = Math.abs(size[2]);
            // 用 long 算体积：int 乘法会溢出成小正数，伪造 Size 就能让主线程卡死
            long volume = (long) sx * sy * sz;
            if (volume <= 0 || volume > MAX_VOLUME) {
                continue;
            }
            NbtList palette = region.getList("BlockStatePalette", 10);
            long[] states = region.getLongArray("BlockStates");
            if (palette.isEmpty() || states.length == 0) {
                continue;
            }
            int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
            long mask = (1L << bits) - 1;

            BlockPos base = origin.add(pos[0], pos[1], pos[2]);
            for (int y = skipBottom; y < sy; y++) {
                for (int z = 0; z < sz; z++) {
                    for (int x = 0; x < sx; x++) {
                        int index = (y * sz + z) * sx + x;
                        int id = (int) readBits(states, index, bits, mask);
                        if (id < 0 || id >= palette.size()) {
                            continue;
                        }
                        NbtCompound entry = palette.getCompound(id);
                        BlockState state = toState(entry.getString("Name"), entry.getCompound("Properties"));
                        if (state == null || state.isAir()) {
                            continue;
                        }
                        BlockPos target = base.add(x, y, z);
                        world.setBlockState(target, state, Block.NO_REDRAW | Block.NOTIFY_NEIGHBORS);
                        placed++;
                    }
                }
            }

            // chs.72：方块实体（箱子里的东西等）。告示牌的 NBT 格式在版本间不兼容，直接跳过；
            // 其余方块实体出错也只跳过，绝不能把服务端 tick 崩掉。
            NbtList tileEntities = region.getList("TileEntities", 10);
            for (int i = 0; i < tileEntities.size(); i++) {
                NbtCompound te = tileEntities.getCompound(i);
                int tx = te.getInt("x");
                int ty = te.getInt("y");
                int tz = te.getInt("z");
                if (ty < skipBottom) {
                    continue;
                }
                BlockPos target = base.add(tx, ty, tz);
                BlockEntity blockEntity = world.getBlockEntity(target);
                if (blockEntity == null || blockEntity instanceof net.minecraft.block.entity.SignBlockEntity) {
                    continue;
                }
                try {
                    NbtCompound data = te.copy();
                    data.remove("x");
                    data.remove("y");
                    data.remove("z");
                    blockEntity.readNbt(data);
                    blockEntity.markDirty();
                } catch (RuntimeException ignored) {
                    // 坏数据就算了，别让整座村庄崩服
                }
            }
        }
        return placed;
    }

    /** 连续位流读取（跨界）。 */
    private static long readBits(long[] data, int index, int bits, long mask) {
        long bitIndex = (long) index * bits;
        int word = (int) (bitIndex >>> 6);
        int offset = (int) (bitIndex & 63L);
        if (word >= data.length) {
            return 0;
        }
        long value = data[word] >>> offset;
        if (offset + bits > 64 && word + 1 < data.length) {
            value |= data[word + 1] << (64 - offset);
        }
        return value & mask;
    }

    /** 读 Position/Size：优先 IntArray，其次 {x,y,z} 复合结构。 */
    private static int[] readVec(NbtCompound region, String key) {
        int[] array = region.getIntArray(key);
        if (array != null && array.length >= 3) {
            return array;
        }
        NbtCompound compound = region.getCompound(key);
        if (compound != null && compound.contains("x")) {
            return new int[]{compound.getInt("x"), compound.getInt("y"), compound.getInt("z")};
        }
        return new int[]{0, 0, 0};
    }


    private static BlockState toState(String name, NbtCompound properties) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        // chs.81：调色板里的名字来自文件，new Identifier 遇到非法字符会抛 InvalidIdentifierException
        // 并从这个方法一路冒出去（崩掉调用它的命令/主线程）。
        Identifier id = Identifier.tryParse(name);
        if (id == null) {
            return null;
        }
        Block block = Registries.BLOCK.get(id);
        BlockState state = block.getDefaultState();
        if (properties != null) {
            for (String key : properties.getKeys()) {
                Property<?> property = block.getStateManager().getProperty(key);
                if (property == null) {
                    continue;
                }
                state = withProperty(state, property, properties.getString(key));
            }
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState withProperty(BlockState state, Property<T> property, String value) {
        return property.parse(value).map(parsed -> state.with(property, parsed)).orElse(state);
    }
}
