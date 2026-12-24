package org.yanbwe.raritycore.mixin;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.yanbwe.raritycore.cache.RenderCacheManager;
import org.yanbwe.raritycore.client.IronSpellsDisplaySwitch;
import org.yanbwe.raritycore.compat.CompatibilityManager;
import org.yanbwe.raritycore.config.ClientConfigManager;
import org.yanbwe.raritycore.config.RarityStyleConfigManager;
import org.yanbwe.raritycore.registry.RarityRegistry;
import org.yanbwe.raritycore.util.RarityConstants;

@Mixin(ItemStack.class)
public class ItemStackMixin {

    @Inject(method = "getHoverName", at = @At("RETURN"), cancellable = true, require = 1)
    private void modifyHoverName(CallbackInfoReturnable<Component> cir) {
        ItemStack stack = (ItemStack) (Object) this;

        // 检测到 ColorTooltips 模组时跳过名称染色，避免重复上色
        if (CompatibilityManager.isColorTooltipsLoaded()) {
            return;
        }

        // 获取物品的稀有度(支持 NBT 匹配,使用物品堆缓存)
        Integer rarity = RenderCacheManager.getCachedRarity(stack);
        if (rarity == null || rarity < 1) {
            return;
        }

        // 如果启用了跳过未配置物品且物品没有配置稀有度,则不修改名称颜色
        if (ClientConfigManager.isSkipUnconfiguredItems()
                && !RarityRegistry.hasConfiguredRarity(stack.getItem(), stack)) {
            return;
        }

        // 铁魔法联动在客户端关闭时使用回退稀有度（仅影响显示）
        rarity = IronSpellsDisplaySwitch.applyIfDisabled(stack, rarity, null);

        // 名称染色只按目标等级判断，不读取 1 级配置作为全局门控
        if (!RarityStyleConfigManager.isLevelNameColorEnabled(rarity)
                || rarity == RarityConstants.MIN_RARITY) {
            return;
        }

        // 从 RarityStyle 获取该等级的 RGB 颜色
        int rgbColor = RarityStyleConfigManager.getColor(rarity);
        Component originalName = cir.getReturnValue();

        // 保留原有 Component 样式（斜体、事件等），只覆盖颜色
        cir.setReturnValue(originalName.copy().withStyle(style -> style.withColor(TextColor.fromRgb(rgbColor))));
    }
}
