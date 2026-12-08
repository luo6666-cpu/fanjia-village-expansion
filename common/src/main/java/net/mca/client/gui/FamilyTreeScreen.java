package net.mca.client.gui;

import net.mca.MCA;
import net.mca.client.resources.Icon;
import net.mca.cobalt.network.NetworkHandler;
import net.mca.entity.ai.relationship.RelationshipState;
import net.mca.network.c2s.GetFamilyTreeRequest;
import net.mca.server.world.data.FamilyTreeNode;
import net.mca.util.compat.ButtonWidget;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.render.Tessellator;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.client.util.Window;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;

import java.util.*;

/**
 * 族谱：按**代际分行**铺开整个关系网（chs.37 重写）。
 * - 同代的人在同一行，行内从左到右依次摆，保证**不重叠**；
 * - 配偶并成一个簇、并排画，中间连线 + 结婚图标；
 * - 孩子尽量摆到父母正下方，父母在上一行；
 * - 连线全部从**框边**出发（父母下沿 → 孩子上沿、配偶左右边），不会和人物脱开。
 */
public class FamilyTreeScreen extends Screen {
    /** 行间竖直间距（中间要画连线）。 */
    private static final int ROW_GAP = 46;
    /** 同代相邻两家之间的水平间距。 */
    private static final int NODE_GAP = 22;
    /** 配偶之间的水平间距（中间要放得下结婚图标）。 */
    private static final int COUPLE_GAP = 34;

    private UUID focusedEntityId;
    /** chs.81：上次为哪个焦点发过族谱请求（避免每次 resize 都重发）。 */
    private UUID lastRequestedFocus;
    /** chs.81：整屏复用的文字批次（见 render 里的 try/finally）。 */
    private VertexConsumerProvider.Immediate textBatch;
    private final Map<UUID, FamilyTreeNode> family = new HashMap<>();
    private final Screen parent;

    /** 布局结果（每次 rebuild 重算）。 */
    private final List<Person> people = new ArrayList<>();
    private final Map<UUID, Person> byId = new HashMap<>();
    private final Map<UUID, UUID> unions = new HashMap<>();
    private final Map<UUID, Cluster> clusterById = new HashMap<>();
    private final List<Cluster> clusters = new ArrayList<>();
    private Bounds treeBounds = new Bounds(0, 0, 0, 0);

    @Nullable
    private Person focused;

    private double scrollX;
    private double scrollY;

