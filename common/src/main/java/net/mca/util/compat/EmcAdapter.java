package net.mca.util.compat;

import net.mca.MCA;
import net.minecraft.item.ItemStack;

import java.lang.reflect.Method;

/**
 * 等价交换（ProjectE）EMC 适配层 —— **全反射软依赖**（chs.82）。
 *
 * <p>为什么要反射：ProjectE 是可选的第三方模组，本模组不能硬依赖它（否则没装的整合包直接崩）。
 * 这套写法与 {@code GunSupport}/{@code GunFireAdapter}（TaCZ 枪械）保持一致：
 * 探测不到就整体降级，村庄经济自动回到"铁锭/金锭物品"模式。
 *
 * <p>探测顺序（1.20.1 ProjectE）：
 * <ol>
 *   <li>{@code moze_intel.projecte.api.PEApi#getEMCProxy()} → {@code IEMCProxy#getValue(ItemStack)} → long</li>
 *   <li>老版本：{@code PEApi#getEmcValue(ItemStack)} → long</li>
 * </ol>
 * 任一条拿到有效的正数即视为可用。
 */
public final class EmcAdapter {
    private static boolean resolved;
    private static boolean available;
    private static Method proxyGetter;
    private static Method proxyValue;
    private static Method directValue;
    private static boolean warned;

    private EmcAdapter() {
    }

    /** ProjectE 是否可用（结果缓存，失败只打一条日志）。 */
    public static boolean available() {
        resolve();
        return available;
    }

    /** 单件物品的 EMC 值；不可用或查不到返回 -1。 */
    public static long value(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return -1;
        }
        resolve();
        if (!available) {
            return -1;
        }
        try {
            if (proxyGetter != null && proxyValue != null) {
                Object proxy = proxyGetter.invoke(null);
                if (proxy != null) {
                    Object result = proxyValue.invoke(proxy, stack);
                    if (result instanceof Long l && l > 0) {
                        return l;
                    }
                    if (result instanceof Number n && n.longValue() > 0) {
                        return n.longValue();
                    }
                }
            }
            if (directValue != null) {
                Object result = directValue.invoke(null, stack);
                if (result instanceof Number n && n.longValue() > 0) {
                    return n.longValue();
                }
            }
        } catch (Throwable t) {
            // 版本差异：静默降级，避免刷屏
            if (!warned) {
                warned = true;
                MCA.LOGGER.warn("[MCA/EMC] 查询 EMC 失败，已降级为物品货币：{}", t.toString());
            }
        }
        return -1;
    }

    private static synchronized void resolve() {
        if (resolved) {
            return;
        }
        resolved = true;
        try {
            Class<?> api = Class.forName("moze_intel.projecte.api.PEApi");
            try {
                proxyGetter = api.getMethod("getEMCProxy");
                Class<?> proxyClass = Class.forName("moze_intel.projecte.api.proxy.IEMCProxy");
                proxyValue = proxyClass.getMethod("getValue", ItemStack.class);
            } catch (NoSuchMethodException ignored) {
                // 老 API：直接静态方法
                try {
                    directValue = api.getMethod("getEmcValue", ItemStack.class);
                } catch (NoSuchMethodException ignoredToo) {
                    // 两条都没有 → 不可用
                }
            }
            available = proxyGetter != null || directValue != null;
            if (available) {
                MCA.LOGGER.info("[MCA/EMC] 已接入等价交换（ProjectE）EMC 经济");
            }
        } catch (Throwable t) {
            available = false;
        }
    }
}
