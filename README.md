# 凡家物语 · 村庄扩张（半成品）

> ## 🚧 半成品声明
>
> **这是一个进行中的实验项目，不是可用的成品。**
> 村民能盖房子，但盖不快、盖不全，大建筑（教堂）卡在 72%；
> 采集效率低于预期，部分树木村民够不着。
> **可以拿来参考思路、接着改，但请不要期待开箱即用的体验。**
> 具体缺什么，见下面「[现状与已知问题](#现状与已知问题诚实说明)」一节 —— 那里写得很直白。

> **本项目是 [MCA Reborn](https://github.com/Luke100000/minecraft-comes-alive) 的分叉（fork），不是原创作品。**
> 所有基础功能、美术、音效、翻译框架均来自上游项目及其贡献者。
> 本仓库只包含针对「村民自治 / 村庄扩张」方向的功能实验与中文内容，遵循 **GPL-3.0** 开源。

---

## ⚠️ 开源来源与许可（请先读这一段）

| 项 | 内容 |
|---|---|
| **上游项目** | **Minecraft Comes Alive Reborn (MCA)** |
| **上游仓库** | https://github.com/Luke100000/minecraft-comes-alive |
| **上游作者** | Luke100000 及 [全部贡献者](https://github.com/Luke100000/minecraft-comes-alive/graphs/contributors) |
| **上游 CurseForge** | https://www.curseforge.com/minecraft/mc-mods/minecraft-comes-alive-reborn |
| **上游 Discord** | https://discord.com/invite/EjYwZUJbpf |
| **本仓库许可** | **GNU GPL-3.0**（见 [`LICENSE`](LICENSE)），与上游一致 |
| **本仓库性质** | 非官方分叉，**与上游作者无关，未获其背书** |

### 依据 GPL-3.0 你必须知道的事

本项目作为 MCA Reborn 的衍生作品发布，因此：

1. **完整源代码已随本仓库提供**（GPL-3.0 §6）。
2. **你可以自由使用、修改、再分发**，但**再分发时必须同样以 GPL-3.0 开源**，并向接收者提供完整源码（GPL-3.0 §5）。
3. **不得附加任何额外限制**（GPL-3.0 §10）。
4. 本仓库保留了上游的 `LICENSE`、`README-upstream.md`、`changelog.md` 与作者署名，**请勿删除**。

> 上游原始 README 已完整保留在 [`README-upstream.md`](README-upstream.md)，请一并阅读。

---

## 这是什么

MCA Reborn 把原版村民替换成有家庭、婚姻、后代的拟人 NPC。本分叉在此基础上，把重点放在**「村庄自治」**：
让村民自己选址、自己备料、自己盖房，而系统不凭空生成任何方块。

**项目目标**：村庄能靠自己的人口与资源不断扩张 —— 不是玩家一块块摆，而是村民把村子"长"出来。
**当前进度**：单栋小屋能稳定盖完；公共建筑、材料吞吐、大地形适应都还没打通（见「现状与已知问题」）。

### 核心设计：第零规则（Rule Zero）

> 村庄里一切「创建 / 获取 / 移除方块」的任务，**必须由活着的成年村民亲手完成**：
> 距离 ≤ 6 格、逐块、可见。系统不得代劳。
> 唯一例外是 `byAdmin=true` 的管理员命令。

实现见 [`VillageWork.java`](common/src/main/java/net/mca/server/world/data/VillageWork.java)，
设计说明见 [`RULE_ZERO.md`](RULE_ZERO.md)。这条规则是本分叉所有改动的约束前提。

### 已实现的主要功能

| 模块 | 说明 | 主要文件 |
|---|---|---|
| 村民自治总控 | 派工、完工登记、村界重算、缺料播报 | `VillageUpkeep.java` |
| 逐块建造 | 站位选择 → 视线校验 → 触及校验 → 放块 | `VillageBuilder.java` |
| 走位规划 | 真实落脚点 BFS、退路证明、脚手架搭拆 | `BuilderRoute.java` |
| 材料供给 | 按需 FETCH / CRAFT、缺料状态机 | `VillageBuildSupply.java` |
| 外出采集 | 砍树、挖石、剪羊毛、繁殖羊群 | `VillageSupply.java` |
| 合成 | 直接读原版配方表（工作台/熔炉/切石机） | `VillageWorkstations.java` |
| 严格蓝图 | 按数据包结构文件逐块校验配方与材料 | `VillageBlueprint.java` |
| 中文内容 | 汉化、对话包、建筑名 | `common/src/main/resources/` |

### 与上游的差异（高层）

- 新增完整的**村民自建房屋/公共建筑**流程（上游无此功能）
- 新增**材料经济**：逐块扣真实材料，缺料则等待而非凭空生成
- 新增**严格蓝图**：`/mca buildBlueprint <namespace:id> <x y z>`
- 大量中文界面与对话内容
- 详细的建造链路诊断日志（`-Dmca.houseAcceptance=true` 开启）

---

## 📚 文档

| 文档 | 内容 | 谁该看 |
|---|---|---|
| [`docs/架构-村民建造链路.md`](docs/架构-村民建造链路.md) | 一条方块从下单到落地的完整路径、类职责、状态字段 | 想读代码的人 |
| [`docs/踩坑记录.md`](docs/踩坑记录.md) | **5 个看起来能提速、实测会翻车的改法**（带 TPS 数据） | **动手改之前必读** |
| [`docs/已知问题.md`](docs/已知问题.md) | 没做完的部分 + 实测数据 + 候选解法 | 想知道坑在哪的人 |
| [`CONTRIBUTING.md`](CONTRIBUTING.md) | 贡献方式、代码约定、测量方法 | 想提 PR 的人 |

> **如果你是来接手的**：先读 `docs/踩坑记录.md`。
> 那里记录的失败尝试，能帮你省掉几天的重复试错。

---

## 构建

环境要求：**JDK 21**、Gradle Wrapper（已内置，无需单独安装）。

```bash
# 克隆
git clone <本仓库地址>
cd <仓库目录>

# 编译 common 模块（最快，验证改动是否编译通过）
./gradlew :common:compileJava --console=plain

# 构建 Forge 1.20.1 发布包
./gradlew :forge:build --console=plain
# 产物：forge/build/libs/minecraft-comes-alive-<版本>.jar
```

Windows 下把 `./gradlew` 换成 `.\gradlew.bat`。

### 依赖

- Minecraft **1.20.1**
- Forge **47.4.20**（或 Fabric / Quilt，见 `gradle.properties`）
- **Architectury API 9.2.14**（运行时必需）

### ⚠️ 关于 mod id

本分叉**沿用了上游的 mod id `mca`**，这样做的目的是方便与上游源码对照、便于把改动回馈上游。

**因此：不要同时安装上游 MCA Reborn 和本分叉的 jar**，两者会冲突。
如果你想在自己的整合包里与本分叉共存，请先改 `gradle.properties` 的 `mod_id` 并同步迁移资源路径。

---

## 现状与已知问题（诚实说明）

本项目处于**实验阶段**，以下内容是实测结论，不是宣传：

### 已验证可用

- 村民能在无头服务器上自动建房：`house` 结构 600/600 块，多轮稳定
- 逐块扣料、缺料等待、脚手架自搭自拆、完工登记、村界扩张

### 已知未完成 / 效果未证实

| 项 | 状态 |
|---|---|
| `church`（19×35×26，2719 块） | ❌ 卡在 ~1962/2719（72%），缺口集中在屋面 |
| 采集吞吐 | ⚠️ 实测约 10 挖/分钟、12 放/分钟，远低于代码允许的上限 |
| 采集目标够不着 | ⚠️ 已定位：部分树的树干悬空（原木在 y=74、地面在 y=67），垂直差超过 `MAX_REACH=6`，村民走到树下也挖不动 |
| 采集加速改动 | ⚠️ 已实现但**收益未经实测证实** |
| 大村庄 | ⚠️ 村界超过加载范围时，远端村民不会被 tick，等于不干活 |

详细诊断方法与实测数据见 [`docs/`](docs/) 目录（若存在）或提交历史中的说明。

---

## 参与 / 创意融合

这个仓库的主要目的就是**让想法流动起来**。欢迎：

- **把这里的实现搬回上游**：如果某个功能对上游也有价值，最理想的结果是它进入
  [MCA Reborn 主仓库](https://github.com/Luke100000/minecraft-comes-alive) 的 PR，
  这样所有玩家都能受益。请遵守上游的
  [贡献指南](https://github.com/Luke100000/minecraft-comes-alive/wiki/Porting#for-developers)。
- **在这个分叉上继续改**：Fork 本仓库，按 GPL-3.0 开源你的改动即可。
- **只取思路**：设计文档和注释里记录了大量「为什么这样做 / 为什么不能那样做」的实测教训，
  这些经验比代码本身更值得复用。

### 提 PR 前请先读

`VillageBuilder.java` / `VillageSupply.java` 里保留了多条 **「实测教训（已回滚）」** 注释，
记录了若干看起来能提速、实际会导致严重回退的改法（例如去掉站位黏性会让 TPS 从 75 掉到 14）。
**请先读这些注释再动手**，能省掉大量重复试错。

完整版见 [`docs/踩坑记录.md`](docs/踩坑记录.md)。

---

## 鸣谢

**首要感谢上游 MCA Reborn 的作者与全部贡献者**，没有他们的工作就没有这个分叉：

- [Luke100000](https://github.com/Luke100000) 及 MCA Reborn 全体贡献者
- Cleora、WildBamaBoy、SheWolfDeadly、ntzrmtthihu777、ko2fan、Akjosch、Innectic、Sollace、CDAGaming
- 以及 [更多贡献者](common/src/main/resources/assets/mca/api/supporters/contributors.json)

中文内容的翻译工作基于上游的 Crowdin 项目：
https://crowdin.com/project/minecraft-comes-alive-2

---

## 许可

**GNU General Public License v3.0** — 全文见 [`LICENSE`](LICENSE)。

```
This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.
```