    public FamilyTreeScreen(UUID entityId) {
        super(Text.translatable("gui.family_tree.title"));
        this.focusedEntityId = entityId;
        this.parent = MinecraftClient.getInstance().currentScreen;
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    public void setFamilyData(UUID uuid, Map<UUID, FamilyTreeNode> family) {
        this.focusedEntityId = uuid;
        this.family.clear();
        this.family.putAll(family);
        rebuild();
    }

    private void focusEntity(UUID id) {
        focusedEntityId = id;
        NetworkHandler.sendToServer(new GetFamilyTreeRequest(id));
    }

    @Override
    public void init() {
        // chs.81：原来每次 init（打开界面、每次窗口 resize / 改 GUI 缩放）都重发一次全量族谱请求，
        // 拖窗口边框时等于对服务端做请求风暴。只在第一次或焦点变了才拉。
        if (lastRequestedFocus == null || !lastRequestedFocus.equals(focusedEntityId)) {
            lastRequestedFocus = focusedEntityId;
            focusEntity(focusedEntityId);
        }

        addDrawableChild(new ButtonWidget(width / 2 - 100, height - 25, 200, 20, Text.translatable("gui.done"), sender -> {
            close();
        }));
    }

    @Override
    public void close() {
        assert client != null;
        client.setScreen(parent);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (button == 0) {
            scrollX += deltaX;
            scrollY += deltaY;
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        // 按钮优先（完成按钮在下面那一条，别被人物点击抢走）
        if (super.mouseClicked(mouseX, mouseY, button)) {
            return true;
        }
        if (button == 0 && focused != null && focused.id != null) {
            MinecraftClient.getInstance().getSoundManager().play(PositionedSoundInstance.master(SoundEvents.UI_BUTTON_CLICK, 1));
            focusEntity(focused.id);
            return true;
        }
        return false;
    }

    // ————————————————— 布局 —————————————————

    /** 一个人 + 他的框和位置。 */
    private final class Person {
        final UUID id;
        final FamilyTreeNode node;
        final List<Text> label = new ArrayList<>();
        final List<Person> parents = new ArrayList<>();

        int w;
        int h;
        int left;
        int right;
        int top;
        int bottom;
        double centerX;
        Cluster cluster;

        Person(FamilyTreeNode node) {
            this.id = node.id();
            this.node = node;

            MutableText name = Text.literal(MCA.isBlankString(node.getName()) ? "???" : node.getName());
            if (node.isDeceased()) name.append(Text.literal("（已故）").formatted(Formatting.DARK_GRAY));
            label.add(name.setStyle(name.getStyle().withColor(node.gender().getColor())));
            label.add(node.getProfessionText().formatted(Formatting.GRAY));

            FamilyTreeNode father = family.get(node.father());
            FamilyTreeNode mother = family.get(node.mother());
            if ((father == null || father.isDeceased()) && (mother == null || mother.isDeceased())) {
                label.add(Text.translatable("gui.family_tree.label.orphan").formatted(Formatting.GRAY));
            }
            if (node.getRelationshipState() != RelationshipState.SINGLE) {
                label.add(Text.translatable("marriage." + node.getRelationshipState().base().getIcon()));
            }
            if (!node.formerPartners().isEmpty()) {
                String names = node.formerPartners().stream()
                        .map(family::get)
                        .filter(Objects::nonNull)
                        .map(FamilyTreeNode::getName)
                        .reduce((a, b) -> a + "、" + b).orElse("");
                if (!names.isEmpty()) {
                    label.add(Text.literal("前配偶：" + names).formatted(Formatting.DARK_GRAY));
                }
            }

            int labelWidth = label.stream().mapToInt(textRenderer::getWidth).max().orElse(0);
            if (node.isDeceased()) {
                labelWidth += 20;
            }
            w = labelWidth + 10;
            h = textRenderer.fontHeight * label.size() + 8;
        }
    }

    /** 一对（或一夫多妻的一簇）配偶：同一代、并排摆放。 */
    private final class Cluster {
        final List<Person> members = new ArrayList<>();
        int gen;
        int width;
        double centerX;
    }

    private UUID root(UUID id) {
        UUID p = unions.getOrDefault(id, id);
        if (!p.equals(id)) {
            p = root(p);
            unions.put(id, p);
        }
        return p;
    }

    private void join(UUID a, UUID b) {
        UUID ra = root(a);
        UUID rb = root(b);
        if (!ra.equals(rb)) {
            unions.put(rb, ra);
        }
    }

    private void rebuild() {
        people.clear();
        byId.clear();
        unions.clear();
        clusterById.clear();
        clusters.clear();
        focused = null;

        for (FamilyTreeNode node : family.values()) {
            Person person = new Person(node);
            people.add(person);
            byId.put(person.id, person);
        }

        // 配偶并成一簇（同代、并排）
        for (Person person : people) {
            for (UUID partner : person.node.partners()) {
                if (byId.containsKey(partner)) {
                    join(person.id, partner);
                }
            }
        }
        for (Person person : people) {
            UUID key = root(person.id);
            Cluster cluster = clusterById.computeIfAbsent(key, k -> {
                Cluster c = new Cluster();
                clusters.add(c);
                return c;
            });
            cluster.members.add(person);
            person.cluster = cluster;
        }
        for (Cluster cluster : clusters) {
            cluster.members.sort(Comparator.comparing(p -> p.node.getName()));
        }

        // 父母（画线、分代都要）
        for (Person person : people) {
            for (UUID pid : new UUID[]{person.node.father(), person.node.mother()}) {
                Person parent = pid == null ? null : byId.get(pid);
                if (parent != null && parent != person && !person.parents.contains(parent)) {
                    person.parents.add(parent);
                }
            }
        }

        assignGenerations();
        layout();
        centerOnTree();
    }

    /** 分代：孩子比父母低一代；配偶同簇所以自动同代。带钳制防近亲环把代际顶飞。 */
    private void assignGenerations() {
        for (Cluster cluster : clusters) {
            cluster.gen = 0;
        }
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 400) {
            changed = false;
            for (Person person : people) {
                for (Person parent : person.parents) {
                    if (person.cluster.gen < parent.cluster.gen + 1) {
                        person.cluster.gen = Math.min(parent.cluster.gen + 1, 24);
                        changed = true;
                    }
                    if (parent.cluster.gen > person.cluster.gen - 1) {
                        parent.cluster.gen = Math.max(person.cluster.gen - 1, -24);
                        changed = true;
                    }
                }
            }
        }
    }

    private void layout() {
        Map<Integer, List<Cluster>> rows = new TreeMap<>();
        for (Cluster cluster : clusters) {
            rows.computeIfAbsent(cluster.gen, k -> new ArrayList<>()).add(cluster);
        }
        for (List<Cluster> row : rows.values()) {
            row.sort(Comparator.comparing(c -> c.members.get(0).node.getName()));
        }

        // 迭代几轮：把孩子排到父母附近，减少交叉
        for (int pass = 0; pass < 3; pass++) {
            Map<Cluster, Double> order = new HashMap<>();
            for (List<Cluster> row : rows.values()) {
                for (int i = 0; i < row.size(); i++) {
                    order.put(row.get(i), (double) i);
                }
            }
            for (List<Cluster> row : rows.values()) {
                row.sort(Comparator.comparingDouble((Cluster c) -> {
                    double sum = 0;
                    int n = 0;
                    for (Person person : c.members) {
                        for (Person parent : person.parents) {
                            if (parent.cluster.gen < c.gen) {
                                sum += order.getOrDefault(parent.cluster, 0.0);
                                n++;
                            }
                        }
                    }
                    return n == 0 ? order.getOrDefault(c, 0.0) : sum / n;
                }).thenComparing(c -> c.members.get(0).node.getName()));
            }
        }

        // 逐行摆位：父母居中、行内从左到右不重叠
        int rowTop = 0;
        for (List<Cluster> row : rows.values()) {
            int rowHeight = row.stream()
                    .mapToInt(c -> c.members.stream().mapToInt(p -> p.h).max().orElse(0))
                    .max().orElse(0);
            double cursor = 0;
            for (Cluster cluster : row) {
                cluster.width = cluster.members.stream().mapToInt(p -> p.w).sum()
                        + COUPLE_GAP * Math.max(0, cluster.members.size() - 1);

                double sum = 0;
                int n = 0;
                for (Person person : cluster.members) {
                    for (Person parent : person.parents) {
                        if (parent.cluster.gen < cluster.gen) {
                            sum += parent.centerX;
                            n++;
                        }
                    }
                }
                double left = n == 0 ? cursor : Math.max(cursor, sum / n - cluster.width / 2.0);

                double x = left;
                for (Person person : cluster.members) {
                    person.left = (int) Math.round(x);
                    person.right = person.left + person.w;
                    person.centerX = person.left + person.w / 2.0;
                    person.top = rowTop + (rowHeight - person.h) / 2;
                    person.bottom = person.top + person.h;
                    x += person.w + COUPLE_GAP;
                }
                cluster.centerX = (left + x - COUPLE_GAP) / 2.0;
                cursor = x - COUPLE_GAP + NODE_GAP;
            }

            // 整行居中
            double min = Double.MAX_VALUE;
            double max = -Double.MAX_VALUE;
            for (Cluster cluster : row) {
                for (Person person : cluster.members) {
                    min = Math.min(min, person.left);
                    max = Math.max(max, person.right);
                }
            }
            int shift = (int) Math.round(-(min + max) / 2.0);
            if (shift != 0) {
                for (Cluster cluster : row) {
                    cluster.centerX += shift;
                    for (Person person : cluster.members) {
                        person.left += shift;
                        person.right += shift;
                        person.centerX += shift;
                    }
                }
            }
            rowTop += rowHeight + ROW_GAP;
        }

        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (Person person : people) {
            minX = Math.min(minX, person.left);
            minY = Math.min(minY, person.top);
            maxX = Math.max(maxX, person.right);
            maxY = Math.max(maxY, person.bottom);
        }
        treeBounds = people.isEmpty() ? new Bounds(0, 0, 0, 0) : new Bounds(minX, maxX, minY, maxY);
    }

    private void centerOnTree() {
        scrollX = -(treeBounds.left + treeBounds.right) / 2.0;
        scrollY = -(treeBounds.top + treeBounds.bottom) / 2.0;
    }

    // ————————————————— 绘制 —————————————————

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        renderBackground(context);
        context.fill(0, 30, width, height - 30, 0x66000000);

        focused = null;

        Window window = MinecraftClient.getInstance().getWindow();
        double f = window.getScaleFactor();
        int windowHeight = (int) Math.round(window.getScaledHeight() * f);
        int x = 0;
        int y = (int) (30 * f);
        int w = (int) (width * f);
        int h = (int) ((height - 60) * f);

        GL11.glScissor(x, windowHeight - h - y, w, h);
        GL11.glEnable(GL11.GL_SCISSOR_TEST);
        // chs.81：剪裁是**全局 GL 状态**，原来没有 try/finally：中途任何异常都会让整帧后续 GUI 被裁掉。
        // 同时整屏只建一个 Immediate 复用来刷文字（原来每个人每帧 new 一个、单独 flush 共享 builder）。
        try {
            VertexConsumerProvider.Immediate textBatch = VertexConsumerProvider.immediate(Tessellator.getInstance().getBuffer());
            this.textBatch = textBatch;

            final MatrixStack matrices = context.getMatrices();
            matrices.push();

            int ox = (int) (scrollX + width / 2);
            int oy = (int) (scrollY + height / 2);
            matrices.translate(ox, oy, 0);

            int localMouseX = mouseX - ox;
            int localMouseY = mouseY - oy;

            renderLines(context);
            for (Person person : people) {
                renderPerson(context, person, localMouseX, localMouseY);
            }

            matrices.pop();
            textBatch.draw();
            this.textBatch = null;
        } finally {
            // chs.114：异常/正常结束都要清掉共享批次引用，避免下一帧拿着一个半构建的 Immediate
            this.textBatch = null;
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        }

        FamilyTreeNode selected = family.get(focusedEntityId);
        Text label = selected == null ? title : Text.literal(selected.getName()).append("'s ").append(title);
        context.drawCenteredTextWithShadow(textRenderer, label, width / 2, 10, 16777215);

        super.render(context, mouseX, mouseY, delta);
    }

