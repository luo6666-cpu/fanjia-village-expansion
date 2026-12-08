package net.mca.client.gui;

import net.mca.MCA;
import net.mca.client.gui.widget.TooltipButtonWidget;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.network.c2s.GetVillageRequest;
import net.mca.network.c2s.HouseListRequest;
import net.mca.network.c2s.OpenVillagerEditorRequest;
import net.mca.network.c2s.HouseRegionRequest;
import net.mca.network.c2s.RenameVillageMessage;
import net.mca.network.c2s.ReportBuildingMessage;
import net.mca.network.c2s.BuildListRequest;
import net.mca.network.c2s.BuildActionMessage;
import net.mca.network.c2s.SaveVillageMessage;
import net.mca.resources.BuildingTypes;
import net.mca.resources.Rank;
import net.mca.resources.data.BuildingType;
import net.mca.resources.data.tasks.Task;
import net.mca.server.world.data.Village;
import net.mca.util.compat.ButtonWidget;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.gui.widget.TexturedButtonWidget;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.registry.Registries;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.util.*;
import java.util.function.Consumer;

public class BlueprintScreen extends ExtendedScreen {
    //gui element Y positions
    private static final int POSITION_TAXES = -60;
    private static final int POSITION_BIRTH = -10;
    private static final int POSITION_MARRIAGE = 40;
    private static final int MAP_TOP = 30;
    private static final int MAP_FOOTER = 9;
    private static final int MAP_PANEL_COLOR = 0xff252629;
    private Village village;
    private int reputation;
    private boolean isVillage;
    private Rank rank;
    private Set<String> completedTasks;
    private String page;
    private ButtonWidget[] buttonTaxes;
    private ButtonWidget[] buttonBirths;
    private ButtonWidget[] buttonMarriage;
    private ButtonWidget buttonPage;
    private int pageNumber = 0;
    private int catalogPage;
    private int catalogDetailsScroll;

    private static final Identifier ICON_TEXTURES = MCA.locate("textures/buildings.png");
    private BuildingType selectedBuilding;
    private UUID selectedVillager;
    private Map<UUID, String> nearbyPlayers = Map.of();

    private int mouseX;
    private int mouseY;

    private Map<Rank, List<Task>> tasks;

    /** 房屋列表（高级 → 住房设置），由 HouseListData 填。 */
    private long[] houseListPositions = new long[0];
    private String[] houseListLabels = new String[0];
    private String[] houseListOwners = new String[0];

    public BlueprintScreen() {
        super(Text.literal("Blueprint"));
    }

    private void saveVillage() {
        NetworkHandler.sendToServer(new SaveVillageMessage(village));
    }

    private void changeTaxes(float d) {
        village.setTaxes(Math.max(0.0f, Math.min(1.0f, village.getTaxes() + d)));
        saveVillage();
    }

    private void changePopulationThreshold(float d) {
        village.setPopulationThreshold(Math.max(0.0f, Math.min(1.0f, village.getPopulationThreshold() + d)));
        saveVillage();
    }

    private void changeMarriageThreshold(float d) {
        village.setMarriageThreshold(Math.max(0.0f, Math.min(1.0f, village.getMarriageThreshold() + d)));
        saveVillage();
    }

    private ButtonWidget[] createValueChanger(int x, int y, int w, int h, Consumer<Boolean> onPress, Text tooltip) {
        ButtonWidget[] buttons = new ButtonWidget[3];

        buttons[1] = addDrawableChild(new ButtonWidget(x - w / 2, y, w / 4, h,
                Text.literal("<<"), b -> onPress.accept(false)));

        buttons[2] = addDrawableChild(new ButtonWidget(x + w / 4, y, w / 4, h,
                Text.literal(">>"), b -> onPress.accept(true)));

        buttons[0] = addDrawableChild(new ButtonWidget(x - w / 4, y, w / 2, h,
                Text.literal(""), b -> {
        },
                tooltip
        ));

        return buttons;
    }

    @Override
    public void init() {
        NetworkHandler.sendToServer(new GetVillageRequest());
        setPage("waiting");
    }

    @Override
    public void removed() {
        mapTexture.close();
        super.removed();
    }

    private boolean isCurrentPlayerMayor() {
        return client != null && client.player != null && village != null
                && village.getMayor().map(id -> id.equals(client.player.getUuid())).orElse(false);
    }

    private void addMayorControls() {
        if (!isCurrentPlayerMayor()) {
            setPage("advanced");
            return;
        }
        int x = width - actionWidth() - 5;
        int y = 30;
        int h = sidebarButtonHeight();
        List<Map.Entry<UUID, String>> residents = village.getResidentNames().entrySet().stream()
                .sorted(Map.Entry.comparingByValue()).toList();
        // chs.81：原来只预留 78px，而翻页条在 mapBottom()-94，最后一行按钮会被压住且点不到。改为 100。
        int visible = Math.max(1, (mapBottom() - y - 100) / (h + 2));
        int pages = Math.max(1, (residents.size() + visible - 1) / visible);
        mayorResidentPage = Math.min(mayorResidentPage, pages - 1);
        int first = mayorResidentPage * visible;
        for (int i = first; i < Math.min(residents.size(), first + visible); i++) {
            var resident = residents.get(i);
            addDrawableChild(new ButtonWidget(x, y, actionWidth(), h,
                    Text.literal(resident.getValue() + " · 职业"), b -> setPage("mayor_job:" + resident.getKey())));
            y += h + 2;
        }
        addDrawableChild(new ButtonWidget(x, mapBottom() - 94, 28, 20, Text.literal("‹"), b -> {
            mayorResidentPage = Math.floorMod(mayorResidentPage - 1, pages); setPage("mayor");
        }));
        addDrawableChild(new ButtonWidget(x + 32, mapBottom() - 94, 32, 20,
                Text.literal((mayorResidentPage + 1) + "/" + pages), b -> { }));
        addDrawableChild(new ButtonWidget(x + 68, mapBottom() - 94, 28, 20, Text.literal("›"), b -> {
            mayorResidentPage = (mayorResidentPage + 1) % pages; setPage("mayor");
        }));
        addDrawableChild(new ButtonWidget(x, mapBottom() - 70, actionWidth(), 20,
                Text.translatable("gui.tasks.building"), b -> setPage("mayor_task")));
        addDrawableChild(new ButtonWidget(x, mapBottom() - 46, actionWidth(), 20,
                Text.literal("建造"), b -> setPage("build_pick")));
        addDrawableChild(new ButtonWidget(x, mapBottom() - 22, actionWidth(), 20,
                Text.translatable("gui.button.back"), b -> setPage("advanced")));
    }

    /** 样式卡左侧的建筑预览图（每个类型一张 64×64 缩略图）。 */
    private void renderBuildPickPreviews(DrawContext context) {
        List<BuildingType> types = java.util.stream.StreamSupport
                .stream(BuildingTypes.getInstance().spliterator(), false)
                .filter(type -> type.visible()).toList();
        int x = width - actionWidth() - 5;
        int y = 38;
        int cardH = 52;
        int rows = Math.max(1, (mapBottom() - 76) / (cardH + 4));
        int pages = Math.max(1, (types.size() + rows - 1) / rows);
        int page0 = Math.min(buildPlanPage, pages - 1);
        int first = page0 * rows;
        for (int i = first; i < Math.min(types.size(), first + rows); i++) {
            String id = types.get(i).name();
            // chs.81：类型名来自服务端数据包，直接拼字符串 new Identifier 在非法字符时会抛
            // InvalidIdentifierException —— 而且是在 render 里抛，等于客户端崩。
            net.minecraft.util.Identifier tex = previewTexture(id);
            context.drawTexture(tex, x + 3, y + 4, 0, 0, cardH - 8, cardH - 8, cardH - 8, cardH - 8);
            y += cardH + 4;
        }
    }

    private static final java.util.Map<String, net.minecraft.util.Identifier> PREVIEW_CACHE = new java.util.HashMap<>();

    /** 建筑预览图（带缓存 + 非法 id 兜底），每帧复用同一个 Identifier。 */
    private static net.minecraft.util.Identifier previewTexture(String id) {
        return PREVIEW_CACHE.computeIfAbsent(id, key -> {
            boolean known = BUILD_SIZES.containsKey(key) || java.util.Set.of("pasture", "infirmary", "fletcher",
                    "armory", "toolsmith", "weaponsmith", "mason", "town_center", "butcher", "library", "church").contains(key);
            String path = known ? "textures/gui/building_preview/" + key + ".png" : "textures/gui/building_preview/building.png";
            net.minecraft.util.Identifier parsed = net.minecraft.util.Identifier.tryParse("mca:" + path);
            return parsed != null ? parsed : new net.minecraft.util.Identifier("mca", "textures/gui/building_preview/building.png");
        });
    }

