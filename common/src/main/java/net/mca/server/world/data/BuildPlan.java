package net.mca.server.world.data;

import net.mca.MCA;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.resource.Resource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 离线脚手架方案的运行时数据（chs.112）。
 *
 * <p>方案由 `02-工具脚本/2-7-建筑审计/plan_scaffolds.py` 生成，
 * 经 `validate_order.py` 验证：严格 ≤6 格、8 栋结构 0 遗漏。
 * 运行时只按 steps 逐格执行：搭脚手架 → 替换结构块 → 补洞 → 逆序拆脚手架。
 * 外部螺旋 + 连接臂先搭好，工人不会把自己砌进死角。
 */
final class BuildPlan {
    enum Kind { SCAFFOLD, STRUCTURE }

    record Step(Kind kind, BlockPos pos) {}

    final List<Step> steps = new ArrayList<>();
    final Set<Long> holes = new HashSet<>();

    private BuildPlan() {}

    /** 读 `data/mca/scaffolds/<type>.json`；没有方案返回 null（house 用反应式逻辑即可）。 */
    static BuildPlan load(ServerWorld world, String type, BlockPos structureBase, BlockPos scaffoldBase) {
        Identifier id = new Identifier("mca", "scaffolds/" + type + ".json");
        Optional<Resource> resource = world.getServer().getResourceManager().getResource(id);
        if (resource.isEmpty()) return null;
        BuildPlan plan = new BuildPlan();
        try (InputStream in = resource.get().getInputStream()) {
            JsonObject root = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray arr = root.getAsJsonArray("steps");
            if (arr == null || arr.isEmpty()) return null;
            for (var element : arr) {
                JsonObject step = element.getAsJsonObject();
                boolean scaffold = "scaffold".equals(step.get("kind").getAsString());
                JsonArray p = step.getAsJsonArray("pos");
                BlockPos base = scaffold ? scaffoldBase : structureBase;
                plan.steps.add(new Step(scaffold ? Kind.SCAFFOLD : Kind.STRUCTURE,
                        base.add(p.get(0).getAsInt(), p.get(1).getAsInt(), p.get(2).getAsInt())));
            }
            JsonArray holeArray = root.getAsJsonArray("holes");
            if (holeArray != null) {
                for (var element : holeArray) {
                    JsonArray p = element.getAsJsonArray();
                    plan.holes.add(structureBase.add(p.get(0).getAsInt(), p.get(1).getAsInt(), p.get(2).getAsInt()).asLong());
                }
            }
            MCA.LOGGER.info("[MCA/Build] 加载施工方案 {}：steps={} holes={}", id, plan.steps.size(), plan.holes.size());
            return plan;
        } catch (Exception e) {
            MCA.LOGGER.warn("[MCA/Build] 读取施工方案 {} 失败：{}", id, e.toString());
            return null;
        }
    }
}
