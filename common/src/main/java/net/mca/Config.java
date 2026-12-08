package net.mca;

import com.google.common.collect.ImmutableMap;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import net.mca.entity.ai.Traits;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class Config extends CommonConfig {
    private static final Config INSTANCE = loadOrCreate();
    private static CommonConfig serverConfig;

    public static Config getInstance() {
        return INSTANCE;
    }

    public static final int VERSION = 1;

    @SuppressWarnings("unused")
    public String README = "https://github.com/Luke100000/minecraft-comes-alive/wiki";

    public int version = 0;

    //mod features
    public boolean overwriteOriginalVillagers = true;
    public List<String> moddedVillagerWhitelist = List.of();
    public boolean overwriteOriginalZombieVillagers = true;
    public boolean overwriteAllZombiesWithZombieVillagers = false;
    public List<String> moddedZombieVillagerWhitelist = List.of();
    public float babyZombieChance = 0.25f;
    public boolean villagerTagsHacks = true;
    public boolean enableInfection = true;
    public boolean allowGrimReaper = true;
    public String villagerChatPrefix = "";
    public boolean canHurtBabies = true;
    public boolean enterVillageNotification = true;
    /**
     * If true, players will receive guide/information books when completing certain MCA advancements.
     */
    public boolean giveAdvancementBooks = true;
    public boolean villagerMarriageNotification = true;
    public boolean villagerBirthNotification = true;
    public boolean innArrivalNotification = true;
    public boolean villagerRestockNotification = true;
    public boolean showNotificationsAsChat = false;
    public int heartsToBeConsideredAsFriend = 40;
    public boolean enableVillagerMailingPlayers = true;
    public boolean enableGenderCheckForPlayers = true;

    public float zombieBiteInfectionChance = 0.05f;
    public float infectionChanceDecreasePerLevel = 0.25f;
    public int infectionTime = 72000;

    //villager behavior
    public float twinBabyChance = 0.05f;
    public int marriageHeartsRequirement = 100;
    public int engagementHeartsRequirement = 50;
    public int bouquetHeartsRequirement = 10;
    public int villagerMaxHealth = 20;
    public boolean allowVillagerTeleporting = false;
    public double villagerMinTeleportationDistance = 128;
    public int villagerPathfindingDistance = 192;
    /** chs.49：每个农民每日收割的作物株数上限（默认 0 = 不限制，成熟作物全部收完；旧配置数值按株解释）。 */
    public int farmerDailyHarvestCap = 0;
    /**
     * chs.81：按人口配额分配村民职业（模型见 VillageJobs）。
     * 关掉会回到旧行为："附近有哪个工作站就当哪个职业"，人数由工作站摆放决定。
     */
    public boolean enableJobQuota = true;
    public int childInitialHearts = 100;
    public int greetHeartsThreshold = 75;
    public int greetAfterDays = 1;
    public float geneticImmigrantChance = 0.2f;
    public float traitChance = 0.25f;
    public float traitInheritChance = 0.5f;
    public boolean bypassTraitRestrictions = false;
    public float nightOwlChance = 0.5f;
    public boolean allowAnyNightOwl = false;
    public int heartsForPardonHit = 30;
    public int pardonPlayerTicks = 1200;
    public boolean guardsTargetMonsters = false;
    public float maleVillagerHeightFactor = 0.9f;
    public float femaleVillagerHeightFactor = 0.85f;
    public float maleVillagerWidthFactor = 1.0f;
    public float femaleVillagerWidthFactor = 0.95f;
    public boolean showNameTags = true;
    public float nameTagDistance = 5.0f;
    public boolean useMCAVoices = true;
    public boolean useVanillaVoices = false;
    public float interactionChanceFatigue = 1.0f;
    public int interactionFatigueCooldown = 4800;
    public int villagerHealthBonusPerLevel = 5;
    public boolean useSquidwardModels = false;
    public boolean enableBoobs = true;
    public int burnedClothingTickLength = 3600;
    public float coloredHairChance = 0.02f;
    public int heartsRequiredToAutoSpawnGravestone = 10;
    public boolean useSmarterDoorAI = false;
    public int procreationCooldown = 72000;

    //tracker
    public boolean trackVillagerPosition = true;
    public int trackVillagerPositionEveryNTicks = 200;

    // —— 村庄发展速度（chs.81）——
    /**
     * 村庄发展总倍率：同时作用在「生育几率 / 孕期 / 童年时长 / 产后冷却 / 建房速度」上。
     * <p>原版节奏下，一个村子从 10 人长到 30 人要现实时间十几个小时（童年 38.4 万 tick ≈ 5.3 小时），
     * 战争玩法永远只能打到"帮派规模"。3.0 时：童年 ≈ 1.8 小时、孕期 ≈ 2.2 分钟、建房 30 秒一栋。
     * <p>1.0 = 原始节奏（想回退就填 1）。
     */
    public float villageGrowthSpeed = 3.0f;
    /**
     * 和平时期的村庄发展倍率（chs.81，默认 1.0 = 原版节奏）。
     * 与 {@code growthOnlyDuringWar} 配合：参战的村子用 {@code villageGrowthSpeed}，其它村用这个。
     */
    public float villagePeaceGrowthSpeed = 1.0f;
    /** 是否只在战争期间加速（默认 true）。改成 false = 所有村庄一直按 {@code villageGrowthSpeed} 加速。 */
    public boolean growthOnlyDuringWar = true;
    /** 一场战争最长持续多少个游戏日，超时自动停火（防止战争状态永久挂着）。 */
    public int warMaxDays = 20;
    /** 摩擦到多少自动宣战（0 = 关闭自动宣战，只能手动 war declare）。 */
    public int warTensionThreshold = 60;
    /** 摩擦结算范围：两村中心距离超过这个格数就不互相累积摩擦。 */
    public int warTensionRange = 512;
    /** 战争期间战士比例的倍数（平时 guardSpawnFraction，战时 × 这个值）。 */
    public float warGuardMultiplier = 2.0f;
    /** 战败判定：伤亡达到开战时人口的多少比例就算战败（会被并入对方村庄）。 */
    public float warDefeatCasualtyRatio = 0.6f;
    /**
     * PvP 规则（chs.82）：
     * <ul>
     *   <li>{@code vanilla}（默认）：不干预，原版怎么打就怎么打；</li>
     *   <li>{@code war_only}：只有**分属交战村庄**的玩家才能互相伤害（单人玩不受影响）；</li>
     *   <li>{@code disabled}：玩家之间完全不能互相伤害。</li>
     * </ul>
     */
    public String warPvpMode = "vanilla";
    /** 是否使用等价交换（ProjectE）的 EMC 作为村庄货币；没装 ProjectE 时自动回退铁锭/金锭。 */
    public boolean useProjectEEmc = true;
    /** 卖盈余时的 EMC 折算系数（0.5 = 半价收，1.0 = 全价）。 */
    public float emcSellFactor = 0.5f;
    /**
     * **第零规则**（chs.83）：村庄里一切"创建方块/获取方块/移除方块"必须由**村民亲手完成**，
     * 系统不得在场无人时凭空增删方块。关掉只为调试，正式存档请保持 true。
     */
    public boolean enforceRuleZero = true;
    /**
     * chs.140：村民是否遵守**和玩家一样的放置限制**：
     * ① 不能在悬空位置放方块（必须满足 {@code BlockState.canPlaceAt}）；
     * ② 不能在视线被挡住的情况下放方块（会被墙/方块挡住）。
     * 关掉可回到"只看距离"的旧行为（调试/回滚用）。
     */
    public boolean playerLikePlacement = true;
    /** 村民每 tick 最多亲手放多少格（结构落地用；越大越快，24 ≈ 1000 格的房子 2 秒放完）。 */
    public int blocksPerTickPerVillager = 24;
    /** chs.107：工地连续多少秒没有任何进展就撤场（释放并行名额；最小 30）。 */
    public int maxBuildIdleSeconds = 300;
    /** chs.107：把建造工“走到哪个站位/放哪一块”的日志打出来（排查用，默认关）。 */
    public boolean logBuildDebug = false;
    /**
     * **村民挖方块走原版破坏逻辑**（chs.100）：true = 有挖掘进度、有掉落物、跑战利品表/方块实体/经验；
     * false = 旧行为（挥手一次方块直接变空气，只给建筑计数，不掉东西）。调试/回滚用，正式存档请保持 true。
     */
    public boolean villagerVanillaBreaking = true;
    /**
     * 村民挖掘速度倍率（chs.100）：1.0 = 和玩家同速（原版公式：
     * {@code 硬度 × (可收获 ? 30 : 100) ÷ 工具速度} tick）。调小 = 挖得快。
     */
    public float villagerMiningSpeed = 4.0f;   // chs.204：1.0 → 4.0，挖掘速度快 4 倍（工地要 3000+ 块，1.0 要挖 14 小时）
    /**
     * 村民建造时把手里的方块举出来（chs.100）：true = 逐块放置时手上显示要被放下的那个方块，
     * 一栋放完自动收手；false = 保持空手（老行为）。
     */
    public boolean villagerHoldsBlockWhenBuilding = true;
    /**
     * 村民用容器时**真的把盖子打开**（chs.101）：true = 发原版 block event，箱子盖掀开 2 秒再合上；
     * false = 老行为（直接改 Box 里的内容，没有任何动画）。
     */
    public boolean villagerOpensContainers = true;
    /** 村民能操作容器的最大距离（格，chs.101）：够不到就只走流程、不开盖。 */
    public double villagerContainerReach = 4.0;
    /**
     * 村民会**自己合成**需要的东西（chs.102）：木板/木棍/箱子/床/剪刀。
     * 关掉就回到"只会拿现成的、造不出床"的旧行为（自建住房会空着没人住）。
     */
    public boolean villagerCraftsItems = true;
    /**
     * 名牌上是否显示「[村名] 名字」的阵营前缀（chs.106）。
     * 关掉就只剩名字；村长标记（「村长：」）不受影响。
     */
    public boolean showFactionNameTag = true;
    /** 人口到「床位 × 这个比例」时停止自然生育（留床位给移民/返乡）。 */
    public float villagePopulateThreshold = 0.95f;
    /** 每村多久来一批移民（tick）。0 = 关闭移民。 */
    public int villageImmigrationEveryTicks = 6000;
    /** 每批移民人数（需要有空床位才会来）。 */
    public int villageImmigrantsPerBatch = 1;
    /** 单村人口硬上限（床位通常先到顶，这条是防跑飞的保险）。 */
    public int villageMaxPopulation = 160;
    /** 住房施工秒数（原 90）。 */
    public int houseBuildSeconds = 30;
    /** 同时施工的工地数（原 4）。 */
    public int maxConcurrentBuilds = 8;
    /** 规划建造单栋木材/石料（原各 32）。 */
    public int buildMaterialsNeeded = 12;

    // —— 村民恋爱与结婚（chs.81）——
    /** 是否开启"日常恋爱"：未婚男女每 10 秒自动涨互相好感，够了就结婚。 */
    public boolean enableVillagerCourtship = true;
    /** 每对未婚男女每分钟涨多少好感（0~100，新配对初始 15）。默认 10 → 约 4.5 分钟到 60。 */
    public int courtshipFavorPerMinute = 10;
    /** 好感达到多少就结婚（默认 60）。 */
    public int courtshipMarryFavor = 60;
    /** 每轮（10 秒）最多撮合几对，防止大村一次性刷屏。 */
    public int courtshipPairsPerRound = 4;

    //AI
    @SuppressWarnings("unused")
    public String _read_this_before_using_villager_ai = "https://github.com/Luke100000/minecraft-comes-alive/wiki/GPT3-based-conversations";
    public boolean enableVillagerChatAI = false;
    public String villagerChatAIEndpoint = "https://api.conczin.net/v1/mca/chat";
    public boolean villagerChatAIUseTools = false;
    public String villagerChatAIToken = "";
    public String villagerChatAIModel = "default";
    public String villagerChatAISystemPrompt = "";
    public boolean villagerChatAIUseLongTermMemory = false;
    public boolean villagerChatAIUseSharedLongTermMemory = false;
    public boolean villagerChatAIIncludeSessionInformation = false;

    //InworldAI
    public String inworldAIToken = "";
    public Map<UUID, String> inworldAIResourceNames = new HashMap<>();

    // TTS
    public boolean enableOnlineTTS = false;
    public String onlineTTSModel = "default";
    public String onlineTTSServer = "https://api-rk.conczin.net/";
    public String player2Url = "http://127.0.0.1:4315/";
    public String elevenlabsPrivateAPIkey = "";
    public String elevenlabsModel = "eleven_turbo_v2_5";
    public List<String> elevenlabsMaleVoices = List.of(
            "ErXwobaYiN019PkySvjV",
            "VR6AewLTigWG4xSOukaG",
            "onwK4e9ZLuTAKqWW03F9",
            "onwK4e9ZLuTAKqWW03F9"
    );
    public List<String> elevenlabsFemaleVoices = List.of(
            "MF3mGyEYCl7XYWbV9V6O",
            "AZnzlk1XvdvUeBnXmlld",
            "pMsXgVXv3BLzUgSXRplE",
            "AZnzlk1XvdvUeBnXmlld"
    );

    //village behavior
    public float guardSpawnFraction = 0.175f;
    public float taxesFactor = 0.5f;
    public int taxSeason = 168000;
    public float marriageChancePerMinute = 0.05f;
    public float adventurerAtInnChancePerMinute = 0.05f;
    public int adventurerStayTime = 48000;
    public float villagerProcreationChancePerMinute = 0.05f;
    public int bountyHunterInterval = 48000;
    public int bountyHunterHearts = -150;
    public boolean innSpawnsAdventurers = true;
    public boolean innSpawnsCultists = true;
    public boolean innSpawnsWanderingTraders = true;
    public float fractionOfVanillaVillages = 0;
    public float fractionOfVanillaZombies = 0;
    public int minimumBuildingsToBeConsideredAVillage = 3;
    public List<String> villagerDimensionBlacklist = List.of();
    public List<String> allowedSpawnReasons = List.of(
            "natural",
            "structure"
    );
    public List<String> villagerInteractionItemBlacklist = List.of(
            "minecraft:bucket"
    );
    public boolean enableAutoScanByDefault = false;

    //skin library
    public String immersiveLibraryUrl = "https://mca.conczin.net";

    //gifts
    public int giftDesaturationQueueLength = 16;
    public float giftDesaturationFactor = 0.5f;
    public double giftDesaturationExponent = 0.85;
    public double giftSatisfactionFactor = 0.33;
    public float giftMoodEffect = 0.5f;
    public float baseGiftMoodEffect = 2;
    public int giftDesaturationReset = 24000;

    //player interactions
    public boolean allowPlayerMarriage = true;
    /** 允许玩家同时与多位村民结婚（人间版新增）。 */
    public boolean allowPlayerPolygamy = true;

    //structure settings
    public int minBuildingSize = 32;
    public int maxBuildingSize = 8192;
    public int maxBuildingRadius = 320;
    public int minPillarHeight = 2;
    public int maxTreeHeight = 8;
    public Map<String, Integer> maxTreeTicks = ImmutableMap.<String, Integer>builder()
            .put("#minecraft:logs", 60)
            .build();
    public List<String> validTreeSources = List.of(
            "minecraft:grass_block",
            "minecraft:dirt"
    );

    //player customization
    public boolean launchIntoDestiny = true;
    public boolean allowDestinyCommandOnce = true;
    public boolean allowDestinyCommandMoreThanOnce = false;
    public boolean allowDestinyTeleportation = true;
    public boolean enablePlayerShaders = true;
    public boolean enableVillagerPlayerModel = true;
    public boolean forceVillagerPlayerModel = false;
    public boolean allowLimitedPlayerEditor = true;
    public boolean allowFullPlayerEditor = false;
    public boolean scaleEyeHeightWithPlayerHeight = true;

    public boolean useModernUSANamesOnly = false;

    public Map<String, Integer> guardsTargetEntities = ImmutableMap.<String, Integer>builder()
            .put("minecraft:creeper", -1)
            .put("minecraft:drowned", 2)
            .put("minecraft:evoker", 3)
            .put("minecraft:husk", 2)
            .put("minecraft:illusioner", 3)
            .put("minecraft:phantom", 0)
            .put("minecraft:pillager", 3)
            .put("minecraft:ravager", 3)
            .put("minecraft:skeleton_horse", -1)
            .put("minecraft:vex", 0)
            .put("minecraft:vindicator", 4)
            .put("minecraft:zoglin", 2)
            .put("minecraft:zombie", 4)
            .put("minecraft:zombie_horse", -1)
            .put("minecraft:zombie_villager", 3)
            .put("minecraft:spider", 0)
            .put("minecraft:cave_spider", 0)
            .put("minecraft:slime", 0)
            .put("#minecraft:undead", 0)
            .put(MCA.MOD_ID + ":female_zombie_villager", 3)
            .put(MCA.MOD_ID + ":male_zombie_villager", 3)
            .build();

    public List<String> villagerPathfindingBlacklist = List.of(
            "#minecraft:climbable",
            "#minecraft:fence_gates",
            "#minecraft:fences",
            "#minecraft:fire",
            "#minecraft:portals",
            "#minecraft:slabs",
            "#minecraft:stairs",
            "#minecraft:trapdoors",
            "#minecraft:walls"
    );

    public List<String> structuresInRumors = List.of(
            "minecraft:igloo",
            "minecraft:pyramid",
            "minecraft:ruined_portal_desert",
            "minecraft:ruined_portal_swamp",
            "minecraft:ruined_portal",
            "minecraft:ruined_portal_mountain",
            "minecraft:mansion",
            "minecraft:monument",
            "minecraft:shipwreck",
            "minecraft:shipwreck_beached",
            "minecraft:village_desert",
            "minecraft:village_taiga",
            "minecraft:village_snowy",
            "minecraft:village_plains",
            "minecraft:village_savanna",
            "minecraft:swamp_hut",
            "minecraft:mineshaft",
            "minecraft:jungle_pyramid",
            "minecraft:pillager_outpost",
            "minecraft:ancient_city"
    );

    public Map<String, String> professionConversionsMap = Map.of();

    public Map<String, String> shaderLocationsMap = Map.of(
            "color_blind", "minecraft:shaders/post/desaturate.json",
            "sirben", "mca:shaders/post/sirben.json"
    );

    public Map<String, String> playerRendererBlacklist = Map.of(
            "morph", "arms",
            "firstpersonmod", "arms",
            "firstperson", "arms",
            "epicfight", "all"
    );

    public Map<String, Float> taxesMap = Map.of(
            "minecraft:emerald", 1.0f
    );

    public static File getConfigFile() {
        return new File("./config/mca.json");
    }

    public void autocomplete() {
        for (Traits.Trait trait : Traits.Trait.values()) {
            enabledTraits.putIfAbsent(trait.id(), true);
        }
    }

    /**
     * 校验配置范围（chs.81）。
     * <p>这些字段在代码里被当作**除数 / 取模的模数 / {@code nextInt} 的上界**使用，
     * 玩家把它们改成 0（"关税季""关掉催情冷却"最自然的写法）会让服务端每 tick 抛
     * {@code ArithmeticException} 或 {@code IllegalArgumentException}，且改回之前每次启动都崩。
     * 在这里统一兜底，比在每个使用点写 Math.max 更不容易漏。
     */
    public void validate() {
        // 除零 / 模零 / nextInt(0)
        taxSeason = Math.max(1, taxSeason);
        bountyHunterInterval = Math.max(10, bountyHunterInterval);
        pardonPlayerTicks = Math.max(1, pardonPlayerTicks);
        giftDesaturationReset = Math.max(1, giftDesaturationReset);
        trackVillagerPositionEveryNTicks = Math.max(1, trackVillagerPositionEveryNTicks);
        interactionFatigueCooldown = Math.max(1, interactionFatigueCooldown);
        marriageHeartsRequirement = Math.max(1, marriageHeartsRequirement);
        engagementHeartsRequirement = Math.max(1, engagementHeartsRequirement);
        bouquetHeartsRequirement = Math.max(0, bouquetHeartsRequirement);
        procreationCooldown = Math.max(1, procreationCooldown);
        infectionTime = Math.max(1, infectionTime);
        burnedClothingTickLength = Math.max(0, burnedClothingTickLength);
        giftDesaturationQueueLength = Math.max(0, giftDesaturationQueueLength);
        farmerDailyHarvestCap = Math.max(0, farmerDailyHarvestCap);
        villagerMaxHealth = Math.max(1, villagerMaxHealth);
        adventurerStayTime = Math.max(0, adventurerStayTime);
        // AgeState.getStageDuration() = villagerMaxAgeTime / 4，< 4 就是除零
        if (villagerMaxAgeTime < 4) {
            villagerMaxAgeTime = 4;
        }
        // 建筑框既有下限也有上限，倒过来了会让所有建筑都判"过大"
        if (maxBuildingSize < minBuildingSize) {
            maxBuildingSize = minBuildingSize;
        }
        maxBuildingRadius = Math.max(minBuildingSize, maxBuildingRadius);
        // 村庄发展速度（chs.81）：这些也会被当除数/上界用，必须夹紧
        villageGrowthSpeed = Math.max(1.0f, Math.min(10.0f, villageGrowthSpeed));
        villagePeaceGrowthSpeed = Math.max(1.0f, Math.min(10.0f, villagePeaceGrowthSpeed));
        warMaxDays = Math.max(1, Math.min(365, warMaxDays));
        warTensionThreshold = Math.max(0, Math.min(100, warTensionThreshold));
        warTensionRange = Math.max(64, Math.min(4096, warTensionRange));
        warGuardMultiplier = Math.max(1.0f, Math.min(4.0f, warGuardMultiplier));
        warDefeatCasualtyRatio = Math.max(0.2f, Math.min(1.0f, warDefeatCasualtyRatio));
        emcSellFactor = Math.max(0.05f, Math.min(1.0f, emcSellFactor));
        blocksPerTickPerVillager = Math.max(1, Math.min(256, blocksPerTickPerVillager));
        maxBuildIdleSeconds = Math.max(30, Math.min(3600, maxBuildIdleSeconds));
        // chs.100：挖掘速度要当除数用（0 或负数会让 tick 数算成无穷/负数）
        villagerMiningSpeed = Math.max(0.1f, Math.min(50.0f, villagerMiningSpeed));
        // chs.101：开箱距离（平方比较前先夹紧，太大会隔着半个村子开箱）
        villagerContainerReach = Math.max(1.0, Math.min(16.0, villagerContainerReach));
        if (warPvpMode == null) {
            warPvpMode = "vanilla";
        }
        warPvpMode = warPvpMode.toLowerCase(java.util.Locale.ROOT);
        if (!warPvpMode.equals("vanilla") && !warPvpMode.equals("war_only") && !warPvpMode.equals("disabled")) {
            warPvpMode = "vanilla";
        }
        villagePopulateThreshold = Math.max(0.3f, Math.min(1.0f, villagePopulateThreshold));
        villageImmigrationEveryTicks = Math.max(0, villageImmigrationEveryTicks);
        villageImmigrantsPerBatch = Math.max(0, Math.min(8, villageImmigrantsPerBatch));
        villageMaxPopulation = Math.max(8, villageMaxPopulation);
        houseBuildSeconds = Math.max(5, Math.min(600, houseBuildSeconds));
        maxConcurrentBuilds = Math.max(1, Math.min(32, maxConcurrentBuilds));
        buildMaterialsNeeded = Math.max(0, Math.min(128, buildMaterialsNeeded));
        courtshipFavorPerMinute = Math.max(0, Math.min(100, courtshipFavorPerMinute));
        courtshipMarryFavor = Math.max(10, Math.min(100, courtshipMarryFavor));
        courtshipPairsPerRound = Math.max(1, Math.min(32, courtshipPairsPerRound));
    }

    /** 成长/孕期等按发展速度换算（四舍五入，至少 1）。 */
    public int growthSpeedRounded() {
        return Math.max(1, Math.round(villageGrowthSpeed));
    }

    public void save() {
        autocomplete();
        validate();

        try (FileWriter writer = new FileWriter(getConfigFile())) {
            version = VERSION;
            Gson gson = new GsonBuilder().setPrettyPrinting().create();
            gson.toJson(this, writer);
        } catch (IOException e) {
            MCA.LOGGER.error(e);
        }
    }

    public static Config loadOrCreate() {
        File file = getConfigFile();
        if (file.exists()) {
            try (FileReader reader = new FileReader(file)) {
                Gson gson = new GsonBuilder().setPrettyPrinting().create();
                Config config = gson.fromJson(reader, Config.class);
                if (config == null) {
                    config = new Config();
                } else {
                    // chs.81：原来 version 不匹配就直接 new Config() —— 等于升级一次就把玩家配置全清空。
                    // Gson 反序列化本身就会补齐缺失字段（新字段拿默认值），所以只要不是 null 就沿用，仅更新 version。
                    config.version = VERSION;
                }
                config.save();
                return config;
            } catch (JsonSyntaxException e) {
                MCA.LOGGER.error("");
                MCA.LOGGER.error("|||||||||||||||||||||||||||||||||||||||||||||||||||||||||");
                MCA.LOGGER.error("Minecraft Comes Alive config (mca.json) failed to launch!");
                MCA.LOGGER.error(e);
                MCA.LOGGER.error("|||||||||||||||||||||||||||||||||||||||||||||||||||||||||");
                MCA.LOGGER.error("");
                // chs.113 修复：坏掉的配置先备份再重建 —— 原来直接 new Config().save() 覆盖，
                // 玩家手写的配置就永久丢了，连出错的那份都找不回来。
                try {
                    java.nio.file.Files.copy(file.toPath(),
                            new File(file.getParentFile(), "mca.json.bak").toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    MCA.LOGGER.warn("mca.json 解析失败，原文件已备份为 mca.json.bak");
                } catch (IOException backupError) {
                    MCA.LOGGER.error("备份 mca.json 失败：{}", backupError.toString());
                }
            } catch (IOException e) {
                MCA.LOGGER.error(e);
            }
        }

        Config config = new Config();
        config.save();
        return config;
    }

    public static void setServerConfig(CommonConfig config) {
        serverConfig = config;
    }

    public static CommonConfig getServerConfig() {
        if (serverConfig == null) {
            return Config.getInstance();
        } else {
            return serverConfig;
        }
    }

    public int getVillagerPathfindingDistance() {
        return Math.max(16, Math.min(256, villagerPathfindingDistance));
    }
}
