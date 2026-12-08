package net.mca.client.xaero;

import net.minecraft.client.render.entity.EntityRenderer;
import net.minecraft.entity.Entity;
import net.minecraft.util.Identifier;

/**
 * Xaero 小地图的实体图标变体选择器。
 * <p>
 * Xaero 支持在图标定义 JSON 里用 {@code variantMethod} 指向一个静态方法，
 * 由它给每个实体返回一个变体 ID，从而实现「每个村民显示不同的脸」。
 * <p>
 * 这里用村民 UUID 的哈希稳定地映射到 8 张预生成的脸之一：
 * 同一个村民永远同一张脸，不同村民大概率不同。
 */
public final class MCAVillagerIconVariant {
    private static final int FACE_COUNT = 8;

    private MCAVillagerIconVariant() {
    }

    public static Object getVariant(Identifier id, EntityRenderer<?> renderer, Entity entity) {
        int index = Math.floorMod(entity.getUuid().hashCode(), FACE_COUNT);
        return "face" + index;
    }
}
