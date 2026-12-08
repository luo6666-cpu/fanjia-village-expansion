package net.mca.server.world.data;

import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;

import java.util.Locale;

/**
 * 枪械识别（不改任何模组依赖，只按物品 ID / 类名判断）。
 *
 * TaCZ（永恒枪械）在 1.20.1 里是「一个枪物品 + 一个弹药物品」：
 *   tacz:modern_kinetic_gun（枪，具体型号在 NBT 里）
 *   tacz:ammo（弹药，口径在 NBT 里）
 * 其它枪械模组通常也是 namespace:xxx_gun / xxx_rifle / xxx_ammo 这类命名，
 * 所以这里用「命名空间 + 关键词 + 类名」三重判断，不写死任何一个模组。
 */
public final class GunSupport {
    private GunSupport() {
    }

    /** 只有这些命名空间的东西才当枪看（可继续往这里加）。 */
    private static final String[] GUN_NAMESPACES = {"tacz", "cgm", "gunscraft", "pointblank", "vicsmodernwarfare"};

    private static final String[] GUN_HINTS = {
            "gun", "rifle", "pistol", "smg", "shotgun", "carbine", "sniper", "launcher", "revolver", "machinegun"
    };

    private static final String[] AMMO_HINTS = {"ammo", "bullet", "cartridge", "magazine", "round"};

    /** 配件/改装件：名字里带这些就不当枪、也不当弹药。 */
    private static final String[] PART_HINTS = {
            "scope", "sight", "grip", "muzzle", "stock", "barrel", "attachment", "mod", "skin", "paint"
    };

    /**
     * 是不是配件（瞄具/枪管/皮肤…）。
     *
     * <p>chs.80 修正：原来用 {@code path.contains("mod")} 做子串判断，结果 TaCZ 的枪物品
     * {@code tacz:modern_kinetic_gun} 里含有 "mod"（现**代**枪的 "modern"）→ 被判成改装件，
     * 战士永远不认这把枪。改成按 {@code _ .} 切词后逐个比对，只有独立的 "mod" 才算配件。
     */
    private static boolean looksLikePart(String path) {
        for (String token : path.split("[_.]")) {
            for (String hint : PART_HINTS) {
                if (token.equals(hint)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean isGun(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        Identifier id = Registries.ITEM.getId(stack.getItem());
        if (!matchesNamespace(id)) {
            return false;
        }
        String path = id.getPath().toLowerCase(Locale.ROOT);
        if (containsAny(path, AMMO_HINTS) || looksLikePart(path)) {
            return false;
        }
        if (containsAny(path, GUN_HINTS)) {
            return true;
        }
        // 兜底：类名里带 Gun（例如 ModernKineticGunItem）
        return stack.getItem().getClass().getSimpleName().toLowerCase(Locale.ROOT).contains("gun");
    }

    public static boolean isAmmo(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        Identifier id = Registries.ITEM.getId(stack.getItem());
        if (!matchesNamespace(id)) {
            return false;
        }
        String path = id.getPath().toLowerCase(Locale.ROOT);
        if (containsAny(path, GUN_HINTS) && !containsAny(path, AMMO_HINTS)) {
            return false;
        }
        return containsAny(path, AMMO_HINTS)
                || stack.getItem().getClass().getSimpleName().toLowerCase(Locale.ROOT).contains("ammo");
    }

    private static boolean matchesNamespace(Identifier id) {
        for (String namespace : GUN_NAMESPACES) {
            if (namespace.equals(id.getNamespace())) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String value, String[] hints) {
        for (String hint : hints) {
            if (value.contains(hint)) {
                return true;
            }
        }
        return false;
    }
}
