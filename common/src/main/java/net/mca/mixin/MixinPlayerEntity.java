package net.mca.mixin;

import net.mca.item.BabyItem;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerEntity.class)
abstract class MixinPlayerEntity extends LivingEntity {
    private MixinPlayerEntity() {
        super(null, null);
    }

    /**
     * PvP 规则（chs.82）：只在 warPvpMode 不是 vanilla 时才可能拦伤害。
     * 默认 vanilla → 这里等于空操作，不改变原版/单人行为。
     */
    @Inject(method = "damage", at = @At("HEAD"), cancellable = true)
    private void mca$warPvpGate(DamageSource source, float amount, CallbackInfoReturnable<Boolean> info) {
        if (source.getAttacker() instanceof PlayerEntity attacker
                && !net.mca.server.world.data.WarPvp.canDamage(attacker, (PlayerEntity) (Object) this)) {
            info.setReturnValue(false);
        }
    }

    @Inject(method = "dropItem(Lnet/minecraft/item/ItemStack;ZZ)Lnet/minecraft/entity/ItemEntity;",
            at = @At("HEAD"),
            cancellable = true)
    private void onDropItem(ItemStack stack, boolean throwRandomly, boolean retainOwnership, CallbackInfoReturnable<ItemEntity> info) {
        if (BabyItem.shouldCancelDrop(stack, (PlayerEntity) (Object) this)) {
            info.setReturnValue(null);
        }
    }
}
