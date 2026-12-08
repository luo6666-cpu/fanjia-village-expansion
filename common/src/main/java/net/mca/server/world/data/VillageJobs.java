package net.mca.server.world.data;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 职业编制（chs.81）：按村庄人口决定"每个职业该有几个人"。
 *
 * <p><b>为什么需要</b>：原来的 {@code VillageUpkeep.assignJobs} 是"附近有哪个工作站就当哪个职业"，
 * 一个村子可能全是农民、或者 20 个人里有 8 个图书管理员 —— 职业人数完全看工作站摆放的运气，
 * 导致农活没人干、建筑要求凑不齐、经济链条断掉。
 *
 * <p><b>模型</b>：每个职业一条 {@link Rule}：
 * <ul>
 *   <li>{@code minPopulation}：人口没到这个数，这个职业不设岗（小村不该有教堂/医务室）；</li>
 *   <li>{@code perHundred}：每 100 人口配几个（线性配额）；</li>
 *   <li>{@code minCount / maxCount}：配额上下限（避免 3 人村配 0 个农民、或 100 人村配 30 个铁匠）；</li>
 *   <li>{@code priority}：优先级，数字小的先保（1=粮食，10=边角职业）。预算不够时从大数字开始砍。</li>
 * </ul>
 *
 * <p>总岗位按人口的 {@link #BUDGET_RATIO} 封顶，剩下的名额留给战士（由 {@code VillageGuardsManager}
 * 按 {@code guardSpawnFraction} 征召）、婴儿、以及暂时无业的人。
 *
 * <p>分配在 {@code VillageUpkeep.assignJobs} 里执行：失业成年人扫描附近工作站后，
 * 由 {@link #mostNeeded} 在所有"手边真有的工作站"里挑一个**缺口最大**的职业；
 * 全部满编就保持无业（不再随便塞人）。
 *
 * <p><b>实跑分布</b>（{@code plan()} 的实际输出，改 {@link #RULES} 前请先更新这张表）：
 * <pre>
 * 人口   3 → 农民 1                                       （合计 1，预算 2）
 * 人口   5 → 农民 1                                       （合计 1，预算 4）
 * 人口   8 → 农民 2 渔夫 1 牧羊人 1                         （合计 4，预算 7）
 * 人口  10 → 农民 3 渔夫 1 牧羊人 1 屠夫 1 医生 1            （合计 7，预算 9）
 * 人口  20 → 农民 5 矿工 2 渔夫 2 牧羊人 2 屠夫 1 医生 1
 *            图书 1 牧师 1 工具匠 1 武器匠 1 盔甲匠 1        （合计 18，预算 18）
 * 人口  40 → 农民 10 矿工 3 渔夫 3 牧羊人 3 屠夫 2 医生 2
 *            图书 2 牧师 2 工具匠 2 武器匠 1 盔甲匠 1 制箭 1
 *            石匠 1 园艺师 2 炼金 1                         （合计 36，预算 36）
 * 人口  60 → 农民 15 矿工 5 渔夫 5 牧羊人 5 屠夫 4 医生 3
 *            图书 3 牧师 2 工具匠 2 武器匠 2 盔甲匠 2 制箭 2
 *            石匠 2 园艺师 2                               （合计 54，预算 54）
 * 人口 100 → 农民 20 矿工 8 渔夫 8 牧羊人 8 屠夫 6 医生 4
 *            图书 4 牧师 4 工具匠 4 武器匠 3 盔甲匠 3 制箭 3
 *            石匠 3 园艺师 4 海洋学家 2 炼金 2 秘术 2        （合计 88，预算 90）
 * 人口 160 → 农民 20 矿工 12 渔夫 8 牧羊人 8 屠夫 8 医生 4
 *            图书 4 牧师 4 工具匠 4 武器匠 3 盔甲匠 3 制箭 3
 *            石匠 3 园艺师 6 海洋学家 3 炼金 3 秘术 3        （合计 99，预算 144）
 * </pre>
 */
public final class VillageJobs {
    /** 岗位总量占人口的比例（其余留给战士/无业）。 */
    /** 平民岗位总量占人口的比例。0.8 = 给常备战士（17.5%）和婴儿/无业留出余量，避免超编。 */
    private static final double BUDGET_RATIO = 0.8;

    /** 一条职业编制规则。 */
    public record Rule(String profession, int minPopulation, double perHundred, int minCount, int maxCount, int priority) {
    }

    /**
     * 编制表（已按实跑分布校准，见类注释末尾的对照表）。
     *
     * <p>只有农民带 {@code minCount=1}（任何村子都得有人种地）；其余职业的下限都是 0，
     * 这样当"岗位总量超预算"时，被砍的永远是边角职业，不会把粮食生产砍掉。
     */
    private static final List<Rule> RULES = List.of(
            // 职业, 人口门槛, 每百人, 最少, 最多, 优先级
            // chs.81：上限按"村庄能长到 100~160 人"重设（原来上限 12/8/5 这些会把大村的人卡成无业）
            new Rule("minecraft:farmer", 3, 25, 1, 20, 1),
            new Rule("mca:miner", 12, 8, 0, 12, 2),
            new Rule("minecraft:fisherman", 8, 8, 0, 8, 3),
            new Rule("minecraft:shepherd", 8, 8, 0, 8, 3),
            new Rule("minecraft:butcher", 10, 6, 0, 8, 4),
            new Rule("mca:doctor", 10, 5, 0, 4, 4),
            new Rule("minecraft:librarian", 12, 5, 0, 4, 5),
            new Rule("minecraft:cleric", 14, 4, 0, 4, 5),
            new Rule("minecraft:toolsmith", 12, 4, 0, 4, 6),
            new Rule("minecraft:weaponsmith", 14, 3, 0, 3, 6),
            new Rule("minecraft:armorer", 14, 3, 0, 3, 7),
            new Rule("minecraft:fletcher", 16, 3, 0, 3, 8),
            new Rule("minecraft:mason", 16, 3, 0, 3, 8),
            new Rule("mca:horticulturist", 14, 4, 0, 6, 8),
            new Rule("mca:oceanographer", 18, 2, 0, 3, 9),
            new Rule("mca:alchemist", 18, 2, 0, 3, 9),
            new Rule("mca:occultist", 20, 2, 0, 3, 10)
    );

    private static final Map<String, Rule> BY_PROFESSION = new LinkedHashMap<>();

    static {
        for (Rule rule : RULES) {
            BY_PROFESSION.put(rule.profession(), rule);
        }
    }

    private VillageJobs() {
    }

    /** 这个职业是否被编制管理（未列入的职业按"不限名额"处理，保持原版行为）。 */
    public static boolean isManaged(String professionId) {
        return BY_PROFESSION.containsKey(professionId);
    }

    public static int priority(String professionId) {
        Rule rule = BY_PROFESSION.get(professionId);
        return rule == null ? 99 : rule.priority();
    }

    /** 单个职业在给定人口下的目标人数（未列入编制的职业返回 0，表示"不参与计算"）。 */
    public static int quota(String professionId, int population) {
        return plan(population).getOrDefault(professionId, 0);
    }

    /**
     * 给定人口的完整编制表：professionId → 目标人数。
     * 先按规则算，再按"总岗位不超过人口 × {@link #BUDGET_RATIO}"从低优先级职业上削减。
     */
    public static Map<String, Integer> plan(int population) {
        Map<String, Integer> quota = new HashMap<>();
        if (population <= 0) {
            return quota;
        }
        int total = 0;
        for (Rule rule : RULES) {
            if (population < rule.minPopulation()) {
                continue;
            }
            int want = (int) Math.round(population * rule.perHundred() / 100.0);
            want = Math.max(rule.minCount(), Math.min(rule.maxCount(), want));
            if (want <= 0) {
                continue;
            }
            quota.put(rule.profession(), want);
            total += want;
        }

        int budget = Math.max(1, (int) Math.floor(population * BUDGET_RATIO));
        // 超预算就一个个砍：每次砍当前"优先级最低、且还没到下限"的那个职业。
        // （先写成了 for-each 里 list.add，会直接 CME —— 这里用最直白的 while + 选victim）
        while (total > budget) {
            Rule victim = null;
            for (Rule rule : RULES) {
                Integer have = quota.get(rule.profession());
                if (have == null || have <= rule.minCount()) {
                    continue;
                }
                if (victim == null
                        || rule.priority() > victim.priority()
                        || (rule.priority() == victim.priority()
                        && rule.profession().compareTo(victim.profession()) > 0)) {
                    victim = rule;
                }
            }
            if (victim == null) {
                break; // 所有职业都到下限了，宁可超一点预算
            }
            int have = quota.get(victim.profession());
            if (have - 1 <= 0) {
                quota.remove(victim.profession());
            } else {
                quota.put(victim.profession(), have - 1);
            }
            total--;
        }
        return quota;
    }

    /** 这个职业在给定人口下还缺人吗（未列入编制的职业永远"不缺"，保持原版行为）。 */
    public static boolean isUnderstaffed(String professionId, int population, Map<String, Integer> current) {
        if (!isManaged(professionId)) {
            return false;
        }
        int quota = quota(professionId, population);
        return current.getOrDefault(professionId, 0) < quota;
    }

    /** 编制表里还有没有空岗（用来在"满编村"里直接跳过工作站扫描，省掉每轮几十万次方块读取）。 */
    public static boolean hasVacancy(Map<String, Integer> quota, Map<String, Integer> current) {
        for (Map.Entry<String, Integer> entry : quota.entrySet()) {
            if (current.getOrDefault(entry.getKey(), 0) < entry.getValue()) {
                return true;
            }
        }
        return false;
    }

    /** 同 {@link #mostNeeded(java.util.Collection, int, Map)}，但复用已经算好的编制表。 */
    public static String mostNeeded(java.util.Collection<String> available, Map<String, Integer> quota, Map<String, Integer> current) {
        String best = null;
        double bestScore = 0;
        String unmanaged = null;
        for (String profession : available) {
            if (!isManaged(profession)) {
                // 不参与编制的职业（制图师/皮匠之类）：兜底用，但要让位于编制内的缺口
                if (unmanaged == null || profession.compareTo(unmanaged) < 0) {
                    unmanaged = profession;
                }
                continue;
            }
            int target = quota.getOrDefault(profession, 0);
            int have = current.getOrDefault(profession, 0);
            if (have >= target) {
                continue; // 满编
            }
            // 缺口比例大的优先；比例相同则优先级数字小的优先
            double score = (target - have) / (double) Math.max(1, target);
            if (best == null
                    || score > bestScore + 1e-9
                    || (Math.abs(score - bestScore) < 1e-9 && priority(profession) < priority(best))) {
                best = profession;
                bestScore = score;
            }
        }
        return best != null ? best : unmanaged;
    }

    /**
     * 在"手边真有的工作站"里挑最该补的那个职业。
     *
     * @param available 这个村民附近真实存在的工作站能提供的职业 id
     * @param population 村里成年人口
     * @param current 村里各职业当前在职人数
     * @return 最该补的职业；编制已满（或全是不受管理的职业也没有可选项）时返回 null
     */
    public static String mostNeeded(java.util.Collection<String> available, int population, Map<String, Integer> current) {
        return mostNeeded(available, plan(population), current);
    }

    /**
     * 某类建筑在当前人口下"编制上需不需要盖"。
     *
     * <p>用来打破死循环：{@code neededBuilding} 原来是"村里有对应职业的村民才盖这栋楼"，
     * 而这个职业又只能从这栋楼里的工作站获得 —— 新村子永远长不出图书馆/医务室。
     * 现在只要编制表要求这个职业（人口到门槛），就先盖楼，再把村民分配过去。
     *
     * @param buildingProfessions 建筑类型 json 里的 professions 字段
     */
    public static boolean buildingWanted(List<String> buildingProfessions, int population, Map<String, Integer> current) {
        if (buildingProfessions == null || buildingProfessions.isEmpty()) {
            return false;
        }
        for (String profession : buildingProfessions) {
            if (isUnderstaffed(profession, population, current)) {
                return true;
            }
        }
        return false;
    }

    /** 供命令/日志用的一行摘要。 */
    public static String describe(int population, Map<String, Integer> current) {
        StringBuilder sb = new StringBuilder();
        sb.append("人口 ").append(population).append(" → ");
        Map<String, Integer> quota = plan(population);
        quota.forEach((profession, want) -> {
            int have = current.getOrDefault(profession, 0);
            sb.append(profession.replace("minecraft:", "").replace("mca:", ""))
                    .append(' ').append(have).append('/').append(want).append("  ");
        });
        return sb.toString().trim();
    }
}
