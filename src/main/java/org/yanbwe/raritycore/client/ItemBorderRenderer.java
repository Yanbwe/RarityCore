package org.yanbwe.raritycore.client;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import org.yanbwe.raritycore.RarityCore;
import org.yanbwe.raritycore.cache.RenderCacheManager;
import org.yanbwe.raritycore.config.ClientConfigManager;
import org.yanbwe.raritycore.config.RarityStyleConfigManager;
import org.yanbwe.raritycore.registry.RarityRegistry;

public class ItemBorderRenderer {

    /**
     * 实心样式（style == 1）的背景绘制：在物品本体之前由 GuiGraphics.renderItem 的 HEAD 调用。
     * 只绘制 16x16 半透明填充，纹理与空心描边由 {@link #renderRarityBorder} 负责。
     */
    public static void renderRarityBackground(GuiGraphics guiGraphics, ItemStack itemStack, int x, int y) {
        if (!ClientConfigManager.isEnableItemBorderRendering() || itemStack.isEmpty()
                || RarityExclusionManager.isRenderingTooltipItem()) {
            return;
        }
        Integer rarity = resolveDisplayRarity(itemStack);
        if (rarity == null) {
            return;
        }
        rarity = IronSpellsDisplaySwitch.applyIfDisabled(itemStack, rarity, null);
        if (ClientConfigManager.isSkipUnconfiguredItems()
                && !RarityRegistry.hasConfiguredRarity(itemStack.getItem(), itemStack)) {
            return;
        }
        if (!RarityStyleConfigManager.isLevelRendererEnabled(rarity)) {
            return;
        }
        if (!RarityStyleConfigManager.getBorder(rarity).useTexture) {
            renderColorBackground(guiGraphics, rarity, x, y);
        }
    }

    /**
     * 根据物品稀有度渲染边框（纹理边框或空心描边），
     * 由 GuiGraphics.renderItemDecorations / renderFakeItem 的 TAIL 调用。
     * @param guiGraphics GUI图形上下文
     * @param itemStack 物品栈
     * @param x X坐标
     * @param y Y坐标
     */
    public static void renderRarityBorder(GuiGraphics guiGraphics, ItemStack itemStack, int x, int y) {
        if (!ClientConfigManager.isEnableItemBorderRendering() || itemStack.isEmpty()
                || RarityExclusionManager.isRenderingTooltipItem()) {
            return;
        }
        Integer rarity = resolveDisplayRarity(itemStack);
        if (rarity == null) {
            return;
        }
        // 铁魔法联动已在客户端关闭时，把法术等级派生的稀有度替换为回退值（仅影响显示）
        rarity = IronSpellsDisplaySwitch.applyIfDisabled(itemStack, rarity, null);
        // 如果启用了跳过未配置物品且物品没有配置稀有度,则不渲染
        if (ClientConfigManager.isSkipUnconfiguredItems()
                && !RarityRegistry.hasConfiguredRarity(itemStack.getItem(), itemStack)) {
            return;
        }
        // 检查该等级的渲染开关（全局主开关已通过）
        if (!RarityStyleConfigManager.isLevelRendererEnabled(rarity)) {
            return;
        }
        if (RarityStyleConfigManager.getBorder(rarity).useTexture) {
            renderTextureBorder(guiGraphics, rarity, x, y);
        } else if (RarityStyleConfigManager.getBorder(rarity).style != 1) {
            renderColorOutline(guiGraphics, rarity, x, y);
        }
    }

    private static Integer resolveDisplayRarity(ItemStack itemStack) {
        if (ClientConfigManager.isEnableCacheSystem()) {
            Integer rarity = RenderCacheManager.getCachedRarity(itemStack);
            return rarity != null ? rarity : RenderCacheManager.getCachedRarityByItem(itemStack.getItem());
        }
        return RarityRegistry.getRarity(itemStack);
    }

    /**
     * 使用纹理渲染边框
     * @param guiGraphics GUI图形上下文
     * @param rarity 稀有度等级
     * @param x X坐标
     * @param y Y坐标
     */
    @SuppressWarnings("null")
    private static void renderTextureBorder(GuiGraphics guiGraphics, int rarity, int x, int y) {
        // 从 RarityStyle 获取该等级的纹理路径
        String texturePath = RarityStyleConfigManager.getBorderTexture(rarity);
        ResourceLocation textureLocation;

        try {
            // 安全解析纹理路径
            textureLocation = ResourceLocation.parse(texturePath);
        } catch (Exception e) {
            // 路径解析失败,回退到空心描边（不能在物品后补画实心填充）
            RarityCore.LOGGER.warn("Failed to parse texture path for rarity {}, falling back to color outline: {}", rarity, e.getMessage());
            renderColorOutline(guiGraphics, rarity, x, y);
            return;
        }

        // 尝试绘制纹理边框
        try {
            // 启用混合模式以确保纹理透明度正确显示
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();

            // 使用 blit 方法,指定完整的纹理坐标和裁剪尺寸
            guiGraphics.blit(textureLocation, x, y, 0, 0, 16, 16, 16, 16);
        } catch (Exception e) {
            // 如果纹理加载失败,回退到空心描边
            RarityCore.LOGGER.warn("Failed to load texture for rarity {}, falling back to color outline: {}", rarity, e.getMessage());
            renderColorOutline(guiGraphics, rarity, x, y);
        }
    }

    /** 实心样式：仅绘制 16x16 半透明背景（物品本体绘制前调用）。 */
    private static void renderColorBackground(GuiGraphics guiGraphics, int rarity, int x, int y) {
        if (RarityStyleConfigManager.getBorder(rarity).style != 1) {
            return;
        }
        int rgbColor = RarityStyleConfigManager.getColor(rarity);
        // 补全 alpha 通道为完全不透明，再改为 50% 半透明（0x80）
        int borderColor = 0xFF000000 | rgbColor;
        int translucentColor = (borderColor & 0x00FFFFFF) | 0x80000000;

        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        guiGraphics.fill(x, y, x + 16, y + 16, translucentColor);
    }

    /** 空心样式：16x16 物品槽的四条 1px 边框。 */
    private static void renderColorOutline(GuiGraphics guiGraphics, int rarity, int x, int y) {
        int rgbColor = RarityStyleConfigManager.getColor(rarity);
        int borderColor = 0xFF000000 | rgbColor;

        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();

        // 上边框
        guiGraphics.fill(x, y, x + 16, y + 1, borderColor);
        // 下边框
        guiGraphics.fill(x, y + 15, x + 16, y + 16, borderColor);
        // 左边框
        guiGraphics.fill(x, y, x + 1, y + 16, borderColor);
        // 右边框
        guiGraphics.fill(x + 15, y, x + 16, y + 16, borderColor);
    }

    /**
     * 处理skipUnconfiguredItems配置变更
     * 当配置改变时调用此方法来刷新渲染状态
     */
    public static void handleSkipConfigChange() {
        // 使边框渲染缓存失效
        RenderCacheManager.clearAllCache();
    }
}
