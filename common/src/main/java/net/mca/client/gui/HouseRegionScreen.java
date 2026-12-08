package net.mca.client.gui;

import net.mca.cobalt.network.NetworkHandler;
import net.mca.network.c2s.HouseRegionDelete;
import net.mca.network.c2s.HouseRegionSave;
import net.mca.network.s2c.HouseRegionData;
import net.mca.util.compat.ButtonWidget;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.List;

/**
 * 房屋设置：这栋房子的**主人** + **白名单/黑名单** + 名单里的村民。
 * 列表是这块地周围 64 格内的全部村民，显示名字 + 身份（职业）。
 * 白名单：✔ 的能进；黑名单：✔ 的不能进。
 */
public class HouseRegionScreen extends ExtendedScreen {
    private static final int PER_PAGE = 6;

    private final BlockPos min;
    private final BlockPos max;
    private final String[] uuids;
    private final String[] names;
    private final String[] professionKeys;
    private final boolean[] listed;
    private final boolean[] hasHome;
    private final boolean[] eligibleOwner;
    /** 床就在本区域：即使已经有床，也可以直接设为这栋房的房主。 */
    private final boolean[] bedHere;
    private final boolean editable;

    private String owner;
    private boolean blacklist;
    private int page;
    /** chs.71：这栋房的建筑类型。 */
    private final String buildingType;
    /** 家属（只读）：床就在这栋房里的人。 */
    private final String[] familyNames;

    public HouseRegionScreen(HouseRegionData data) {
        super(Text.translatable("gui.mca.house_region.title"));
        this.min = BlockPos.fromLong(data.min);
        this.max = BlockPos.fromLong(data.max);
        this.uuids = data.uuids == null ? new String[0] : data.uuids;
        this.names = data.names;
        this.professionKeys = data.professionKeys;
        // chs.81：这些数组来自服务端，老版本/改过的服务端可能给 null → 构造函数 NPE 直接崩客户端
        int size = uuids == null ? 0 : uuids.length;
        this.listed = data.listed == null ? new boolean[size] : data.listed.clone();
        this.hasHome = data.hasHome == null ? new boolean[size] : data.hasHome.clone();
        this.eligibleOwner = data.eligibleOwner == null ? new boolean[size] : data.eligibleOwner.clone();
        this.bedHere = data.bedHere == null ? new boolean[size] : data.bedHere.clone();
        this.owner = data.owner;
        this.blacklist = data.blacklist;
        this.buildingType = data.buildingType;
        this.familyNames = data.familyNames == null ? new String[0] : data.familyNames.clone();
        this.editable = data.editable;
    }