    /** 样式选择：每种建筑先给一个样式卡（带预览图），点一下进入拖拽选址。 */
    private void addBuildPickControls() {
        if (!isCurrentPlayerMayor()) {
            setPage("advanced");
            return;
        }
        int x = width - actionWidth() - 5;
        int y = 38;
        List<BuildingType> types = java.util.stream.StreamSupport
                .stream(BuildingTypes.getInstance().spliterator(), false)
                .filter(type -> type.visible()).toList();
        int cardH = 52;
        int rows = Math.max(1, (mapBottom() - 76) / (cardH + 4));
        int pages = Math.max(1, (types.size() + rows - 1) / rows);
        buildPlanPage = Math.min(buildPlanPage, pages - 1);
        int first = buildPlanPage * rows;
        for (int i = first; i < Math.min(types.size(), first + rows); i++) {
            BuildingType type = types.get(i);
            String id = type.name();
            addDrawableChild(new ButtonWidget(x, y, actionWidth(), cardH,
                    Text.translatable("buildingType." + id), b -> {
                selectedBuildType = id;
                buildSite = null;
                setPage("mayor");
            }));
            y += cardH + 4;
        }
        addDrawableChild(new ButtonWidget(x, mapBottom() - 46, 38, 20, Text.literal("‹"), b -> {
            buildPlanPage = Math.floorMod(buildPlanPage - 1, pages); setPage("build_pick");
        }));
        addDrawableChild(new ButtonWidget(x + 42, mapBottom() - 46, 38, 20,
                Text.literal((buildPlanPage + 1) + "/" + pages), b -> { }));
        addDrawableChild(new ButtonWidget(x + 84, mapBottom() - 46, 38, 20, Text.literal("›"), b -> {
            buildPlanPage = (buildPlanPage + 1) % pages; setPage("build_pick");
        }));
        addDrawableChild(new ButtonWidget(x, mapBottom() - 22, actionWidth(), 20,
                Text.translatable("gui.button.back"), b -> setPage("mayor")));
    }

    private int buildPlanPage;
    private String pendingBuildType;
    /** 已选好类型、正在村长管理页拖拽轮廓。 */
    private String selectedBuildType;
    /** 轮廓落点（松手后停下，等待「建造 / 取消 / 重新选」）。 */
    private BlockPos buildSite;
    /** 是否正按住左键拖动轮廓。 */
    private boolean draggingBuild;

    /** 各类型的占地（X,Z），与服务器 BuildingFiles 保持一致。 */
    private static final Map<String, int[]> BUILD_SIZES = Map.ofEntries(
            Map.entry("house", new int[]{13, 15}),
            Map.entry("farm_storage", new int[]{19, 16}),
            Map.entry("library", new int[]{26, 38}),
            Map.entry("church", new int[]{19, 26}),
            Map.entry("storage", new int[]{20, 22}),
            Map.entry("butcher", new int[]{10, 6}),
            Map.entry("blacksmith", new int[]{21, 24}));

    private int[] footprintOf(String type) {
        return BUILD_SIZES.getOrDefault(type, new int[]{7, 8});
    }

    private void addMayorJobControls(UUID villagerId) {
        if (!isCurrentPlayerMayor()) {
            setPage("advanced");
            return;
        }
        int x = width - actionWidth() - 5;
        int y = 34;
        int h = sidebarButtonHeight();
        List<net.minecraft.village.VillagerProfession> professions = new ArrayList<>();
        for (net.minecraft.village.VillagerProfession profession : Registries.VILLAGER_PROFESSION) {
            if (profession != net.minecraft.village.VillagerProfession.NITWIT) professions.add(profession);
        }
        int rows = Math.max(1, (mapBottom() - 60) / (h + 2));
        int start = Math.floorMod(mayorJobPage, Math.max(1, (professions.size() + rows - 1) / rows)) * rows;
        for (int i = start; i < Math.min(professions.size(), start + rows); i++) {
            var profession = professions.get(i);
            String id = Registries.VILLAGER_PROFESSION.getId(profession).toString();
            addDrawableChild(new ButtonWidget(x, y, actionWidth(), h,
                    Text.translatable(professionKey(Registries.VILLAGER_PROFESSION.getId(profession).toString())), b -> {
                NetworkHandler.sendToServer(new net.mca.network.c2s.MayorActionMessage(
                        net.mca.network.c2s.MayorActionMessage.Action.ASSIGN_JOB, villagerId.toString(), id));
                NetworkHandler.sendToServer(new GetVillageRequest());
                setPage("mayor");
            }));
            y += h + 2;
        }
        int pages = Math.max(1, (professions.size() + rows - 1) / rows);
        addDrawableChild(new ButtonWidget(x, mapBottom() - 46, 38, 20, Text.literal("‹"), b -> {
            mayorJobPage = Math.floorMod(mayorJobPage - 1, pages);
            setPage("mayor_job:" + villagerId);
        }));
        addDrawableChild(new ButtonWidget(x + 42, mapBottom() - 46, 38, 20,
                Text.literal((mayorJobPage + 1) + "/" + pages), b -> { }));
        addDrawableChild(new ButtonWidget(x + 84, mapBottom() - 46, 38, 20, Text.literal("›"), b -> {
            mayorJobPage = (mayorJobPage + 1) % pages;
            setPage("mayor_job:" + villagerId);
        }));
        addDrawableChild(new ButtonWidget(x, mapBottom() - 22, actionWidth(), 20,
                Text.translatable("gui.button.back"), b -> setPage("mayor")));
    }

    private void addMayorTaskControls() {        if (!isCurrentPlayerMayor()) {
            setPage("advanced");
            return;
        }
        int x = width - actionWidth() - 5;
        int y = 38;
        int h = Math.min(24, sidebarButtonHeight());
        List<BuildingType> types = BuildingTypes.getInstance().iterator().hasNext()
                ? java.util.stream.StreamSupport.stream(BuildingTypes.getInstance().spliterator(), false)
                .filter(type -> type.visible() && !type.name().equals("house")).toList() : List.of();
        int rows = Math.max(1, (mapBottom() - 72) / (h + 2));
        int pages = Math.max(1, (types.size() + rows - 1) / rows);
        mayorBuildingPage = Math.min(mayorBuildingPage, pages - 1);
        int first = mayorBuildingPage * rows;
        for (int i = first; i < Math.min(types.size(), first + rows); i++) {
            BuildingType type = types.get(i);
            String id = type.name();
            addDrawableChild(new ButtonWidget(x, y, actionWidth(), h, Text.translatable("buildingType." + id), b -> {
                NetworkHandler.sendToServer(new net.mca.network.c2s.MayorActionMessage(
                        net.mca.network.c2s.MayorActionMessage.Action.PUBLISH_BUILDING_TASK, "", id));
                NetworkHandler.sendToServer(new GetVillageRequest());
                setPage("mayor_task");
            }));
            y += h + 2;
        }
        addDrawableChild(new ButtonWidget(x, mapBottom() - 46, 38, 20, Text.literal("‹"), b -> {
            mayorBuildingPage = Math.floorMod(mayorBuildingPage - 1, pages); setPage("mayor_task");
        }));
        addDrawableChild(new ButtonWidget(x + 42, mapBottom() - 46, 38, 20,
                Text.literal((mayorBuildingPage + 1) + "/" + pages), b -> { }));
        addDrawableChild(new ButtonWidget(x + 84, mapBottom() - 46, 38, 20, Text.literal("›"), b -> {
            mayorBuildingPage = (mayorBuildingPage + 1) % pages; setPage("mayor_task");
        }));
        addDrawableChild(new ButtonWidget(x, mapBottom() - 22, actionWidth(), 20,
                Text.translatable("gui.button.back"), b -> setPage("mayor")));
    }

    private void addMayorGatherControls() {
        if (!isCurrentPlayerMayor()) {
            setPage("advanced");
            return;
        }
        int x = width - actionWidth() - 5;
        int y = 34;
        int h = sidebarButtonHeight();
        for (var entry : List.of(
                Map.entry("minecraft:wheat", "小麦"), Map.entry("minecraft:carrot", "胡萝卜"),
                Map.entry("minecraft:potato", "马铃薯"), Map.entry("minecraft:coal", "煤炭"),
                Map.entry("minecraft:raw_iron", "粗铁"), Map.entry("minecraft:raw_copper", "粗铜"))) {
            String itemId = entry.getKey();
            addDrawableChild(new ButtonWidget(x, y, actionWidth(), h, Text.literal(entry.getValue()), b -> {
                NetworkHandler.sendToServer(new net.mca.network.c2s.MayorActionMessage(
                        net.mca.network.c2s.MayorActionMessage.Action.PUBLISH_GATHER_TASK, "", itemId));
                setPage("mayor_task");
            }));
            y += h + 2;
        }
        addDrawableChild(new ButtonWidget(x, mapBottom() - 22, actionWidth(), 20,
                Text.translatable("gui.button.back"), b -> setPage("mayor_task")));
    }

    private int mayorJobPage;
    private int mayorBuildingPage;
    private int mayorResidentPage;

    /** chs.180：服务端回传的工地列表。 */
    public void setBuilds(long[] origins, String[] types, int[] placed, int[] total, boolean[] paused, String[] builders,
                          int[] minX, int[] minZ, int[] maxX, int[] maxZ, int[] waitTicks) {
        this.buildOrigins = origins;
        this.buildTypes = types;
        this.buildPlaced = placed;
        this.buildTotal = total;
        this.buildPaused = paused;
        this.buildBuilders = builders;
        this.buildMinX = minX;
        this.buildMinZ = minZ;
        this.buildMaxX = maxX;
        this.buildMaxZ = maxZ;
        this.buildWaitTicks = waitTicks == null ? new int[0] : waitTicks;
        if (selectedSite >= origins.length) selectedSite = -1;
        // chs.195：工地列表刷新后，把"地图页选中的工地"按钮也刷新一遍（否则停工后按钮文字还是"停工"）
        if ("sites".equals(page) || (selectedSite >= 0 && ("map".equals(page) || "advanced".equals(page)))) {
            suppressBuildRequest = true;
            setPage(page);
            suppressBuildRequest = false;
        }
    }

