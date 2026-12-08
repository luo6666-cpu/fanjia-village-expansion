package net.mca.client.gui;

import net.mca.cobalt.network.NetworkHandler;
import net.mca.network.c2s.GetVillageRequest;
import net.mca.network.c2s.SetBuildingTypeRequest;
import net.mca.resources.BuildingTypes;
import net.mca.resources.data.BuildingType;
import net.mca.util.compat.ButtonWidget;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.util.LinkedList;
import java.util.List;

/**
 * 建筑类型选择（chs.71）：从房屋设置界面打开，点一个类型就把这栋建筑设成它。
 */
public class BuildingTypeSelectScreen extends ExtendedScreen {
    private final BlockPos pos;
    private final Screen parent;
    private int page;

    public BuildingTypeSelectScreen(BlockPos pos, Screen parent) {
        super(Text.translatable("gui.blueprint.assignType.use"));
        this.pos = pos;
        this.parent = parent;
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    protected void init() {
        super.init();

        List<BuildingType> types = new LinkedList<>();
        for (BuildingType type : BuildingTypes.getInstance()) {
            if (type.visible()) {
                types.add(type);
            }
        }

        int perRow = Math.max(1, Math.min(3, (width - 16) / 120));
        int w = Math.min(150, (width - 16) / perRow);
        int capacity = perRow * Math.max(1, (height - 64) / 22);
        int pageCount = Math.max(1, (types.size() + capacity - 1) / capacity);
        page = Math.min(page, pageCount - 1);
        int startX = (width - perRow * w) / 2;
        int first = page * capacity;

        for (int i = first; i < Math.min(types.size(), first + capacity); i++) {
            BuildingType type = types.get(i);
            int slot = i - first;
            int x = startX + (slot % perRow) * w;
            int y = 28 + (slot / perRow) * 22;
            addDrawableChild(new ButtonWidget(x, y, w - 4, 20,
                    Text.translatable("buildingType." + type.name()), b -> {
                NetworkHandler.sendToServer(new SetBuildingTypeRequest(pos, type.name()));
                NetworkHandler.sendToServer(new GetVillageRequest());
                MinecraftClient.getInstance().setScreen(parent);
            }));
        }

        int footer = height - 28;
        int center = width / 2;
        if (pageCount > 1) {
            addDrawableChild(new ButtonWidget(center - 72, footer, 22, 20, Text.literal("<"), b -> {
                page--;
                clearChildren();
                init();
            })).active = page > 0;
            addDrawableChild(new ButtonWidget(center + 50, footer, 22, 20, Text.literal(">"), b -> {
                page++;
                clearChildren();
                init();
            })).active = page + 1 < pageCount;
        }
        addDrawableChild(new ButtonWidget(center - 44, footer, 88, 20,
                Text.translatable("gui.done"), b -> close()));
    }

    @Override
    public void close() {
        MinecraftClient.getInstance().setScreen(parent);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        renderBackground(context);
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, 12, 0xffffff);
        super.render(context, mouseX, mouseY, delta);
    }
}