    @Override
    protected void init() {
        super.init();

        // 名字行：中心两侧各留 4~6 格缝隙，「设为主人」按钮单独一列，不压到名字上
        int nameX = width / 2 - 148;
        int nameW = 216;
        int ownerX = width / 2 + 74;
        int ownerW = 74;
        // 恢复原来的版面：名单从 -62 开始，翻页条 +50，底部按钮 +74
        int y = height / 2 - 62;

        int pages = Math.max(1, (uuids.length + PER_PAGE - 1) / PER_PAGE);
        page = Math.max(0, Math.min(page, pages - 1));

        for (int i = page * PER_PAGE; i < Math.min(uuids.length, (page + 1) * PER_PAGE); i++) {
            final int index = i;
            boolean isOwner = uuids[i].equals(owner);
            Text name = Text.literal((listed[i] ? "✔ " : "✘ ") + names[i])
                    .append(Text.literal("（").formatted(Formatting.DARK_GRAY))
                    .append(Text.translatable(professionKeys[i]).formatted(Formatting.DARK_GRAY))
                    .append(Text.literal("）").formatted(Formatting.DARK_GRAY))
                    .formatted(isOwner ? Formatting.GOLD : listed[i] ? Formatting.GREEN : Formatting.GRAY);
            ButtonWidget row = addDrawableChild(new ButtonWidget(nameX, y, nameW, 18, name, b -> {
                listed[index] = !listed[index];
                setPage(page);
            }));
            row.active = editable;

            ButtonWidget ownerButton = addDrawableChild(new ButtonWidget(ownerX, y, ownerW, 18,
                    Text.translatable(isOwner ? "gui.mca.house_region.owner_here"
                            : !eligibleOwner[index] ? "gui.mca.house_region.no_owner_eligible"
                            : hasHome[index] && !bedHere[index] ? "gui.mca.house_region.has_home"
                            : "gui.mca.house_region.set_owner"),
                    b -> {
                        owner = isOwner ? "" : uuids[index];
                        setPage(page);
                    }));
            // 已经有房、但那张床就在本区域的村民也能直接设为这栋房的房主；床在别处的仍然不能抢房
            ownerButton.active = editable && (isOwner || (eligibleOwner[index] && (!hasHome[index] || bedHere[index])));
            y += 19;
        }

        // 底部两层：先翻页条，再操作条，和名字行完全不重叠
        int pageY = height / 2 + 50;
        int bottom = height / 2 + 74;
        if (pages > 1) {
            addDrawableChild(new ButtonWidget(width / 2 - 148, pageY, 56, 20, Text.literal("<<"), b -> {
                page--;
                setPage(page);
            })).active = page > 0;
            addDrawableChild(new ButtonWidget(width / 2 - 88, pageY, 120, 20, Text.translatable("gui.villager_editor.page", page + 1), b -> {
            })).active = false;
            addDrawableChild(new ButtonWidget(width / 2 + 36, pageY, 56, 20, Text.literal(">>"), b -> {
                page++;
                setPage(page);
            })).active = page < pages - 1;
        }

        // chs.78：底部四个按钮一行排开（模式 / 建筑类型 / 删除区域 / 完成），互不重叠
        // chs.81：原来固定 366px 总宽，GUI 宽度 < 366（1280x720 + GUI 缩放 4 等）时按钮会被裁到屏幕外点不到。
        // 现在按可用宽度压缩按钮宽度与间距。
        int gap = width >= 380 ? 10 : 4;
        int totalW = Math.min(366, Math.max(200, width - 20));
        int modeW = totalW * 26 / 100;
        int typeW = totalW * 22 / 100;
        int delW = totalW * 20 / 100;
        int doneW = totalW - modeW - typeW - delW - gap * 3;
        int bx = width / 2 - totalW / 2;
        addDrawableChild(new ButtonWidget(bx, bottom, modeW, 20,
                Text.translatable(blacklist ? "gui.mca.house_region.mode_black" : "gui.mca.house_region.mode_white"), b -> {
            blacklist = !blacklist;
            setPage(page);
        })).active = editable;

        addDrawableChild(new ButtonWidget(bx + modeW + gap, bottom, typeW, 20,
                Text.translatable("gui.mca.house_region.type"), b -> {
            // chs.71：打开建筑类型选择
            assert client != null;
            client.setScreen(new BuildingTypeSelectScreen(
                    new BlockPos((min.getX() + max.getX()) / 2, (min.getY() + max.getY()) / 2, (min.getZ() + max.getZ()) / 2), this));
        })).active = editable;

        addDrawableChild(new ButtonWidget(bx + modeW + typeW + gap * 2, bottom, delW, 20,
                Text.translatable("gui.mca.house_region.delete"), b -> {
            NetworkHandler.sendToServer(new HouseRegionDelete(min));
            close();
        })).active = editable;

        addDrawableChild(new ButtonWidget(bx + modeW + typeW + delW + gap * 3, bottom, doneW, 20, Text.translatable("gui.done"), b -> {
            List<String> selected = new ArrayList<>();
            for (int i = 0; i < uuids.length; i++) {
                if (listed[i]) {
                    selected.add(uuids[i]);
                }
            }
            // chs.81：没有编辑权限时不再发保存包，但仍然允许关闭界面（原来连"完成"都被禁用，只能靠 Esc）
            if (editable) {
                NetworkHandler.sendToServer(new HouseRegionSave(min, selected.toArray(new String[0]), owner, blacklist));
            }
            close();
        }));
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        int sizeX = max.getX() - min.getX() + 1;
        int sizeY = max.getY() - min.getY() + 1;
        int sizeZ = max.getZ() - min.getZ() + 1;

        renderBackground(context);
        // chs.78：标题按黑白名单模式显示
        context.drawCenteredTextWithShadow(textRenderer,
                Text.translatable(blacklist ? "gui.mca.house_region.title_black" : "gui.mca.house_region.title_white"),
                width / 2, height / 2 - 116, 0xffffff);
        context.drawCenteredTextWithShadow(textRenderer,
                Text.translatable("gui.mca.house_region.size", sizeX, sizeY, sizeZ), width / 2, height / 2 - 94, 0xaaaaaa);
        context.drawCenteredTextWithShadow(textRenderer,
                Text.translatable("gui.mca.house_region.owner", ownerLine()), width / 2, height / 2 - 83,
                owner.isEmpty() ? 0x888888 : 0xffd700);
        // 建筑类型和家属合并成一行，避免多占一行压到名单
        String familyLine = familyNames.length == 0 ? "无" : String.join("、", familyNames);
        context.drawCenteredTextWithShadow(textRenderer,
                Text.translatable("gui.mca.house_region.type", buildingType.isEmpty()
                                ? Text.translatable("gui.mca.house_region.type_unknown")
                                : Text.translatable("buildingType." + buildingType))
                        .append(Text.literal("    "))
                        .append(Text.literal("家属：" + familyLine)),
                width / 2, height / 2 - 72, 0x7fb2ff);
        if (uuids.length == 0) {
            context.drawCenteredTextWithShadow(textRenderer,
                    Text.translatable("gui.mca.house_region.empty"), width / 2, height / 2 - 40, 0xaaaaaa);
        }
        super.render(context, mouseX, mouseY, delta);
    }

    private String ownerLine() {
        for (int i = 0; i < uuids.length; i++) {
            if (uuids[i].equals(owner)) {
                return names[i];
            }
        }
        return Text.translatable("gui.mca.house_region.no_owner").getString();
    }

    private void setPage(int ignored) {
        clearChildren();
        init();
    }
}