    /** chs.180：工地页 —— 每个工地一行：状态/进度 + 停工开工/删除/移动。 */
    private void addBuildSiteControls() {
        int x = width - actionWidth() - 5;
        int y = 30;
        int h = sidebarButtonHeight();
        int rowHeight = h + 22;
        int visible = Math.max(1, (mapBottom() - y - 100) / rowHeight);
        int pages = Math.max(1, (buildOrigins.length + visible - 1) / visible);
        buildPage = Math.min(buildPage, pages - 1);
        int first = buildPage * visible;
        for (int i = first; i < Math.min(buildOrigins.length, first + visible); i++) {
            long origin = buildOrigins[i];
            boolean paused = i < buildPaused.length && buildPaused[i];
            String type = i < buildTypes.length ? buildTypes[i] : "?";
            int placed = i < buildPlaced.length ? buildPlaced[i] : 0;
            int total = i < buildTotal.length ? buildTotal[i] : 0;
            String builder = i < buildBuilders.length ? buildBuilders[i] : "";
            String label = (paused ? "⏸ " : "▶ ") + type + "  " + placed + "/" + total
                    + (builder.isEmpty() ? "" : "  " + builder);
            addDrawableChild(new ButtonWidget(x, y, actionWidth(), h, Text.literal(label), b -> { }));
            int bw = (actionWidth() - 4) / 3;
            addDrawableChild(new ButtonWidget(x, y + h, bw, 18, Text.literal(paused ? "开工" : "停工"),
                    b -> NetworkHandler.sendToServer(new BuildActionMessage(paused ? 2 : 1, origin, 0L))));
            addDrawableChild(new ButtonWidget(x + bw + 2, y + h, bw, 18, Text.literal("删除"),
                    b -> NetworkHandler.sendToServer(new BuildActionMessage(0, origin, 0L))));
            addDrawableChild(new ButtonWidget(x + (bw + 2) * 2, y + h, bw, 18, Text.literal("移到这里"),
                    b -> {
                        if (client != null && client.player != null) {
                            NetworkHandler.sendToServer(new BuildActionMessage(3, origin,
                                    client.player.getBlockPos().asLong()));
                        }
                    }));
            y += rowHeight;
        }
        addDrawableChild(new ButtonWidget(x, mapBottom() - 94, 28, 20, Text.literal("‹"), b -> {
            buildPage = Math.floorMod(buildPage - 1, pages);
            setPage("sites");
        }));
        addDrawableChild(new ButtonWidget(x + 32, mapBottom() - 94, 32, 20,
                Text.literal((buildPage + 1) + "/" + pages), b -> { }));
        addDrawableChild(new ButtonWidget(x + 68, mapBottom() - 94, 28, 20, Text.literal("›"), b -> {
            buildPage = Math.floorMod(buildPage + 1, pages);
            setPage("sites");
        }));
    }

    private void setPage(String page) {
        if (page.equals("close")) {
            assert client != null;
            close();
            return;
        }

        this.page = page;
        mapPress = dragging = false;
        if ("map".equals(page) || "advanced".equals(page)) {
            NetworkHandler.sendToServer(new HouseListRequest());
        }

        clearChildren();

        // back button
        addDrawableChild(new ButtonWidget(5, 5, 20, 20, Text.translatable("gui.button.backarrow"), b -> setPage("close")));

        //page selection
        int bx = 5;
        int by = MAP_TOP;
        int sidebarHeight = sidebarButtonHeight();
        // housing 页自己占满中间，左侧菜单会压到房屋列表上，所以这一页不放菜单
        if (!page.equals("rename") && !page.equals("empty") && !page.equals("waiting") && !page.equals("housing")) {
            for (String p : new String[]{"map", "rank", "catalog", "villagers", "rules", "sites", "refresh", "advanced"}) {
                ButtonWidget widget = new ButtonWidget(bx, by, menuWidth(), sidebarHeight, Text.translatable("gui.blueprint." + p), b -> setPage(p));
                addDrawableChild(widget);
                if (page.equals(p)) {
                    widget.active = false;
                }
                by += sidebarHeight + 2;
            }
        }

        // chs.187：地图页选中工地时显示操作按钮；进地图页顺便拉一次工地列表
        if ("map".equals(page) || "advanced".equals(page)) {
            if (!suppressBuildRequest) {
                NetworkHandler.sendToServer(new BuildListRequest());
            }
            if (selectedSite >= 0) {
                addSiteActionControls();
            }
        }

        if (page.startsWith("mayor_job:")) {
            try {
                addMayorJobControls(UUID.fromString(page.substring("mayor_job:".length())));
            } catch (IllegalArgumentException e) {
                setPage("mayor");
            }
            return;
        }
        switch (page) {
            case "empty":

                //add building
                bx = width / 2 - 48;
                by = height / 2;
                addDrawableChild(new TooltipButtonWidget(bx - 50, by + 5, 96, 20, "gui.blueprint.addRoom", b -> {
                    NetworkHandler.sendToServer(new ReportBuildingMessage(ReportBuildingMessage.Action.ADD_ROOM));
                    NetworkHandler.sendToServer(new GetVillageRequest());
                    close();
                }));
                addDrawableChild(new TooltipButtonWidget(bx + 50, by + 5, 96, 20, "gui.blueprint.addBuilding", b -> {
                    NetworkHandler.sendToServer(new ReportBuildingMessage(ReportBuildingMessage.Action.ADD));
                    NetworkHandler.sendToServer(new GetVillageRequest());
                    close();
                }));
                break;
            case "refresh":
                NetworkHandler.sendToServer(new ReportBuildingMessage(ReportBuildingMessage.Action.FULL_SCAN));
                NetworkHandler.sendToServer(new GetVillageRequest());
                NetworkHandler.sendToServer(new HouseListRequest());
                assert client != null;
                assert client.player != null;
                client.player.sendMessage(Text.translatable("blueprint.refreshed"), true);
                setPage("map");
                break;
            case "sites":
                // chs.180：工地管理页
                if (!suppressBuildRequest) {
                    NetworkHandler.sendToServer(new BuildListRequest());
                }
                addBuildSiteControls();
                break;
            case "advanced":
                //auto-scan
                bx = width - actionWidth() - 5;
                by = 30;
                MutableText text = Text.translatable("gui.blueprint.autoScan");
                if (village.isAutoScan()) {
                    text.formatted(Formatting.GREEN);
                } else {
                    text.formatted(Formatting.GRAY).formatted(Formatting.STRIKETHROUGH);
                }
                addDrawableChild(new TooltipButtonWidget(bx, by, actionWidth(), sidebarHeight, text, Text.translatable("gui.blueprint.autoScan.tooltip"), b -> {
                    NetworkHandler.sendToServer(new ReportBuildingMessage(ReportBuildingMessage.Action.AUTO_SCAN));
                    NetworkHandler.sendToServer(new GetVillageRequest());
                    village.toggleAutoScan();
                    setPage(page);
                }));
                by += sidebarHeight + 2;

                addDrawableChild(new TooltipButtonWidget(bx, by, actionWidth(), sidebarHeight, "gui.blueprint.addBuilding", b -> {
                    NetworkHandler.sendToServer(new ReportBuildingMessage(ReportBuildingMessage.Action.ADD));
                    NetworkHandler.sendToServer(new GetVillageRequest());
                }));
                by += sidebarHeight + 2;

                addDrawableChild(new TooltipButtonWidget(bx, by, actionWidth(), sidebarHeight, "gui.blueprint.addRoom", b -> {
                    NetworkHandler.sendToServer(new ReportBuildingMessage(ReportBuildingMessage.Action.ADD_ROOM));
                    NetworkHandler.sendToServer(new GetVillageRequest());
                }));
                by += sidebarHeight + 2;
                addDrawableChild(new ButtonWidget(bx, by, actionWidth(), sidebarHeight, Text.translatable("gui.blueprint.removeBuilding"), b -> {
                    NetworkHandler.sendToServer(new ReportBuildingMessage(ReportBuildingMessage.Action.REMOVE));
                    NetworkHandler.sendToServer(new GetVillageRequest());
                }));
                by += sidebarHeight + 2;

                if (isVillage) {
                    addDrawableChild(new ButtonWidget(bx, by, actionWidth(), sidebarHeight, Text.translatable("gui.blueprint.renameVillage"), b -> {
                        setPage("rename");
                    }));
                    by += sidebarHeight + 2;
                }

                addDrawableChild(new ButtonWidget(bx, by, actionWidth(), sidebarHeight, Text.translatable("gui.blueprint.housing"), b -> {
                    NetworkHandler.sendToServer(new HouseListRequest());
                    setPage("housing");
                }));
                by += sidebarHeight + 2;
                if (isCurrentPlayerMayor()) {
                    addDrawableChild(new ButtonWidget(bx, by, actionWidth(), sidebarHeight,
                            Text.literal("村长管理"), b -> setPage("mayor")));
                }
                // chs.72：以前这里漏了 break，会把地图页的按钮也画一遍，导致按钮叠字
                break;
            case "mayor":
                addMayorControls();
                break;
            case "mayor_task":
                addMayorTaskControls();
                break;
            case "mayor_gather":
                addMayorGatherControls();
                break;
            case "build_pick":
                addBuildPickControls();
                break;
            case "housing": {
                bx = width / 2 - 150;
                by = height / 2 - 92;
                int visible = 8;
                int total = houseListPositions.length;
                int first = Math.min(Math.max(housingScroll, 0), Math.max(0, total - visible));
                for (int i = first; i < Math.min(total, first + visible); i++) {
                    final BlockPos target = BlockPos.fromLong(houseListPositions[i]);
                    final String ownerId = i < houseListOwners.length ? houseListOwners[i] : "";
                    addDrawableChild(new ButtonWidget(bx, by, 236, 20, Text.literal(houseListLabels[i]), b ->
                            NetworkHandler.sendToServer(new HouseRegionRequest(target))));
                    // 点「屋主」直接跳到这个村民的编辑器
                    addDrawableChild(new ButtonWidget(bx + 240, by, 60, 20,
                            Text.translatable("gui.blueprint.housing.owner"), b ->
                            NetworkHandler.sendToServer(new OpenVillagerEditorRequest(ownerId)))).active = !ownerId.isEmpty();
                    by += 22;
                }
                if (total > visible) {
                    addDrawableChild(new ButtonWidget(bx, height / 2 + 92, 90, 20, Text.literal("<"), b -> {
                        housingScroll = Math.max(0, housingScroll - 1);
                        setPage("housing");
                    })).active = first > 0;
                    addDrawableChild(new ButtonWidget(bx + 210, height / 2 + 92, 90, 20, Text.literal(">"), b -> {
                        housingScroll = Math.min(Math.max(0, total - visible), housingScroll + 1);
                        setPage("housing");
                    })).active = first < total - visible;
                }
                addDrawableChild(new ButtonWidget(width / 2 - 50, height / 2 + 116, 100, 20,
                        Text.translatable("gui.button.back"), b -> setPage("advanced")));
                break;
            }
            case "rank":
                break;
            case "catalog": {
                List<BuildingType> types = new ArrayList<>();
                for (BuildingType type : BuildingTypes.getInstance()) {
                    if (type.visible()) types.add(type);
                }
                int columns = Math.max(1, (catalogDetailsX() - mapLeft() - 6) / 22);
                int rows = Math.max(0, (height - 55) / 22);
                if (rows == 0) break;
                int capacity = columns * rows;
                int pages = Math.max(1, (types.size() + capacity - 1) / capacity);
                catalogPage = Math.min(catalogPage, pages - 1);
                int first = catalogPage * capacity;
                for (int i = first; i < Math.min(types.size(), first + capacity); i++) {
                    BuildingType type = types.get(i);
                    int slot = i - first;
                    Text label = Text.translatable("buildingType." + type.name());
                    TexturedButtonWidget widget = addDrawableChild(new TexturedButtonWidget(
                            mapLeft() + slot % columns * 22, 32 + slot / columns * 22, 20, 20,
                            type.iconU(), type.iconV() + 20, 20, ICON_TEXTURES, 256, 256, button -> {
                                selectedBuilding = type;
                                catalogDetailsScroll = 0;
                                setPage("catalog");
                            }, label));
                    widget.setTooltip(Tooltip.of(label));
                    widget.active = selectedBuilding != type;
                }
                int footer = height - 25;
                int detailsX = catalogDetailsX();
                if (pages > 1) {
                    addDrawableChild(new ButtonWidget(mapLeft(), footer, 20, 20, Text.literal("<"), b -> {
                        catalogPage--;
                        setPage("catalog");
                    })).active = catalogPage > 0;
                    addDrawableChild(new ButtonWidget(detailsX - 24, footer, 20, 20, Text.literal(">"), b -> {
                        catalogPage++;
                        setPage("catalog");
                    })).active = catalogPage + 1 < pages;
                }
                break;
            }
            case "villagers":
                addDrawableChild(new ButtonWidget(width / 2 - 24 - 20, height / 2 + 54, 20, 20, Text.literal("<"), b -> {
                    if (pageNumber > 0) {
                        pageNumber--;
                    }
                }));
                addDrawableChild(new ButtonWidget(width / 2 + 24, height / 2 + 54, 20, 20, Text.literal(">"), b -> {
                    if (pageNumber < Math.ceil((village.getPopulation() + nearbyPlayers.size()) / 9.0) - 1) {
                        pageNumber++;
                    }
                }));
                buttonPage = addDrawableChild(new ButtonWidget(width / 2 - 24, height / 2 + 54, 48, 20, Text.literal("0/0)"), b -> {
                }));
                break;
            case "rules":
                //taxes
                buttonTaxes = createValueChanger(width / 2, height / 2 + POSITION_TAXES + 10, 80, 20, b -> changeTaxes(b ? 0.125f : -0.125f), Text.translatable("gui.blueprint.tooltip.taxes"));
                toggleButtons(buttonTaxes, false);

                //birth threshold
                buttonBirths = createValueChanger(width / 2, height / 2 + POSITION_BIRTH + 10, 80, 20, b -> changePopulationThreshold(b ? 0.125f : -0.125f), Text.translatable("gui.blueprint.tooltip.births"));
                toggleButtons(buttonBirths, false);

                //marriage threshold
                buttonMarriage = createValueChanger(width / 2, height / 2 + POSITION_MARRIAGE + 10, 80, 20, b -> changeMarriageThreshold(b ? 0.125f : -0.125f), Text.translatable("gui.blueprint.tooltip.marriage"));
                toggleButtons(buttonMarriage, false);
                break;
            case "rename":
                TextFieldWidget field = addDrawableChild(new TextFieldWidget(textRenderer, width / 2 - 65, height / 2 - 16, 130, 20, Text.translatable("gui.blueprint.renameVillage")));
                field.setMaxLength(32);
                field.setText(village.getName());

                addDrawableChild(new ButtonWidget(width / 2 - 66, height / 2 + 8, 64, 20, Text.translatable("gui.blueprint.cancel"), b -> {
                    setPage("map");
                }));
                addDrawableChild(new ButtonWidget(width / 2 + 2, height / 2 + 8, 64, 20, Text.translatable("gui.blueprint.rename"), b -> {
                    NetworkHandler.sendToServer(new RenameVillageMessage(village.getId(), field.getText()));
                    village.setName(field.getText());
                    setPage("map");
                }));
                break;
        }
    }

