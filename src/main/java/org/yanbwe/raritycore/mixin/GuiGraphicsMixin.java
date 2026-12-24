package org.yanbwe.raritycore.mixin;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.yanbwe.raritycore.client.ItemBorderRenderer;
import org.yanbwe.raritycore.client.RarityExclusionManager;

@Mixin(GuiGraphics.class)
public abstract class GuiGraphicsMixin {

    /**
     * 在物品本体绘制之前绘制实心样式（style == 1）的 16x16 半透明背景。
     * 纹理边框与空心描边仍在 renderItemDecorations / renderFakeItem 的 TAIL 绘制。
     */
    @Inject(method = "renderItem(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;IIII)V",
            at = @At("HEAD"), require = 1)
    private void renderRarityBackground(LivingEntity entity, Level level, ItemStack itemStack,
                                        int x, int y, int seed, int z, CallbackInfo ci) {
        if (!itemStack.isEmpty() && !RarityExclusionManager.isRenderingTooltipItem()) {
            ItemBorderRenderer.renderRarityBackground((GuiGraphics) (Object) this, itemStack, x, y);
        }
    }

    /**
     * 物品装饰绘制完成后绘制稀有度边框（纹理或空心描边）。
     * 必须注入五参数重载：容器槽位与商人物品栏直接调用该重载，
     * 四参数重载只是委托给它；注入五参数可保证每个物品只绘制一次。
     */
    @Inject(method = "renderItemDecorations(Lnet/minecraft/client/gui/Font;Lnet/minecraft/world/item/ItemStack;IILjava/lang/String;)V",
            at = @At(value = "TAIL"), require = 1)
    private void renderItemDecorationsWithRarityBorder(Font font, ItemStack itemStack,
                                                       int x, int y, String countText, CallbackInfo ci) {
        if (!itemStack.isEmpty() && !RarityExclusionManager.isRenderingTooltipItem()) {
            ItemBorderRenderer.renderRarityBorder((GuiGraphics) (Object) this, itemStack, x, y);
        }
    }

    /**
     * 处理虚拟物品渲染，为其添加基于稀有度的边框
     * 虚拟物品通常用于JEI等MOD的物品展示，也需要边框
     */
    @Inject(method = "renderFakeItem(Lnet/minecraft/world/item/ItemStack;II)V",
            at = @At(value = "TAIL"), require = 1)
    private void renderFakeItemWithRarityBorder(ItemStack itemStack, int x, int y, CallbackInfo ci) {
        if (!itemStack.isEmpty() && !RarityExclusionManager.isRenderingTooltipItem()) {
            ItemBorderRenderer.renderRarityBorder((GuiGraphics) (Object) this, itemStack, x, y);
        }
    }

    /**
     * tooltip 内的物品图标（例如潜影盒预览、饰品栏预览）通过 renderImage 绘制，
     * 此时渲染的 ItemStack 不属于 tooltip 文本物品本身，必须临时排除稀有度装饰。
     * 保存并恢复上一个状态，以支持嵌套 tooltip 渲染。
     */
    @Redirect(method = "renderTooltipInternal(Lnet/minecraft/client/gui/Font;Ljava/util/List;IILnet/minecraft/client/gui/screens/inventory/tooltip/ClientTooltipPositioner;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/screens/inventory/tooltip/ClientTooltipComponent;renderImage(Lnet/minecraft/client/gui/Font;IILnet/minecraft/client/gui/GuiGraphics;)V"))
    private void renderTooltipImage(ClientTooltipComponent component, Font font,
                                    int x, int y, GuiGraphics graphics) {
        boolean previous = RarityExclusionManager.isRenderingTooltipItem();
        RarityExclusionManager.setRenderingTooltipItem(true);
        try {
            component.renderImage(font, x, y, graphics);
        } finally {
            RarityExclusionManager.setRenderingTooltipItem(previous);
        }
    }
}
