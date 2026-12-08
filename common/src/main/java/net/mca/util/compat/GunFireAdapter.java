package net.mca.util.compat;

import net.mca.MCA;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Vec3d;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Supplier;

/**
 * TaCZ（永恒枪械 / Timeless and Classics Zero）开火适配层。
 *
 * <p>⚠ 全程反射：TaCZ 是可选软依赖，没装 / 版本不符时这里只返回 false（战士退回近战），不崩游戏。
 *
 * <p><b>本版按 TaCZ 开源代码（github.com/MCModderAnchor/TACZ，分支 1.20.1）的真实语义重写</b>：
 * <ul>
 *   <li>{@code IGunOperator.fromLivingEntity(entity)} 就是 {@code (IGunOperator) entity}（mixin 注入），
 *       所以任何 LivingEntity 都能用玩家同款逻辑；</li>
 *   <li>{@code shoot(pitch, yaw)} 内部会自己算相对时间戳（{@code GunTime.nowMillis() - data.baseTimestamp}），
 *       <b>不要</b>自己传时间戳，否则会触发 TaCZ 的 NETWORK_FAIL 窗口检查；</li>
 *   <li>{@code draw()} 会重算 {@code data.drawTimestamp}（并叠加收枪时间），
 *       <b>每把枪只能拔一次</b>——每 tick 都调 draw() 会让 {@code getDrawCoolDown()} 永远不为 0，
 *       shoot() 永远返回 IS_DRAWING（上一版就是这么卡住的）；</li>
 *   <li>弹匣为空时 shoot() 返回 NO_AMMO，需要先把 {@code CurrentAmmoCount} 补上（TaCZ 只认枪 NBT）。</li>
 * </ul>
 *
 * <p>开火成功后子弹、音效、枪口火焰、后坐、弹匣、卡壳全部由 TaCZ 自己处理，我们不再自己造子弹。
 */
public final class GunFireAdapter {
    private GunFireAdapter() {
    }

    private static boolean resolved;
    private static boolean resolveOk;

    /** 成功只打一条日志。 */
    private static boolean reportedSuccess;

    /** 每种失败原因各打一次（避免刷屏，又不会把后续不同原因吞掉）。 */
    private static final Set<String> DIAGNOSED = Collections.synchronizedSet(new HashSet<>());

    /** 已经"拔过枪"的射手 → 拔枪时的枪物品。换枪后需要重新拔。 */
    private static final Map<LivingEntity, ItemStack> DRAWN = new WeakHashMap<>();

    private static Method opFrom;
    private static Method opGetCache;
    private static Method opInitialData;
    private static Method opDraw;
    private static Method opShoot;
    private static Method igunOf;
    private static Method igunAmmoCount;
    private static Method igunSetAmmoCount;
    private static Method commonGunIndex;
    private static Method getGunData;
    private static Method gunDataAmmoAmount;

    /**
     * 开火：成功返回 true（弹药由 TaCZ 的弹匣机制消耗；备弹由这里补进弹匣），失败返回 false（调用方退回近战）。
     */
    public static boolean fire(ServerWorld world, LivingEntity shooter, ItemStack gun, ItemStack ammo, LivingEntity target) {
        if (gun == null || gun.isEmpty() || target == null) {
            return false;
        }
        if (!resolve()) {
            diagnoseOnce("TaCZ 的 IGunOperator 接口没找全");
            return false;
        }
        try {
            Object operator = opFrom.invoke(null, shooter);
            if (operator == null) {
                diagnoseOnce("射手没有实现 IGunOperator（TaCZ 的 LivingEntityMixin 没生效？）");
                return false;
            }
            // 首次使用：initialData() 会重置状态并把 currentGunItem 指向主手物品、刷新配件缓存
            if (opGetCache.invoke(operator) == null) {
                opInitialData.invoke(operator);
            }

            Object gunItem = igunOf.invoke(null, gun);
            if (gunItem == null) {
                diagnoseOnce("主手物品不是 TaCZ 枪（IGun.getIGunOrNull 返回 null）");
                return false;
            }

            // 弹匣空了就用背包备弹补满（TaCZ 只认枪 NBT 里的 CurrentAmmoCount）
            Object inMagazine = igunAmmoCount.invoke(gunItem, gun);
            if (inMagazine instanceof Integer mag && mag <= 0) {
                if (ammo == null || ammo.isEmpty()) {
                    diagnoseOnce("弹匣空且背包没有备弹");
                    return false;
                }
                int magazine = magazineSize(gun);
                igunSetAmmoCount.invoke(gunItem, gun, magazine);
                ammo.decrement(1);
                MCA.LOGGER.info("[MCA/TaCZ] {} 用背包弹药装填 {} 发", shooter.getName().getString(), magazine);
            }

            // 拔枪：每把枪只拔一次（多拔会把 drawTimestamp 一直往后推 → 永远 IS_DRAWING）
            ItemStack drawn = DRAWN.get(shooter);
            if (drawn == null || !ItemStack.areEqual(drawn, gun)) {
                opDraw.invoke(operator, (Supplier<ItemStack>) () -> gun);
                DRAWN.put(shooter, gun.copy());
                return false; // 这一 tick 在拔枪，下一次 tick 再开火
            }

            float[] angles = aimAngles(shooter, target);
            Object result = opShoot.invoke(operator,
                    (Supplier<Float>) () -> angles[0],
                    (Supplier<Float>) () -> angles[1]);
            String name = String.valueOf(result);
            if (name.endsWith("SUCCESS")) {
                if (!reportedSuccess) {
                    reportedSuccess = true;
                    MCA.LOGGER.info("[MCA/TaCZ] 开火适配生效：走 TaCZ 玩家同款开火（draw→shoot）");
                }
                return true;
            }
            if (name.endsWith("IS_DRAWING") || name.endsWith("COOL_DOWN")) {
                return false; // 拔枪中/冷却中：正常现象，不刷日志
            }
            diagnoseOnce("TaCZ shoot() 返回 " + name);
            return false;
        } catch (Throwable t) {
            diagnoseOnce("调用 TaCZ 开火失败：" + describe(t));
            return false;
        }
    }

