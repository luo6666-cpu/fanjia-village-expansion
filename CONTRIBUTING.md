# 参与贡献

> 本项目是 [MCA Reborn](https://github.com/Luke100000/minecraft-comes-alive) 的 GPL-3.0 分叉。
> 提交任何代码前，请先确认你接受 GPL-3.0 的条款（你的贡献也会以 GPL-3.0 发布）。

> **上游原话**（保留自上游 `contributing.md`）：
> Every contribution is welcome, but if you plan on adding something larger
> it's best to join the dev team to coordinate things:
> https://discord.com/invite/EjYwZUJbpf

---

## 三种参与方式

### 1. 把改进搬回上游（最理想）

如果某个功能对上游也有价值，最好的结果是它进入
[MCA Reborn 主仓库](https://github.com/Luke100000/minecraft-comes-alive) 的 PR，
这样所有玩家都能受益，而不是只活在这个分叉里。

请遵守上游的
[贡献指南](https://github.com/Luke100000/minecraft-comes-alive/wiki/Porting#for-developers)。

### 2. 在这个分叉上继续改

Fork → 改 → 提 PR，或直接在自己的 fork 里维护。
按 GPL-3.0 开源你的改动即可。

### 3. 只取思路

`docs/` 里的设计文档和踩坑记录是独立于代码的经验，
欢迎直接拿去用在任何项目里（注明来源更好，但不是强制）。

---

## 提 PR 前请务必先读

### `docs/踩坑记录.md`

里面记录了 5 个**看起来能提速、实测会翻车**的改法。这些不是理论分析，是带 TPS 数字的实测：

| 坑 | 结果 |
|---|---|
| 选站位加候选预算 | 建造工净位移 0.0 格 |
| 站上位放不了就立刻重选 | TPS 75.5 → 14.2 |
| Search 跨 tick 缓存 | 路径按过期地形规划 |
| 从地面往上找树干 | 无改善（树本身悬空） |
| 每 tick 重算材料池 | 每秒 160 次全村扫描 |

代码里对应位置保留了 `chs.207 实测教训（已回滚）` 注释。
**如果你要重试其中某一条，请先在 issue 里说明你的新思路和验证方法。**

---

## 代码约定

### 第零规则不可绕过

任何"改村庄方块"的新代码**必须**走 `VillageWork.place()` / `VillageWork.remove()`。
不要在别处直接 `world.setBlockState()` —— 那会破坏整个设计前提。

### 性能改动必须带测量

不接受"我觉得这样更快"的改动。请附：

1. **TPS**（从 `[MCA/BuildDbg]` 时间戳间隔反推）
2. **建造工净位移**（`[MCA/HouseMotion]` 首末直线距离，0.0 = 卡死）
3. **`atStand` 非 -1 的比例**（长期 -1 = 选不出站位）
4. 前后对比，同一存档、锁定白天（`gamerule doDaylightCycle false`）

测量方法见 `docs/踩坑记录.md` 附录。

### 中文注释

项目里大量注释是中文，记录了"为什么这样做"和"为什么不能那样做"。
**请保留它们**，新代码也建议用中文写 `why`（不是 `what`）。

---

## 构建与测试

```bash
# 编译（最快，验证改动）
./gradlew :common:compileJava --console=plain

# 构建 Forge 包
./gradlew :forge:build --console=plain
```

环境：**JDK 21**、Minecraft 1.20.1、Forge 47.4.20。

### 无头测试服（推荐）

建造功能改动**必须**在无头服验证，单人存档看不出问题（TPS、区块加载、多人争抢都测不到）。

```bash
# 启动（需自己准备 Forge 服务端）
java @user_jvm_args.txt @libraries/net/minecraftforge/forge/1.20.1-47.4.20/win_args.txt nogui

# user_jvm_args.txt 至少包含：
# -Dmca.houseAcceptance=true
```

关键：**锁定白天**，否则测量窗口会滑进夜间，建造直接停摆，数据不可比。

```bash
rcon "gamerule doDaylightCycle false"
rcon "time set 1000"
```

---

## 报告问题

请附：

- 版本（jar 文件名里的 `chs.NNN`）
- `[MCA/BuildDbg]` 里对应工地的几行（`placed=n/m`、`status=`）
- 是否用了蓝图（`/mca buildBlueprint`）
- 村庄规模（居民数、村界尺寸）

有了这四项，大部分问题能直接定位。

---

## 许可

提交贡献即表示你同意以 **GPL-3.0** 发布。
本项目不要求签署 CLA。
