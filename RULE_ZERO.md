# 第零规则（Rule Zero）

> **优先级：最高。** 任何功能、任何优化、任何"顺手"的自动逻辑，都不得违反本条；与其它规则冲突时以本条为准。
> 适用版本：chs.83 起（源码 `work/mca-fix`，提交 `chs.83`）。

---

## 规则正文

> **村庄里一切「创建方块 / 获取方块 / 移除方块」的任务，必须由村民亲自动手完成。**
> **系统不得在没有村民参与的情况下凭空放置、破坏、生成或回收任何方块或物品。**

拆成四条可执行的判定：

| # | 条款 | 含义 |
|---|---|---|
| R0-1 | **必须有人** | 每一次方块增删，都要指名"是哪个村民在动手"；没有村民 → **不执行**，等下一轮 |
| R0-2 | **必须在场** | 该村民必须活着、成年、且离目标方块 **≤ 6 格**（`VillageWork.MAX_REACH`） |
| R0-3 | **必须可见** | 村民要挥手（`swingHand`）、方块变化必须是**逐格/分批**推进，不允许一帧整栋凭空出现 |
| R0-4 | **不许代劳** | 材料不够、村民没到、区块没加载 → 工地**保持原样等着**，绝不"系统替他做完" |

**唯一例外**：管理员显式操作（`byAdmin=true`，例如 `/mca-admin placeBuilding`、`/mca-admin pasteLitematic`）。
那是操作者本人代替村民的手工作业，不算"村庄自动任务"。

---

## 代码里的强制点

中心闸门：`net.mca.server.world.data.VillageWork`

```java
VillageWork.place(world, worker, pos, state, byAdmin)   // 唯一的"放方块"入口
VillageWork.remove(world, worker, pos, byAdmin)         // 唯一的"拆方块"入口
VillageWork.canWork(worker, pos, byAdmin)               // 校验：活着/成年/≤6 格/非客户端
```

已接入闸门的地方（chs.83）：

| 行为 | 文件 | 说明 |
|---|---|---|
| 建筑落地（住房 / 农库 / 图书馆 / 教堂 / 铁匠铺 / 医务室…） | `BuildingFiles.placeByVillagers` | 从 `data/mca/structures/<类型>.nbt` 读清单，**逐块**由在场村民放置；每 tick 最多 `blocksPerTickPerVillager`(24) 格；**不再使用 `/place template`** |
| 采料（砍树 / 挖石） | `VillageUpkeep.gatherForBuild` → `VillageWork.remove` | 只采**村界外**的方块；必须走到 3 格内才动手 |
| 补容器（农库/税库缺箱子） | `VillageUpkeep.ensureContainer` | 由村里离得最近的村民（≤8 格）亲手放；没人就等 |
| 新生儿加床 | `VillageUpkeep.addBedForNewborn` | 母亲必须在床边（≤6 格）才放床；否则孩子先跟父母睡 |
| 悬空建筑补地基 | `SaveRepair.repairFloatingBuildings` | 每列必须有 16 格内的村民才填；没人就跳过 |

开关：`Config.enforceRuleZero`（默认 **true**）。关掉只用于调试，正式存档请保持开启。

---

## 怎么判断一段新代码违不违规

写任何会改方块的逻辑前，先问三句：

1. **谁在动手？** 有具体的 `VillagerEntityMCA` 吗？没有 → 不能写。
2. **他在场吗？** 调用点是否已经 `walkTo(...)` 到位，或者至少能用 `VillageWork.canWork` 校验？
3. **是一次还是一批？** 一次最多 `blocksPerTickPerVillager` 格；剩下的留到下一 tick，工地不撤。

反例（**禁止**）：

```java
world.setBlockState(pos, Blocks.CHEST.getDefaultState(), Block.NOTIFY_ALL);   // ❌ 无人动手
world.getServer().getCommandManager().executeWithPrefix(src, "place template mca:house ..."); // ❌ 一把生成
insert(chest, new ItemStack(Items.BREAD, 16));                                 // ❌ 凭空生成物品
```

正例：

```java
VillagerEntityMCA worker = nearestResident(world, village, pos, 8.0);
if (!VillageWork.place(world, worker, pos, Blocks.CHEST.getDefaultState(), false)) {
    return; // 没人/太远：等下一轮，不改世界
}
```

---

## 验收（进游戏 2 分钟）

1. **空村不盖房**：把一个村的人全清掉（`/mca-admin clearLoadedVillagers`），再发布一个建造任务 →
   工地一直不动，日志出现 `[MCA/RuleZero] 拒绝系统自动改方块：…`，**不会凭空冒出房子**；
2. **建筑是逐块出现的**：正常盖房时能看到方块一块块补齐（`blocksPerTickPerVillager` 越小越明显）；
3. **采料只在村外**：村民会走到村界外砍树挖石，村内的树/房子不会被拆；
4. **箱子由人放**：农库盖好后，若村里没人靠近，箱子不会自己出现；有人走过去才出现。

---

## 变更记录

| 版本 | 内容 |
|---|---|
| chs.83 | 立规；新增 `VillageWork` 闸门；建筑改为村民逐块放置；补箱/加床/补地基/采料全部接入闸门 |
