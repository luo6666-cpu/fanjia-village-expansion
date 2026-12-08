package net.mca.client.gui;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.MapColor;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.color.world.BiomeColors;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.texture.NativeImageBackedTexture;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.Heightmap;

/**
 * Surface-only map of loaded client chunks. Overscan and throttling keep panning responsive.
 */
public class VillageMapTexture {
    private static final Identifier ID = new Identifier("mca", "dynamic/village_map");
    private static final int MAX_SIZE = 1024;
    private static final int OVERSCAN = 48;
    /** chs.81：单次重建最多采样多少像素。拖远时原来能到 1024×1024（100 万次方块/高度图读取 + 4MB 上传）。 */
    private static final int PIXEL_BUDGET = 262_144;

    private NativeImageBackedTexture texture;
    private long lastBuild;
    /** chs.81：上一次重建耗时（ms），用来做自适应节流。 */
    private long lastBuildMs;
    private int originX;
    private int originZ;
    private int step = 1;
    private int imgW;
    private int imgH;

    public Identifier id() {
        return ID;
    }

    public int getImageWidth() {
        return imgW;
    }

    public int getImageHeight() {
        return imgH;
    }

    public int getOriginX() {
        return originX;
    }

    public int getOriginZ() {
        return originZ;
    }

    public int getStep() {
        return step;
    }

    /** 可视区（方块坐标）是否已被当前贴图完全盖住。 */
    public boolean covers(int viewX, int viewZ, int viewW, int viewH) {
        return texture != null
                && originX <= viewX && viewX + viewW <= originX + imgW * step
                && originZ <= viewZ && viewZ + viewH <= originZ + imgH * step;
    }

    public void ensure(MinecraftClient client, int viewX, int viewZ, int viewW, int viewH, boolean dragging) {
        if (client.world == null || viewW <= 0 || viewH <= 0) {
            return;
        }
        long now = System.currentTimeMillis();
        // chs.81：重建跑在渲染线程上，所以间隔要按"上一次花了多久"自适应，
        // 否则大村庄一重建就是几十上百毫秒，每 400ms 一次等于持续卡顿。
        long busyFactor = Math.max(0, lastBuildMs) * 40;
        if (covers(viewX, viewZ, viewW, viewH)) {
            // 盖住了：不拖拽时重建一次让新放的方块显出来（默认 2 秒，卡的话自动拉长）
            if (dragging || now - lastBuild < Math.max(2000, busyFactor)) {
                return;
            }
        } else {
            // 没盖住（拖出了 overscan）：拖拽中 400ms 一次，松手后 100ms 内跟上
            long interval = Math.max(dragging ? 400 : 100, dragging ? busyFactor : busyFactor / 4);
            if (texture != null && now - lastBuild < interval) {
                return;
            }
        }
        rebuild(client, viewX - OVERSCAN, viewZ - OVERSCAN, viewW + OVERSCAN * 2, viewH + OVERSCAN * 2, dragging);
    }

    private void rebuild(MinecraftClient client, int x, int z, int sizeX, int sizeZ, boolean cheap) {
        long started = System.currentTimeMillis();
        // 1 像素 = 1 方块：绝不隔格采样，否则房子会缺块、拖拽时更明显。
        // 只有视野大到超出贴图上限时才降采样（此时一格本来就不足 1 像素显示）。
        int step = Math.max(1, MathHelper.ceil((float) Math.max(sizeX, sizeZ) / MAX_SIZE));
        int w = MathHelper.clamp(MathHelper.ceil((float) sizeX / step), 1, MAX_SIZE);
        int h = MathHelper.clamp(MathHelper.ceil((float) sizeZ / step), 1, MAX_SIZE);
        // chs.81：把单次采样量压到预算内（详见 PIXEL_BUDGET）
        while ((long) w * h > PIXEL_BUDGET && step < 16) {
            step++;
            w = MathHelper.clamp(MathHelper.ceil((float) sizeX / step), 1, MAX_SIZE);
            h = MathHelper.clamp(MathHelper.ceil((float) sizeZ / step), 1, MAX_SIZE);
        }

        NativeImage image = new NativeImage(w, h, false);
        boolean handedOver = false;
        try {
            BlockPos.Mutable pos = new BlockPos.Mutable();

            var world = client.world;
            for (int px = 0; px < w; px++) {
                int wx = x + px * step;
                int northHeight = world.getBottomY() - 1;
                for (int pz = 0; pz < h; pz++) {
                    int wz = z + pz * step;
                    if (!world.getChunkManager().isChunkLoaded(wx >> 4, wz >> 4)) {
                        image.setColor(px, pz, 0);
                        northHeight = world.getBottomY() - 1;
                        continue;
                    }
                    int top = world.getTopY(Heightmap.Type.WORLD_SURFACE, wx, wz) - 1;
                    if (top < world.getBottomY()) {
                        image.setColor(px, pz, 0);
                        northHeight = top;
                        continue;
                    }
                    pos.set(wx, top, wz);
                    BlockState state = world.getBlockState(pos);
                    MapColor color = state.getMapColor(world, pos);
                    int rgb = color.color;
                    if (color == MapColor.WATER_BLUE) {
                        rgb = BiomeColors.getWaterColor(world, pos);
                    } else if (state.isIn(BlockTags.LEAVES)) {
                        if (!state.isOf(Blocks.SPRUCE_LEAVES) && !state.isOf(Blocks.BIRCH_LEAVES)) {
                            rgb = BiomeColors.getFoliageColor(world, pos);
                        }
                    } else if (color == MapColor.PALE_GREEN || state.isOf(Blocks.GRASS) || state.isOf(Blocks.TALL_GRASS)) {
                        rgb = BiomeColors.getGrassColor(world, pos);
                    } else if (color == MapColor.CLEAR) {
                        // Keep the surface silhouette of glass and other colorless blocks.
                        rgb = 0xa0a3aa;
                    }
                    float shade = northHeight < world.getBottomY() || color == MapColor.WATER_BLUE ? 1.0f
                            : MathHelper.clamp(1.0f + 0.18f * (top - northHeight) / step, 0.72f, 1.13f);
                    northHeight = top;
                    int r = Math.min(255, (int) (((rgb >> 16) & 255) * shade));
                    int g = Math.min(255, (int) (((rgb >> 8) & 255) * shade));
                    int b = Math.min(255, (int) ((rgb & 255) * shade));
                    image.setColor(px, pz, 0xff000000 | (b << 16) | (g << 8) | r);
                }
            }

            this.originX = x;
            this.originZ = z;
            this.step = step;
            if (texture != null && (imgW != w || imgH != h)) {
                client.getTextureManager().destroyTexture(ID);
                texture = null;
            }
            imgW = w;
            imgH = h;
            if (texture == null) {
                texture = new NativeImageBackedTexture(image);
                handedOver = true; // 交给贴图管理器托管
                client.getTextureManager().registerTexture(ID, texture);
            } else {
                texture.setImage(image); // 内部会关掉旧图；新图由贴图接管
                handedOver = true;
                texture.upload();
            }
        } finally {
            // chs.81：采样途中断线/切维度抛异常时，NativeImage（最大 4MB 原生内存）原来会泄漏
            if (!handedOver) {
                image.close();
            }
            this.lastBuildMs = System.currentTimeMillis() - started;
        }
        this.lastBuild = System.currentTimeMillis();
    }

    public void close() {
        if (texture != null) {
            MinecraftClient.getInstance().getTextureManager().destroyTexture(ID);
            texture = null;
        }
        imgW = imgH = 0;
    }
}