    /** 瞄目标胸口换算成 pitch/yaw（TaCZ 的 shoot 只吃角度）。 */
    private static float[] aimAngles(LivingEntity shooter, LivingEntity target) {
        Vec3d from = shooter.getEyePos();
        Vec3d to = new Vec3d(target.getX(), target.getBodyY(0.6), target.getZ());
        double dx = to.x - from.x;
        double dy = to.y - from.y;
        double dz = to.z - from.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, horizontal));
        float yaw = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90.0f;
        return new float[]{pitch, yaw};
    }

    /** 枪的弹匣容量（GunData.getAmmoAmount()），取不到按 30。 */
    private static int magazineSize(ItemStack gun) {
        try {
            Object gunId = igunGetGunId(gun);
            Object index = gunId == null ? null : commonIndex(gunId);
            if (index != null) {
                Object gunData = getGunData.invoke(index);
                Object amount = gunDataAmmoAmount.invoke(gunData);
                if (amount instanceof Integer value && value > 0) {
                    return value;
                }
            }
        } catch (Throwable ignored) {
        }
        return 30;
    }

    private static Method igunGetGunIdMethod;

    private static Object igunGetGunId(ItemStack gun) throws Exception {
        if (igunGetGunIdMethod == null) {
            igunGetGunIdMethod = Class.forName("com.tacz.guns.api.item.IGun").getMethod("getGunId", ItemStack.class);
        }
        Object gunItem = igunOf.invoke(null, gun);
        return gunItem == null ? null : igunGetGunIdMethod.invoke(gunItem, gun);
    }

    private static Object commonIndex(Object gunId) throws Exception {
        Object result = commonGunIndex.invoke(null, gunId);
        if (result instanceof java.util.Optional<?> optional) {
            return optional.orElse(null);
        }
        return result;
    }

    private static boolean resolve() {
        if (resolved) {
            return resolveOk;
        }
        resolved = true;
        try {
            Class<?> operator = Class.forName("com.tacz.guns.api.entity.IGunOperator");
            Class<?> igun = Class.forName("com.tacz.guns.api.item.IGun");
            Class<?> timeless = Class.forName("com.tacz.guns.api.TimelessAPI");
            Class<?> gunDataClass = Class.forName("com.tacz.guns.resource.pojo.data.gun.GunData");
            Class<?> commonGunIndexClass = Class.forName("com.tacz.guns.resource.index.CommonGunIndex");

            opFrom = operator.getMethod("fromLivingEntity", LivingEntity.class);
            opGetCache = operator.getMethod("getCacheProperty");
            opInitialData = operator.getMethod("initialData");
            opDraw = operator.getMethod("draw", Supplier.class);
            opShoot = operator.getMethod("shoot", Supplier.class, Supplier.class);

            igunOf = igun.getMethod("getIGunOrNull", ItemStack.class);
            igunAmmoCount = igun.getMethod("getCurrentAmmoCount", ItemStack.class);
            igunSetAmmoCount = igun.getMethod("setCurrentAmmoCount", ItemStack.class, int.class);
            commonGunIndex = timeless.getMethod("getCommonGunIndex", net.minecraft.util.Identifier.class);
            getGunData = commonGunIndexClass.getMethod("getGunData");
            gunDataAmmoAmount = gunDataClass.getMethod("getAmmoAmount");
            resolveOk = true;
            return true;
        } catch (Throwable t) {
            diagnoseOnce("解析 TaCZ 类失败：" + describe(t));
            return false;
        }
    }

    /** 给 /mca-admin gunProbe 用的诊断信息。 */
    public static String probe() {
        StringBuilder sb = new StringBuilder();
        sb.append("TaCZ 适配（玩家同款 draw→shoot）：").append(resolve() ? "已解析" : "不可用").append('\n');
        sb.append("  draw=").append(opDraw == null ? "?" : opDraw.getName())
          .append("  shoot=").append(opShoot == null ? "?" : opShoot.getName())
          .append("  已拔枪的射手=").append(DRAWN.size()).append('\n');
        return sb.toString();
    }

    private static String describe(Throwable t) {
        Throwable cause = t;
        while (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        if (message != null && message.length() > 200) {
            message = message.substring(0, 200) + "…";
        }
        StackTraceElement[] stack = cause.getStackTrace();
        String where = stack.length > 0 ? " @ " + stack[0] : "";
        return cause.getClass().getSimpleName() + ": " + message + where;
    }

    private static void diagnoseOnce(String reason) {
        if (!DIAGNOSED.add(reason)) {
            return;
        }
        MCA.LOGGER.warn("[MCA/TaCZ] 开火适配未生效：{}", reason);
    }

    /** 复位诊断（重新观察失败原因时用）。 */
    public static void resetDiagnosis() {
        DIAGNOSED.clear();
        DRAWN.clear();
    }
}