    /** 连线先画（会被人物框盖住一头，正好贴住边框）。 */
    private void renderLines(DrawContext context) {
        // 亲子：父母下沿中点 → 竖 → 横 → 竖 → 孩子上沿中点
        for (Person person : people) {
            if (person.parents.isEmpty()) {
                continue;
            }
            double ax = 0;
            int ay = Integer.MIN_VALUE;
            for (Person parent : person.parents) {
                ax += parent.centerX;
                ay = Math.max(ay, parent.bottom);
            }
            ax /= person.parents.size();
            if (person.top <= ay) {
                continue;
            }
            int x0 = (int) Math.round(ax);
            int x1 = (int) Math.round(person.centerX);
            int midY = ay + (person.top - ay) / 2;
            context.drawVerticalLine(x0, ay, midY, 0xffffffff);
            context.drawHorizontalLine(Math.min(x0, x1), Math.max(x0, x1), midY, 0xffffffff);
            context.drawVerticalLine(x1, midY, person.top, 0xffffffff);
        }

        // 配偶：同一簇里相邻两人之间横线 + 图标
        for (Cluster cluster : clusters) {
            for (int i = 1; i < cluster.members.size(); i++) {
                Person left = cluster.members.get(i - 1);
                Person right = cluster.members.get(i);
                int y = (int) ((left.top + left.bottom + right.top + right.bottom) / 4.0);
                int x0 = left.right;
                int x1 = right.left;
                if (x1 > x0) {
                    context.drawHorizontalLine(x0, x1, y, 0xffffffff);
                }
                RelationshipState state = left.node.getRelationshipState();
                if (isMarriageState(state)) {
                    Icon icon = MCAScreens.getInstance().getIcon(state.getIcon());
                    context.drawTexture(InteractScreen.ICON_TEXTURES, (x0 + x1) / 2 - 8, y - 8, 0, icon.u(), icon.v(), 16, 16, 256, 256);
                }
            }
        }
    }