    private int catalogDetailsX() {
        return mapLeft() + Math.max(48, (width - mapLeft() - 5) * 2 / 5);
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    public void render(DrawContext context, int sizeX, int sizeY, float offset) {
        renderBackground(context);

        this.mouseX = sizeX;
        this.mouseY = sizeY;

        switch (page) {
            case "waiting" ->
                    context.drawCenteredTextWithShadow(textRenderer, Text.translatable("gui.blueprint.waiting"), width / 2, height / 2, 0xffaaaaaa);
                case "empty" ->
                    context.drawCenteredTextWithShadow(textRenderer, Text.translatable("gui.blueprint.empty"), width / 2, height / 2 - 20, 0xffaaaaaa);
            case "map", "advanced" -> {
                context.fill(5, MAP_TOP, 5 + menuWidth(), mapBottom(), MAP_PANEL_COLOR);
                if ("advanced".equals(page)) {
                    context.fill(width - actionWidth() - 5, MAP_TOP, width - 5, mapBottom(), MAP_PANEL_COLOR);
                }
                renderMap(context);
                renderName(context);
            }
            case "mayor", "mayor_task", "mayor_gather", "build_pick" -> {
                context.fill(5, MAP_TOP, 5 + menuWidth(), mapBottom(), MAP_PANEL_COLOR);
                context.fill(width - actionWidth() - 5, MAP_TOP, width - 5, mapBottom(), MAP_PANEL_COLOR);
                renderMap(context);
                drawPanelTitle(context, Text.literal("村长管理 · " + village.getName()));
            }
            case "sites" -> {
                context.fill(5, MAP_TOP, 5 + menuWidth(), mapBottom(), MAP_PANEL_COLOR);
                context.fill(width - actionWidth() - 5, MAP_TOP, width - 5, mapBottom(), MAP_PANEL_COLOR);
                drawPanelTitle(context, Text.literal("工地管理"));
                if (buildOrigins.length == 0) {
                    context.drawCenteredTextWithShadow(textRenderer, Text.literal("当前没有正在施工的工地"),
                            width / 2, height / 2, 0xffaaaaaa);
                }
            }
            case "housing" -> {                if (houseListPositions.length == 0) {
                    context.drawCenteredTextWithShadow(textRenderer, Text.translatable("gui.blueprint.housing.empty"),
                            width / 2, height / 2 - 106, 0xffaaaaaa);
                }
            }
            case "rank" -> {
                renderTasks(context);
                renderStats(context);
            }
            case "catalog" -> renderCatalog(context);
            case "villagers" -> renderVillagers(context);
            case "rules" -> renderRules(context);
        }

        super.render(context, sizeX, sizeY, offset);

        // chs.81：预览图必须在按钮之后画。原来画在 super.render 之前，同位置、同尺寸的
        // 卡片按钮底板会把它整块盖住 —— 等于这个功能从来没显示过。
        if ("build_pick".equals(page)) {
            renderBuildPickPreviews(context);
        }
    }

    private void renderName(DrawContext context) {
        Text name = isVillage ? Text.literal(village.getName()) : Text.translatable("gui.blueprint.settlement");
        drawPanelTitle(context, name);
    }

    private void drawPanelTitle(DrawContext context, Text title) {
        int left = 32;
        int right = width - 5;
        context.fill(left, 5, right, 25, MAP_PANEL_COLOR);
        context.drawCenteredTextWithShadow(textRenderer, textRenderer.trimToWidth(title.getString(), right - left - 8),
                (left + right) / 2, 11, 0xffffffff);
    }

    private void renderStats(DrawContext context) {
        if (rank == null) return;
        int x = width / 2 - 66;
        int y = height / 2 - 50;

        //rank
        Text rankStr = Text.translatable(rank.getTranslationKey());
        int rankColor = rank.ordinal() == 0 ? 0xffff0000 : 0xffffff00;

        int textWidth = width - x - 5;
        drawStat(context, Text.translatable("gui.blueprint.currentRank", rankStr), x, y, textWidth, rankColor);
        drawStat(context, Text.translatable("gui.blueprint.reputation", String.valueOf(reputation)), x, y + 11, textWidth, rank.ordinal() == 0 ? 0xffff0000 : 0xffffffff);
        drawStat(context, Text.translatable("gui.blueprint.buildings", village.getBuildings().size()), x, y + 22, textWidth, 0xffffffff);
        drawStat(context, Text.translatable("gui.blueprint.population", village.getPopulation(), village.getMaxPopulation()), x, y + 33, textWidth, 0xffffffff);
    }

    private void drawStat(DrawContext context, Text label, int x, int y, int available, int color) {
        String full = label.getString();
        String shown = textRenderer.getWidth(full) <= available ? full : textRenderer.trimToWidth(full, Math.max(0, available - textRenderer.getWidth("..."))) + "...";
        context.drawTextWithShadow(textRenderer, shown, x, y, color);
        if (!shown.equals(full) && isMouseWithin(x, y, available, 10)) {
            context.drawTooltip(textRenderer, label, mouseX, mouseY);
        }
    }

    /** 地图拖拽/缩放状态（图1：中间那块要够大，并且能拖着看）。 */
    private double mapScrollX;
    private double mapScrollY;
    /** 住房列表滚动位置（图2：房子多了要能翻）。 */
    private int housingScroll;

    // chs.180：工地列表（蓝图 → 工地页）
    private long[] buildOrigins = new long[0];
    private String[] buildTypes = new String[0];
    private int[] buildPlaced = new int[0];
    private int[] buildTotal = new int[0];
    private boolean[] buildPaused = new boolean[0];
    private String[] buildBuilders = new String[0];
    private int buildPage = 0;
    private boolean suppressBuildRequest = false;
    // chs.187：地图上直接显示施工工地（可点击设置）
    private int[] buildMinX = new int[0], buildMinZ = new int[0], buildMaxX = new int[0], buildMaxZ = new int[0];
    // chs.204：缺料等待 tick 数（0 = 不缺料），用来在地图上标红
    private int[] buildWaitTicks = new int[0];
    private int selectedSite = -1;
    private final java.util.List<int[]> siteRects = new java.util.ArrayList<>();
    /** 地形底图（像世界地图那样能看到地表）。 */
    private final VillageMapTexture mapTexture = new VillageMapTexture();

    private boolean mapPress;
    private long[] buildingMin = new long[0];
    private long[] buildingMax = new long[0];
    private long[] buildingPositions = new long[0];
    private String[] buildingOwnerNames = new String[0];
    private String[][] buildingFamilyNames = new String[0][];
    /** 已创建的房屋区域（来自 HouseListData 的 min/max），地图上始终显示。 */
    private long[] houseMin = new long[0];
    private long[] houseMax = new long[0];
    private int hoveredHouse = -1;
    private int hoveredRegion = -1;
    private String[] buildingTypes = new String[0];
    private String villageName = "";
    /** 玩家自建区域的房主显示名（空串 = 空房）。 */
    private String[] ownerNames = new String[0];
    private double mapPressX;
    private double mapPressY;
    /** 是否正在拖拽地图（地形层拖拽中降采样 + 限流）。 */
    private boolean dragging;
    private boolean isMapPage() {
        return "map".equals(page) || "advanced".equals(page) || "mayor".equals(page);
    }

    private int menuWidth() {
        return Math.min(80, width / 4);
    }

    private int actionWidth() {
        return Math.min(96, width / 3);
    }

    private int mapLeft() {
        return menuWidth() + 11;
    }

    private int mapRight() {
        boolean sidePanel = "advanced".equals(page) || "mayor".equals(page)
                || "mayor_task".equals(page) || "mayor_gather".equals(page) || "build_pick".equals(page);
        return sidePanel ? width - actionWidth() - 11 : width - 5;
    }

    private int mapBottom() {
        return height - MAP_FOOTER;
    }

    private int sidebarButtonHeight() {
        return Math.min(20, Math.max(1, (mapBottom() - MAP_TOP - 12) / 7));
    }

    private boolean isOverMap(double x, double y) {
        return x >= mapLeft() && x < mapRight() && y >= MAP_TOP && y < mapBottom();
    }

    private int scannedHouseAt(double mouseX, double mouseY) {
        if (village == null || !village.isAutoScan()) return -1;
        int vpLeft = mapLeft(), vpRight = mapRight();
        int vpTop = MAP_TOP, vpBottom = mapBottom();
        int vpW = vpRight - vpLeft, vpH = vpBottom - vpTop;
        if (vpW <= 0 || vpH <= 0) return -1;
        float scale = Math.max(0.15f, Math.min(3.0f, Math.min((float) vpW / (village.getBox().getBlockCountX() + 6),
                (float) vpH / (village.getBox().getBlockCountZ() + 6))));
        double centerX = village.getCenter().getX(), centerZ = village.getCenter().getZ();
        double originX = vpLeft + vpW / 2.0 + mapScrollX;
        double originY = vpTop + vpH / 2.0 + mapScrollY;
        double worldX = centerX + (mouseX - originX) / scale;
        double worldZ = centerZ + (mouseY - originY) / scale;
        for (int i = 0; i < Math.min(buildingMin.length, buildingMax.length); i++) {
            BlockPos min = BlockPos.fromLong(buildingMin[i]);
            BlockPos max = BlockPos.fromLong(buildingMax[i]);
            if (worldX >= min.getX() && worldX <= max.getX() + 1.0
                    && worldZ >= min.getZ() && worldZ <= max.getZ() + 1.0) return i;
        }
        return -1;
    }

    /** 鼠标位置对应的世界坐标（用于规划建造选点）。 */
    private BlockPos worldPosAt(double mouseX, double mouseY) {
        if (village == null) return null;
        int vpLeft = mapLeft(), vpRight = mapRight();
        int vpTop = MAP_TOP, vpBottom = mapBottom();
        int vpW = vpRight - vpLeft, vpH = vpBottom - vpTop;
        if (vpW <= 0 || vpH <= 0) return null;
        float scale = Math.max(0.15f, Math.min(3.0f, Math.min((float) vpW / (village.getBox().getBlockCountX() + 6),
                (float) vpH / (village.getBox().getBlockCountZ() + 6))));
        double originX = vpLeft + vpW / 2.0 + mapScrollX;
        double originY = vpTop + vpH / 2.0 + mapScrollY;
        double worldX = village.getCenter().getX() + (mouseX - originX) / scale;
        double worldZ = village.getCenter().getZ() + (mouseY - originY) / scale;
        return new BlockPos((int) Math.floor(worldX), village.getCenter().getY(), (int) Math.floor(worldZ));
    }

    /** 正在拖拽/已落点的建筑轮廓：与地形同一套像素坐标绘制，重叠时边框变红。 */
    private void renderBuildOutline(DrawContext context, float sc, double originX, double originY,
                                    double centerX, double centerZ) {
        if (selectedBuildType == null || buildSite == null) return;
        int[] size = footprintOf(selectedBuildType);
        boolean overlap = overlapsExisting(buildSite, size[0], size[1]);
        if (mapTexture.getImageWidth() <= 0) return;
        int step = Math.max(1, mapTexture.getStep());
        double ox = mapTexture.getOriginX();
        double oz = mapTexture.getOriginZ();
        MatrixStack matrices = context.getMatrices();
        matrices.push();
        matrices.translate(originX + (ox - centerX) * sc, originY + (oz - centerZ) * sc, 0);
        float px = step * sc;
        matrices.scale(px, px, 1.0f);
        BlockPos max = buildSite.add(size[0] - 1, 0, size[1] - 1);
        drawWorldRect(context, buildSite, max, ox, oz, step,
                overlap ? 0x55cc3333 : 0x5533cc66,
                overlap ? 0xffe04a4a : 0xff63e08a);
        matrices.pop();
    }

    private boolean overlapsExisting(BlockPos origin, int sx, int sz) {
        int x0 = origin.getX(), z0 = origin.getZ(), x1 = x0 + sx - 1, z1 = z0 + sz - 1;
        for (int i = 0; i < Math.min(buildingMin.length, buildingMax.length); i++) {
            BlockPos a = BlockPos.fromLong(buildingMin[i]);
            BlockPos b = BlockPos.fromLong(buildingMax[i]);
            if (x0 <= b.getX() && a.getX() <= x1 && z0 <= b.getZ() && a.getZ() <= z1) return true;
        }
        for (int i = 0; i < Math.min(houseMin.length, houseMax.length); i++) {
            BlockPos a = BlockPos.fromLong(houseMin[i]);
            BlockPos b = BlockPos.fromLong(houseMax[i]);
            if (x0 <= b.getX() && a.getX() <= x1 && z0 <= b.getZ() && a.getZ() <= z1) return true;
        }
        return false;
    }

    /** 「建造 / 取消 / 重新选」三个按钮（画在地图底部中央，手动命中）。 */
    private void renderBuildConfirm(DrawContext context) {
        if (selectedBuildType == null || buildSite == null || !"mayor".equals(page)) return;
        int cx = (mapLeft() + mapRight()) / 2;
        int y = mapBottom() - 34;
        boolean overlap = overlapsExisting(buildSite, footprintOf(selectedBuildType)[0], footprintOf(selectedBuildType)[1]);
        int w = 64, gap = 6;
        int total = w * 3 + gap * 2;
        int x = cx - total / 2;
        drawOverlayButton(context, x, y, w, 20, "建造", !overlap);
        drawOverlayButton(context, x + w + gap, y, w, 20, "取消", true);
        drawOverlayButton(context, x + (w + gap) * 2, y, w, 20, "重新选", true);
        if (overlap) {
            context.drawCenteredTextWithShadow(textRenderer, Text.literal("与已有建筑重叠，不能建造"),
                    cx, y - 12, 0xffe04a4a);
        }
    }

    private void drawOverlayButton(DrawContext context, int x, int y, int w, int h, String label, boolean enabled) {
        context.fill(x, y, x + w, y + h, enabled ? 0xff4a4a55 : 0xff33333a);
        context.drawBorder(x, y, w, h, enabled ? 0xff9a9aa8 : 0xff55555c);
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(label), x + w / 2, y + 6,
                enabled ? 0xffffff : 0x888888);
    }

