package net.mca.client.render;

import com.mojang.authlib.minecraft.MinecraftProfileTexture;
import net.mca.Config;
import net.mca.client.gui.VillagerEditorScreen;
import net.mca.client.model.VillagerEntityBaseModelMCA;
import net.mca.client.model.VillagerEntityModelMCA;
import net.mca.entity.Infectable;
import net.mca.entity.VillagerLike;
import net.mca.entity.ai.relationship.AgeState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.model.Dilation;
import net.minecraft.client.model.TexturedModelData;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.entity.BipedEntityRenderer;
import net.minecraft.client.render.entity.EntityRendererFactory;
import net.minecraft.client.render.entity.feature.ArmorFeatureRenderer;
import net.minecraft.client.util.DefaultSkinHelper;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.Identifier;
import net.minecraft.util.Uuids;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

public class VillagerLikeEntityMCARenderer<T extends MobEntity & VillagerLike<T>> extends BipedEntityRenderer<T, VillagerEntityModelMCA<T>> {
    public VillagerLikeEntityMCARenderer(EntityRendererFactory.Context ctx, VillagerEntityModelMCA<T> model) {
        super(ctx, model, 0.5F);
        addFeature(new ArmorFeatureRenderer<>(this, createArmorModel(0.3f), createArmorModel(0.55f), ctx.getModelManager()));
    }

    private VillagerEntityBaseModelMCA<T> createArmorModel(float modelSize) {
        return new VillagerEntityBaseModelMCA<>(
                TexturedModelData.of(
                                VillagerEntityBaseModelMCA.getModelData(new Dilation(modelSize)), 64, 32)
                        .createModel()
        );
    }

    @Override
    protected void scale(T villager, MatrixStack matrices, float tickDelta) {
        float height = villager.getRawScaleFactor();
        float width = villager.getHorizontalScaleFactor();
        matrices.scale(width, height, width);
        if (villager.getAgeState() == AgeState.BABY && !villager.hasVehicle()) {
            matrices.translate(0, 0.6F, 0);
        }
    }

    @Nullable
    @Override
    protected RenderLayer getRenderLayer(T entity, boolean showBody, boolean translucent, boolean showOutlines) {
        if (entity.hasCustomSkin()) {
            //custom skin
            MinecraftClient minecraftClient = MinecraftClient.getInstance();
            Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> map = minecraftClient.getSkinProvider().getTextures(entity.getGameProfile());
            if (map.containsKey(MinecraftProfileTexture.Type.SKIN)) {
                Identifier skin = minecraftClient.getSkinProvider().loadSkin(
                        map.get(MinecraftProfileTexture.Type.SKIN), MinecraftProfileTexture.Type.SKIN);
                // 离线/皮肤服务器不可达时 loadSkin 会给出不存在的贴图 → 渲染成紫黑格。
                // 贴图确实存在才用，否则退回默认皮肤。
                if (minecraftClient.getResourceManager().getResource(skin).isPresent()) {
                    return RenderLayer.getEntityTranslucent(skin);
                }
            }
            return RenderLayer.getEntityCutoutNoCull(
                    DefaultSkinHelper.getTexture(Uuids.getUuidFromProfile(entity.getGameProfile())));
        }

        //setting the type to null prevents it from rendering
        //we need a skin layer anyway because of the color
        return null;
    }

    @Override
    protected void renderLabelIfPresent(T entity, net.minecraft.text.Text text, MatrixStack matrices,
                                        net.minecraft.client.render.VertexConsumerProvider vertexConsumers, int light) {
        net.minecraft.text.Text shown = text;
        // 只读同步过来的标记，绝不能在渲染线程里访问村庄（客户端世界不是 ServerWorld，会崩）
        // chs.81：先加阵营（村名），再加村长标记 → 「村长：[青石村] 张三」
        if (entity instanceof net.mca.entity.VillagerEntityMCA villager) {
            // chs.106：可以关掉（Config.showFactionNameTag）；关掉后只显示名字
            String faction = Config.getInstance().showFactionNameTag ? villager.getResidency().getFactionName() : null;
            if (faction != null && !faction.isEmpty()) {
                shown = net.minecraft.text.Text.literal("[").append(faction).append("] ").append(shown);
            }
        }
        if (Boolean.TRUE.equals(entity.getTrackedValue(net.mca.entity.VillagerLike.IS_MAYOR))) {
            shown = net.minecraft.text.Text.literal("村长：").append(shown);
        }
        super.renderLabelIfPresent(entity, shown, matrices, vertexConsumers, light);
    }

    @Override
    protected boolean hasLabel(T villager) {
        PlayerEntity player = MinecraftClient.getInstance().player;
        return villager.getCustomName() != null
                && !(MinecraftClient.getInstance().currentScreen instanceof VillagerEditorScreen)
                && player != null
                && Config.getInstance().showNameTags
                && player.squaredDistanceTo(villager) < Math.pow(Config.getInstance().nameTagDistance, 2.0f)
                && !villager.isInvisibleTo(player);
    }

    private static final Identifier TEXTURE = new Identifier("textures/entity/steve.png");

    @Override
    public Identifier getTexture(T mobEntity) {
        return TEXTURE;
    }

    @Override
    protected boolean isShaking(T entity) {
        return entity.getInfectionProgress() > Infectable.FEVER_THRESHOLD;
    }
}
