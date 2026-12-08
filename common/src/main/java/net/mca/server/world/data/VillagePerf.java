package net.mca.server.world.data;

import net.minecraft.server.world.ServerWorld;

/**
 * chs.207：建造 / 采集链路的耗时统计。
 *
 * <p>每 200 tick 由 {@link VillageUpkeep#tick} 汇总打一行 {@code [MCA/Perf]}，
 * 用来回答"这次优化到底有没有用"——没有这组数字，任何调参都只是猜。
 *
 * <p>只统计纳秒累计与调用次数，不改变任何行为；开销可忽略（每次调用两次 {@code nanoTime}）。
 */
final class VillagePerf {
    private VillagePerf() {
    }

    private static final java.util.Map<String, long[]> STATS = new java.util.concurrent.ConcurrentHashMap<>();

    static long start() {
        return System.nanoTime();
    }

    static void end(String key, long startedAt) {
        long[] slot = STATS.computeIfAbsent(key, k -> new long[2]);
        long nanos = System.nanoTime() - startedAt;
        synchronized (slot) {
            slot[0] += nanos;
            slot[1]++;
        }
    }

    /** 每 200 tick 调一次：打一行汇总并清零。 */
    static void dump(ServerWorld world) {
        if (STATS.isEmpty()) {
            return;
        }
        StringBuilder line = new StringBuilder("[MCA/Perf] t=").append(world.getTime());
        boolean any = false;
        for (java.util.Map.Entry<String, long[]> entry : STATS.entrySet()) {
            long[] slot = entry.getValue();
            long calls;
            long nanos;
            synchronized (slot) {
                calls = slot[1];
                nanos = slot[0];
                slot[0] = 0;
                slot[1] = 0;
            }
            if (calls == 0) {
                continue;
            }
            any = true;
            line.append(' ').append(entry.getKey()).append('=').append(calls).append("次/")
                    .append(nanos / 1000L).append("us");
        }
        if (any) {
            net.mca.MCA.LOGGER.info("{}", line);
        }
    }
}