    private int buildConfirmHit() {
        if (selectedBuildType == null || buildSite == null || !"mayor".equals(page)) return 0;
        int cx = (mapLeft() + mapRight()) / 2;
        int y = mapBottom() - 34;
        int w = 64, gap = 6;
        int x = cx - (w * 3 + gap * 2) / 2;
        if (isMouseWithin(x, y, w, 20)) return 1;
        if (isMouseWithin(x + w + gap, y, w, 20)) return 2;
        if (isMouseWithin(x + (w + gap) * 2, y, w, 20)) return 3;
        return 0;
    }

    private int overlapHintColor() {
        if (buildSite == null) return 0xffee88;
        int[] size = footprintOf(selectedBuildType);
        return overlapsExisting(buildSite, size[0], size[1]) ? 0xffe04a4a : 0xffee88;
    }

    private int createdRegionAt(double mouseX, double mouseY) {        if (village == null || houseMin.length == 0) return -1;
        int vpLeft = mapLeft(), vpRight = mapRight();
        int vpTop = MAP_TOP, vpBottom = mapBottom();
        int vpW = vpRight - vpLeft, vpH = vpBottom - vpTop;
        if (vpW <= 0 || vpH <= 0) return -1;
        float scale = Math.max(0.15f, Math.min(3.0f, Math.min((float) vpW / (village.getBox().getBlockCountX() + 6),
                (float) vpH / (village.getBox().getBlockCountZ() + 6))));
        double originX = vpLeft + vpW / 2.0 + mapScrollX;
        double originY = vpTop + vpH / 2.0 + mapScrollY;
        double worldX = village.getCenter().getX() + (mouseX - originX) / scale;
        double worldZ = village.getCenter().getZ() + (mouseY - originY) / scale;
        for (int i = 0; i < Math.min(houseMin.length, houseMax.length); i++) {
            BlockPos min = BlockPos.fromLong(houseMin[i]);
            BlockPos max = BlockPos.fromLong(houseMax[i]);
            if (worldX >= min.getX() && worldX <= max.getX() + 1.0
                    && worldZ >= min.getZ() && worldZ <= max.getZ() + 1.0) return i;
        }
        return -1;
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (draggingBuild) {
            buildSite = worldPosAt(mouseX, mouseY);
            return true;
        }
        if (button == 0 && mapPress && isMapPage()) {
            mapScrollX += deltaX;
            mapScrollY += deltaY;
            if (Math.abs(mouseX - mapPressX) + Math.abs(mouseY - mapPressY) > 4) dragging = true;
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double verticalAmount) {
        if ("catalog".equals(page) && mouseX >= catalogDetailsX() && mouseY >= 30 && mouseY < height - 25) {
            catalogDetailsScroll = Math.max(0, catalogDetailsScroll - (int) Math.signum(verticalAmount) * 3);
            return true;
        }
        if ("housing".equals(page)) {
            housingScroll = Math.max(0, housingScroll - (int) Math.signum(verticalAmount));
            setPage("housing");
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, verticalAmount);
    }

    /**
     * chs.187（用户要求）：把"正在施工的工地"直接画在蓝图中间的地图上，
     * 橙色 = 施工中、红色 = 已停工，点击即可选中并设置。
     */
    private void renderConstructionSites(DrawContext context, float sc, double originX, double originY,
                                         double centerX, double centerZ) {
        siteRects.clear();
        for (int i = 0; i < buildOrigins.length; i++) {
            if (i >= buildMinX.length || i >= buildMaxX.length) break;
            int x1 = (int) Math.round(originX + (buildMinX[i] - centerX) * sc);
            int z1 = (int) Math.round(originY + (buildMinZ[i] - centerZ) * sc);
            int x2 = (int) Math.round(originX + (buildMaxX[i] + 1 - centerX) * sc);
            int z2 = (int) Math.round(originY + (buildMaxZ[i] + 1 - centerZ) * sc);
            if (x2 - x1 < 2) x2 = x1 + 2;
            if (z2 - z1 < 2) z2 = z1 + 2;
            siteRects.add(new int[]{x1, z1, x2, z2});
            boolean paused = i < buildPaused.length && buildPaused[i];
            int wait = i < buildWaitTicks.length ? buildWaitTicks[i] : 0;
            int fill;
            int border;
            if (i == selectedSite) {
                fill = 0xCCFFAA00;
                border = 0xFFFFFFFF;
            } else if (paused) {
                fill = 0x66FF5555;
                border = 0xFFFFDD88;
            } else if (wait >= 6000) {
                fill = 0x88FF2222;
                border = 0xFFFF4444;
            } else if (wait >= 1200) {
                fill = 0x66FF8800;
                border = 0xFFFFAA00;
            } else {
                fill = 0x66FFAA00;
                border = 0xFFFFDD88;
            }
            context.fill(x1, z1, x2, z2, fill);
            context.drawBorder(x1, z1, Math.max(1, x2 - x1), Math.max(1, z2 - z1), border);
            if (i == selectedSite) {
                String label = (i < buildTypes.length ? buildTypes[i] : "?") + " "
                        + (i < buildPlaced.length ? buildPlaced[i] : 0) + "/"
                        + (i < buildTotal.length ? buildTotal[i] : 0)
                        + (wait >= 1200 ? " 缺料" + (wait / 20) + "s" : "");
                context.drawCenteredTextWithShadow(textRenderer, Text.literal(label), (x1 + x2) / 2, z1 - 10, 0xFFFFFFFF);
            }
        }
    }

    /** chs.187：选中工地后，地图左下角出现操作按钮。 */
    private void addSiteActionControls() {
        if (selectedSite < 0 || selectedSite >= buildOrigins.length) return;
        long origin = buildOrigins[selectedSite];
        boolean paused = selectedSite < buildPaused.length && buildPaused[selectedSite];
        String type = selectedSite < buildTypes.length ? buildTypes[selectedSite] : "?";
        int x = mapLeft() + 8;
        int y = mapBottom() - 100;
        int w = 110;
        int h = 20;
        addDrawableChild(new ButtonWidget(x, y, w, h, Text.literal((paused ? "开工" : "停工") + "：" + type),
                b -> NetworkHandler.sendToServer(new BuildActionMessage(paused ? 2 : 1, origin, 0L))));
        addDrawableChild(new ButtonWidget(x, y + h + 2, w, h, Text.literal("删除这个工地"),
                b -> NetworkHandler.sendToServer(new BuildActionMessage(0, origin, 0L))));
        addDrawableChild(new ButtonWidget(x, y + (h + 2) * 2, w, h, Text.literal("移动到这里"),
                b -> {
                    if (client != null && client.player != null) {
                        NetworkHandler.sendToServer(new BuildActionMessage(3, origin,
                                client.player.getBlockPos().asLong()));
                    }
                }));
        addDrawableChild(new ButtonWidget(x + w + 4, y, 60, h, Text.literal("取消选择"), b -> {
            selectedSite = -1;
            setPage(page);
        }));
    }

    private void renderMap(DrawContext context) {
        int vpLeft = mapLeft();
        int vpTop = MAP_TOP;
        int vpRight = mapRight();
        int vpBottom = mapBottom();
        int vpW = vpRight - vpLeft;
        int vpH = vpBottom - vpTop;
        if (vpW <= 0 || vpH <= 0) return;

        int sizeX = Math.max(village.getBox().getBlockCountX(), 1);
        int sizeZ = Math.max(village.getBox().getBlockCountZ(), 1);
        // 村庄小就放大（最多 3 像素/格），村庄大就缩小到能装下
        float sc = Math.min(3.0f, Math.min((float) vpW / (sizeX + 6), (float) vpH / (sizeZ + 6)));
        sc = Math.max(sc, 0.15f);

        double centerX = village.getCenter().getX();
        double centerZ = village.getCenter().getZ();

        double originX = vpLeft + vpW / 2.0 + mapScrollX;
        double originY = vpTop + vpH / 2.0 + mapScrollY;

        context.fill(vpLeft, vpTop, vpRight, vpBottom, 0xFF101018);

        // ---- 地形层（最底）：可视区对应的方块范围，交给 VillageMapTexture 采样 ----
        int viewX = (int) Math.floor(centerX - (originX - vpLeft) / sc);
        int viewZ = (int) Math.floor(centerZ - (originY - vpTop) / sc);
        mapTexture.ensure(MinecraftClient.getInstance(), viewX, viewZ,
                (int) Math.ceil(vpW / sc) + 1, (int) Math.ceil(vpH / sc) + 1, dragging);

        context.enableScissor(vpLeft, vpTop, vpRight, vpBottom);
        try {
            renderTerrainLayer(context, sc, originX, originY, centerX, centerZ);
            // 两个图层都画：玩家自建区域（蓝）+ 自动扫描建筑（绿/公共建筑橙），与地形同一套像素坐标
            renderBuildingFrameLayers(context, sc, originX, originY, centerX, centerZ);
            renderBuildOutline(context, sc, originX, originY, centerX, centerZ);
            renderConstructionSites(context, sc, originX, originY, centerX, centerZ);
        } finally {
            context.disableScissor();
        }
        context.drawBorder(vpLeft, vpTop, vpW, vpH, 0xff8d8d8d);
        renderBuildConfirm(context);
        if (selectedBuildType != null) {
            String hint = !"mayor".equals(page) ? "回到村长管理页拖动选址"
                    : buildSite == null ? "按住左键拖动轮廓，松手落点"
                    : "确认位置后点「建造」";
            context.drawCenteredTextWithShadow(textRenderer,
                    Text.literal(Text.translatable("buildingType." + selectedBuildType).getString() + " · " + hint),
                    vpLeft + vpW / 2, vpTop + 6, overlapHintColor());
        }
        hoveredHouse = -1;
        hoveredRegion = -1;
        if (selectedBuildType == null && isOverMap(mouseX, mouseY)) {
            hoveredHouse = scannedHouseAt(mouseX, mouseY);
            if (hoveredHouse < 0) {
                hoveredRegion = createdRegionAt(mouseX, mouseY);
            }
        }
        if (hoveredHouse >= 0) {
            List<Text> tooltip = new ArrayList<>();
            String type = typeAt(hoveredHouse);
            if (!type.isEmpty() && !"house".equals(type)) {
                tooltip.add(Text.literal("村庄：" + (villageName.isEmpty() ? "未知" : villageName)));
                tooltip.add(Text.literal("公共建筑（" + type + "）").formatted(Formatting.GRAY));
            } else {
                String owner = hoveredHouse < buildingOwnerNames.length ? buildingOwnerNames[hoveredHouse] : "";
                tooltip.add(Text.literal("房主：" + (owner.isEmpty() || "未设置".equals(owner) ? "空房" : owner)));
                String[] family = hoveredHouse < buildingFamilyNames.length ? buildingFamilyNames[hoveredHouse] : new String[0];
                tooltip.add(Text.literal("家属：" + (family.length == 0 ? "无" : String.join("、", family))));
            }
            context.drawTooltip(textRenderer, tooltip, mouseX, mouseY);
        } else if (hoveredRegion >= 0) {
            List<Text> tooltip = new ArrayList<>();
            String owner = hoveredRegion < ownerNames.length ? ownerNames[hoveredRegion] : "";
            tooltip.add(Text.literal("房主：" + (owner.isEmpty() ? "空房" : owner)));
            tooltip.add(Text.literal("玩家自建区域").formatted(Formatting.GRAY));
            context.drawTooltip(textRenderer, tooltip, mouseX, mouseY);
        }
    }

    private String typeAt(int index) {
        return index >= 0 && index < buildingTypes.length ? buildingTypes[index] : "";
    }

    /** 与地形贴图完全同一套坐标绘制两层框，保证框和地图上的建筑一样大、不偏移。 */
    private void renderBuildingFrameLayers(DrawContext context, float sc, double originX, double originY,
                                           double centerX, double centerZ) {
        if (mapTexture.getImageWidth() <= 0) return;
        int step = Math.max(1, mapTexture.getStep());
        double ox = mapTexture.getOriginX();
        double oz = mapTexture.getOriginZ();
        MatrixStack matrices = context.getMatrices();
        matrices.push();
        matrices.translate(originX + (ox - centerX) * sc, originY + (oz - centerZ) * sc, 0);
        float px = step * sc;
        matrices.scale(px, px, 1.0f);

        for (int i = 0; i < Math.min(houseMin.length, houseMax.length); i++) {
            drawWorldRect(context, BlockPos.fromLong(houseMin[i]), BlockPos.fromLong(houseMax[i]),
                    ox, oz, step, 0x335f8fd0, 0xff6ea8e8);
        }
        for (int i = 0; i < Math.min(buildingMin.length, buildingMax.length); i++) {
            boolean house = "house".equals(typeAt(i));
            drawWorldRect(context, BlockPos.fromLong(buildingMin[i]), BlockPos.fromLong(buildingMax[i]),
                    ox, oz, step,
                    house ? 0x553f9f72 : 0x33e0b64a,
                    house ? 0xff72d6a0 : 0xffe0b64a);
        }
        matrices.pop();
    }

    private void drawWorldRect(DrawContext context, BlockPos min, BlockPos max,
                               double ox, double oz, int step, int fill, int border) {
        int x0 = (int) Math.floor((min.getX() - ox) / step);
        int z0 = (int) Math.floor((min.getZ() - oz) / step);
        int x1 = (int) Math.ceil((max.getX() + 1 - ox) / step);
        int z1 = (int) Math.ceil((max.getZ() + 1 - oz) / step);
        if (x1 <= x0 || z1 <= z0) return;
        context.fill(x0, z0, x1, z1, fill);
        context.drawBorder(x0, z0, x1 - x0, z1 - z0, border);
    }

    /** Draw the texture at its sampled world origin while panning. */
    private void renderTerrainLayer(DrawContext context, float sc, double originX, double originY, double centerX, double centerZ) {
        if (mapTexture.getImageWidth() <= 0) {
            return;
        }
        final MatrixStack matrices = context.getMatrices();
        matrices.push();
        matrices.translate(originX + (mapTexture.getOriginX() - centerX) * sc,
                originY + (mapTexture.getOriginZ() - centerZ) * sc, 0);
        float px = mapTexture.getStep() * sc; // 1 贴图像素 = step 格 = step*sc 屏幕像素
        matrices.scale(px, px, 1.0f);
        context.drawTexture(mapTexture.id(), 0, 0, mapTexture.getImageWidth(), mapTexture.getImageHeight(),
                0.0f, 0.0f, mapTexture.getImageWidth(), mapTexture.getImageHeight(),
                mapTexture.getImageWidth(), mapTexture.getImageHeight());
        matrices.pop();
    }

    /** 职业 id 列表 → 可读名称（minecraft:farmer → 农民，mca:doctor → 医生）。 */
    private String professionNames(java.util.List<String> ids) {
        return ids.stream()
                .map(id -> Text.translatable(professionKey(id)).getString())
                .reduce((a, b) -> a + "、" + b)
                .orElse("");
    }

    /** 职业 id → 翻译键：minecraft 命名空间省掉，其它命名空间保留（mca:doctor → entity.minecraft.villager.mca.doctor）。 */
    private static String professionKey(String id) {
        net.minecraft.util.Identifier identifier = net.minecraft.util.Identifier.tryParse(id);
        return identifier == null
                ? "entity.minecraft.villager." + id
                : net.mca.entity.VillagerLike.professionKey(identifier);
    }

    private void renderTasks(DrawContext context) {
        if (rank == null) {
            return;
        }

        int y = height / 2 + 5;
        int x = width / 2 - 70;

        //tasks
        for (Task task : tasks.get(rank.promote())) {
            boolean completed = completedTasks.contains(task.getId());
            Text t = task.getTranslatable().formatted(completed ? Formatting.STRIKETHROUGH : Formatting.RESET);
            context.drawTextWithShadow(textRenderer, t, x, y, completed ? 0xff88ff88 : 0xffff5555);
            y += 11;
        }
    }

    private void renderCatalog(DrawContext context) {
        drawPanelTitle(context, Text.translatable("gui.blueprint.catalogFull"));
        int x = catalogDetailsX();
        int panelWidth = width - x - 10;
        int rows = Math.max(0, (height - 62) / 10);
        if (panelWidth <= 0 || rows == 0 || selectedBuilding == null) return;

        String key = "buildingType." + selectedBuilding.name();
        List<Text> details = new ArrayList<>();
        details.add(Text.translatable(key).formatted(Formatting.GOLD));
        if (net.minecraft.client.resource.language.I18n.hasTranslation(key + ".description")) {
            details.add(Text.translatable(key + ".description").formatted(Formatting.GRAY));
        }
        if (!selectedBuilding.professions().isEmpty()) {
            details.add(Text.translatable("gui.blueprint.building.professions", professionNames(selectedBuilding.professions())));
        }
        if (!selectedBuilding.users().isEmpty()) {
            details.add(Text.translatable("gui.blueprint.building.users", professionNames(selectedBuilding.users())));
        }
        selectedBuilding.getGroups().forEach((id, count) -> details.add(Text.literal(count + " x ").append(getBlockName(id))));
        var lines = details.stream().flatMap(line -> textRenderer.wrapLines(line, panelWidth).stream()).toList();
        catalogDetailsScroll = Math.min(catalogDetailsScroll, Math.max(0, lines.size() - rows));
        for (int i = 0; i < rows && catalogDetailsScroll + i < lines.size(); i++) {
            context.drawTextWithShadow(textRenderer, lines.get(catalogDetailsScroll + i), x, 32 + i * 10, 0xffffffff);
        }
    }

    private void renderVillagers(DrawContext context) {
        Map<UUID, String> residents = new HashMap<>(village.getResidentNames());
        residents.putAll(nearbyPlayers);
        List<Map.Entry<UUID, String>> villager = residents.entrySet().stream()
                .sorted(Map.Entry.comparingByValue()).toList();
        int maxPages = Math.max(1, (int) Math.ceil(villager.size() / 9.0));
        pageNumber = Math.min(pageNumber, maxPages - 1);
        buttonPage.setMessage(Text.literal((pageNumber + 1) + "/" + maxPages));

        selectedVillager = null;
        for (int i = 0; i < 9; i++) {
            int index = i + pageNumber * 9;
            if (index < villager.size()) {
                int y = height / 2 - 51 + i * 11;
                boolean hover = isMouseWithin(width / 2 - 50, y - 1, 100, 11);
                String name = villager.get(index).getValue();
                if (nearbyPlayers.containsKey(villager.get(index).getKey())) {
                    name += " (玩家)";
                }
                context.drawCenteredTextWithShadow(textRenderer, Text.literal(name), width / 2, y, hover ? 0xFFD7D784 : 0xFFFFFFFF);
                if (hover) {
                    selectedVillager = villager.get(index).getKey();
                }
            } else {
                break;
            }
        }
    }

    private void renderRules(DrawContext context) {
        buttonTaxes[0].setMessage(Text.literal((int) (village.getTaxes() * 100) + "%"));
        buttonMarriage[0].setMessage(Text.literal((int) (village.getMarriageThreshold() * 100) + "%"));
        buttonBirths[0].setMessage(Text.literal((int) (village.getPopulationThreshold() * 100) + "%"));

        //taxes
        context.drawCenteredTextWithShadow(textRenderer, Text.translatable("gui.blueprint.taxes"), width / 2, height / 2 + POSITION_TAXES, 0xffffffff);
        if (!rank.isAtLeast(Rank.MERCHANT)) {
            context.drawCenteredTextWithShadow(textRenderer, Text.translatable("gui.blueprint.rankTooLow"), width / 2, height / 2 + POSITION_TAXES + 15, 0xffffffff);
            toggleButtons(buttonTaxes, false);
        } else {
            toggleButtons(buttonTaxes, true);
        }

        //births
        context.drawCenteredTextWithShadow(textRenderer, Text.translatable("gui.blueprint.birth"), width / 2, height / 2 + POSITION_BIRTH, 0xffffffff);
        if (!rank.isAtLeast(Rank.NOBLE)) {
            context.drawCenteredTextWithShadow(textRenderer, Text.translatable("gui.blueprint.rankTooLow"), width / 2, height / 2 + POSITION_BIRTH + 15, 0xffffffff);
            toggleButtons(buttonBirths, false);
        } else {
            toggleButtons(buttonBirths, true);
        }

        //marriages
        context.drawCenteredTextWithShadow(textRenderer, Text.translatable("gui.blueprint.marriage"), width / 2, height / 2 + POSITION_MARRIAGE, 0xffffffff);
        if (!rank.isAtLeast(Rank.MAYOR)) {
            context.drawCenteredTextWithShadow(textRenderer, Text.translatable("gui.blueprint.rankTooLow"), width / 2, height / 2 + POSITION_MARRIAGE + 15, 0xffffffff);
            toggleButtons(buttonMarriage, false);
        } else {
            toggleButtons(buttonMarriage, true);
        }
    }

    private Text getBlockName(Identifier id) {
        if (Registries.BLOCK.containsId(id)) {
            return Text.translatable(Registries.BLOCK.get(id).getTranslationKey());
        } else {
            return Text.translatable("tag." + id.toString());
        }
    }

    private void toggleButtons(ButtonWidget[] buttons, boolean active) {
        for (ButtonWidget b : buttons) {
            b.active = active;
            b.visible = active;
        }
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (super.mouseClicked(mouseX, mouseY, button)) {
            return true;
        }

        if (page.equals("villagers") && selectedVillager != null) {
            if (nearbyPlayers.containsKey(selectedVillager)) {
                return true;
            }
            assert client != null;
            client.setScreen(new FamilyTreeScreen(selectedVillager));
            return true;
        }

        // chs.187：点地图上的工地 → 选中/取消（只在没在拖蓝图的时候）
        if (selectedBuildType == null && ("map".equals(page) || "advanced".equals(page))
                && button == 0 && isOverMap(mouseX, mouseY)) {
            for (int i = 0; i < siteRects.size(); i++) {
                int[] r = siteRects.get(i);
                if (mouseX >= r[0] && mouseX <= r[2] && mouseY >= r[1] && mouseY <= r[3]) {
                    selectedSite = selectedSite == i ? -1 : i;
                    suppressBuildRequest = true;
                    setPage(page);
                    suppressBuildRequest = false;
                    return true;
                }
            }
        }

        int confirm = buildConfirmHit();
        if (confirm == 1) {
            if (buildSite != null && selectedBuildType != null) {
                int[] size = footprintOf(selectedBuildType);
                if (!overlapsExisting(buildSite, size[0], size[1])) {
                    NetworkHandler.sendToServer(new net.mca.network.c2s.PlanBuildMessage(selectedBuildType, buildSite));
                    selectedBuildType = null;
                    buildSite = null;
                }
            }
            return true;
        }
        if (confirm == 2) {
            selectedBuildType = null;
            buildSite = null;
            return true;
        }
        if (confirm == 3) {
            buildSite = null;
            return true;
        }
        if (button == 0 && "mayor".equals(page) && selectedBuildType != null && isOverMap(mouseX, mouseY)) {
            draggingBuild = true;
            buildSite = worldPosAt(mouseX, mouseY);
            return true;
        }

        if (button == 0 && village != null && isMapPage() && isOverMap(mouseX, mouseY)) {
            mapPress = true;
            mapPressX = mouseX;
            mapPressY = mouseY;
            dragging = false;
            return true;
        }

        return false;
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (draggingBuild) {
            draggingBuild = false;
            buildSite = worldPosAt(mouseX, mouseY);
            return true;
        }
        if (button == 0 && mapPress) {
            boolean click = !dragging;
            int house = click ? scannedHouseAt(mouseX, mouseY) : -1;
            int region = click && house < 0 ? createdRegionAt(mouseX, mouseY) : -1;
            mapPress = dragging = false;
            if (house >= 0 && house < buildingPositions.length) {
                NetworkHandler.sendToServer(new HouseRegionRequest(BlockPos.fromLong(buildingPositions[house])));
            } else if (region >= 0 && region < houseListPositions.length) {
                NetworkHandler.sendToServer(new HouseRegionRequest(BlockPos.fromLong(houseListPositions[region])));
            }
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    protected boolean isMouseWithin(int x, int y, int w, int h) {
        return mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
    }

    public void setNearbyPlayers(Map<UUID, String> nearbyPlayers) {
        this.nearbyPlayers = nearbyPlayers == null ? Map.of() : Map.copyOf(nearbyPlayers);
    }

    public void setVillage(Village village) {
        if (village == null || this.village == null || this.village.getId() != village.getId()) {
            mapScrollX = mapScrollY = 0;
        }
        this.village = village;
        if (village == null) {
            setPage("empty");
        } else if (page.equals("waiting")) {
            setPage("map");
        }
    }

    public void setVillageData(Rank rank, int reputation, boolean isVillage, Set<String> completedTasks, Map<Rank, List<Task>> tasks) {
        this.rank = rank;
        this.reputation = reputation;
        this.isVillage = isVillage;
        this.completedTasks = completedTasks;
        this.tasks = tasks;
    }

    /** Retains the HouseListData packet signature for compatibility. */
    public void setHouseList(long[] positions, String[] labels, String[] owners, long[] min, long[] max,
                             String[] ownerNames, long[] buildingMin, long[] buildingMax, long[] buildingPositions,
                             String[] buildingOwnerNames, String[][] buildingFamilyNames,
                             String[] buildingTypes, String villageName) {
        this.houseListPositions = positions;
        this.houseListLabels = labels;
        this.houseListOwners = owners;
        this.houseMin = min == null ? new long[0] : min;
        this.houseMax = max == null ? new long[0] : max;
        this.ownerNames = ownerNames == null ? new String[0] : ownerNames;
        this.buildingTypes = buildingTypes == null ? new String[0] : buildingTypes;
        this.villageName = villageName == null ? "" : villageName;
        this.buildingMin = buildingMin == null ? new long[0] : buildingMin;
        this.buildingMax = buildingMax == null ? new long[0] : buildingMax;
        this.buildingPositions = buildingPositions == null ? new long[0] : buildingPositions;
        this.buildingOwnerNames = buildingOwnerNames == null ? new String[0] : buildingOwnerNames;
        this.buildingFamilyNames = buildingFamilyNames == null ? new String[0][] : buildingFamilyNames;
        if ("housing".equals(page)) {
            setPage("housing");
        }
    }
}