    private static boolean isMarriageState(RelationshipState state) {
        return state == RelationshipState.MARRIED_TO_PLAYER
                || state == RelationshipState.MARRIED_TO_VILLAGER
                || state == RelationshipState.ENGAGED
                || state == RelationshipState.PROMISED
                || state == RelationshipState.WIDOW;
    }

    private void renderPerson(DrawContext context, Person person, int mouseX, int mouseY) {
        boolean hovered = person.left <= mouseX && mouseX <= person.right
                && person.top <= mouseY && mouseY <= person.bottom;
        if (hovered) {
            focused = person;
        }

        final MatrixStack matrices = context.getMatrices();
        matrices.push();
        matrices.translate(person.centerX, (person.top + person.bottom) / 2.0, 400);

        int left = -person.w / 2;
        int right = left + person.w;
        int top = -person.h / 2;
        int bottom = top + person.h;

        int fillColor = hovered ? 0xF0100040 : 0xF0100010;
        int borderColor = hovered ? 0xFF28007F : 1347420415;

        context.fill(left, top + 1, left + 1, bottom - 1, fillColor);
        context.fill(right - 1, top + 1, right, bottom - 1, fillColor);
        context.fill(left + 1, top, right - 1, bottom, fillColor);

        context.fill(left + 1, top + 1, left + 2, bottom - 1, borderColor);
        context.fill(right - 2, top + 1, right - 1, bottom - 1, borderColor);
        context.fill(left + 2, top + 1, right - 2, top + 2, borderColor);
        context.fill(left + 2, bottom - 2, right - 2, bottom - 1, borderColor);

        // chs.81：复用整屏的批次（见 render 里的 textBatch），不再每人每帧新建 + flush
        VertexConsumerProvider.Immediate immediate = this.textBatch != null
                ? this.textBatch
                : VertexConsumerProvider.immediate(Tessellator.getInstance().getBuffer());

        int textLeft = left + 6;
        int textTop = top + 5;
        if (person.node.isDeceased()) {
            textLeft += 20;
        }
        Matrix4f matrix = matrices.peek().getPositionMatrix();
        TextRenderer renderer = MinecraftClient.getInstance().textRenderer;
        for (int s = 0; s < person.label.size(); ++s) {
            Text line = person.label.get(s);
            if (line != null) {
                renderer.draw(line, textLeft, textTop, -1, true, matrix, immediate, TextRenderer.TextLayerType.NORMAL, 0, 15728880);
            }
            if (s == 0) {
                textTop += 2;
            }
            textTop += 10;
        }
        // chs.114 修复（崩溃 "Already building!"）：
        // GuiGraphics 自己的 bufferSource 与这里的 textBatch 共用同一个 BufferBuilder。
        // 只要还有没 flush 的文字，后面任何 context.drawXxx（下面已故图标就是）都会抛
        // IllegalStateException: Already building!，族谱里有已故节点就必崩。
        // 所以每个人画完文字立刻 flush（同一 Immediate 可以继续复用）。
        if (this.textBatch == null) {
            immediate.draw();
        } else {
            this.textBatch.draw();
        }

        if (person.node.isDeceased()) {
            Icon icon = MCAScreens.getInstance().getIcon("deceased");
            context.drawTexture(InteractScreen.ICON_TEXTURES, left + 6, top + 6, 0, icon.u(), icon.v(), 16, 16, 256, 256);
        }

        matrices.pop();
    }

    static final class Bounds {
        final int left;
        final int right;
        final int top;
        final int bottom;

        public Bounds(int left, int right, int top, int bottom) {
            this.left = left;
            this.right = right;
            this.top = top;
            this.bottom = bottom;
        }
    }
}
