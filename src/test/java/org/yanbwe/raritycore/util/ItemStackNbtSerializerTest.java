package org.yanbwe.raritycore.util;

import com.mojang.serialization.Lifecycle;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.LevelAccessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yanbwe.raritycore.itemdatamatching.ExistsCondition;
import org.yanbwe.raritycore.itemdatamatching.ItemDataMatchRule;
import org.yanbwe.raritycore.itemdatamatching.ItemDataRarityMatcher;

import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * issue #24 回归测试：携带 {@code minecraft:enchantments} 组件的物品堆
 * 必须能用真实注册表访问序列化，并且 item_data_matches 规则必须照常命中。
 * <p>
 * 这里刻意构造两个独立的附魔注册表实例，模拟同一进程内客户端与服务端各自持有注册表副本的情况：
 * {@code Holder} 的 {@code canSerializeIn} 是同一性比较，因此只有“创建该 Holder 的那个注册表”
 * 才允许序列化。
 * </p>
 */
class ItemStackNbtSerializerTest {

    private static final ResourceLocation TEST_ITEM = ResourceLocation.withDefaultNamespace("diamond_sword");

    private static final ResourceKey<Enchantment> TEST_ENCHANTMENT =
        ResourceKey.create(Registries.ENCHANTMENT, ResourceLocation.fromNamespaceAndPath("raritycore", "test_enchantment"));

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void resetState() {
        ItemDataRarityMatcher.clearAllRules();
        ItemStackNbtSerializer.onLevelLoad(fakeClientLevel(RegistryAccess.EMPTY));
    }

    @Test
    @DisplayName("空注册表访问无法序列化携带附魔组件的物品堆（issue #24 根因）")
    void emptyRegistryAccessCannotSerializeEnchantedStack() {
        RegistryAccess access = newRegistryAccess();
        ItemStack stack = enchantedStack(holderOf(access));

        CompoundTag tag = ItemStackNbtSerializer.serialize(stack, List.of(RegistryAccess.EMPTY));

        assertNull(tag, "RegistryAccess.EMPTY 不应能序列化携带 Holder 组件的物品堆");
    }

    @Test
    @DisplayName("真实注册表访问可以序列化携带附魔组件的物品堆")
    void realRegistryAccessSerializesEnchantedStack() {
        RegistryAccess access = newRegistryAccess();
        ItemStack stack = enchantedStack(holderOf(access));

        CompoundTag tag = ItemStackNbtSerializer.serialize(stack, List.of(access));

        assertNotNull(tag, "真实注册表访问应能序列化携带附魔组件的物品堆");
        assertEquals(TEST_ITEM.toString(), tag.getString("id"));
        assertTrue(tag.getCompound("components").contains("minecraft:enchantments"),
            "序列化结果应包含 minecraft:enchantments 组件: " + tag);
        assertTrue(tag.toString().contains(TEST_ENCHANTMENT.location().toString()),
            "附魔应按 ID 编码: " + tag);
    }

    @Test
    @DisplayName("首选注册表访问不匹配时应回退到另一端")
    void fallsBackToTheOtherRegistryAccess() {
        RegistryAccess owner = newRegistryAccess();
        RegistryAccess otherSide = newRegistryAccess();
        ItemStack stack = enchantedStack(holderOf(owner));

        // 先试错误的注册表访问（模拟猜错逻辑端），再试正确的
        CompoundTag tag = ItemStackNbtSerializer.serialize(stack, List.of(otherSide, owner));

        assertNotNull(tag, "候选列表中包含正确注册表访问时应当序列化成功");
    }

    @Test
    @DisplayName("世界加载记录的客户端注册表访问可用于序列化")
    void levelLoadCapturesRegistryAccessForProductionEntryPoint() {
        RegistryAccess access = newRegistryAccess();
        ItemStackNbtSerializer.onLevelLoad(fakeClientLevel(access));

        CompoundTag tag = ItemStackNbtSerializer.serialize(enchantedStack(holderOf(access)));

        assertNotNull(tag, "LevelEvent.Load 记录的注册表访问应能通过生产入口序列化附魔物品堆");
    }

    @Test
    @DisplayName("item_data_matches 规则对携带附魔的“id 存在”条件仍然命中（issue #24 现象）")
    void itemDataRuleStillMatchesEnchantedStack() {
        RegistryAccess access = newRegistryAccess();
        ItemStackNbtSerializer.onLevelLoad(fakeClientLevel(access));

        ItemDataRarityMatcher.clearAllRules();
        ItemDataRarityMatcher.registerRule(ItemDataMatchRule.builder()
            .itemId(TEST_ITEM)
            .conditions(List.of(new ExistsCondition("id")))
            .priority(100)
            .rarity(7)
            .fuzzyMatch(true)
            .description("issue-24 regression")
            .build());

        Integer enchantedRarity = ItemDataRarityMatcher.getItemDataMatchedRarity(enchantedStack(holderOf(access)));
        assertNotNull(enchantedRarity, "携带附魔组件的物品堆必须命中 item_data_matches 规则");
        assertEquals(7, enchantedRarity.intValue());

        Integer plainRarity = ItemDataRarityMatcher.getItemDataMatchedRarity(new ItemStack(Items.DIAMOND_SWORD));
        assertNotNull(plainRarity, "无附魔物品堆的匹配行为不应回归");
        assertEquals(7, plainRarity.intValue());
    }

    // ═══════════════════════════════════════════════════════════════
    // 测试辅助
    // ═══════════════════════════════════════════════════════════════

    /** 构造一个只包含测试附魔的独立注册表访问（每个调用都是一套全新的注册表实例） */
    private static RegistryAccess newRegistryAccess() {
        MappedRegistry<Enchantment> registry = new MappedRegistry<>(Registries.ENCHANTMENT, Lifecycle.stable());
        registry.register(TEST_ENCHANTMENT, new Enchantment(
            Component.literal("RarityCore Test Enchantment"),
            Enchantment.definition(
                HolderSet.direct(Items.DIAMOND_SWORD.builtInRegistryHolder()),
                1,
                1,
                Enchantment.constantCost(1),
                Enchantment.constantCost(1),
                1
            ),
            HolderSet.empty(),
            DataComponentMap.EMPTY
        ), RegistrationInfo.BUILT_IN);
        registry.freeze();
        return new RegistryAccess.ImmutableRegistryAccess(List.of(registry));
    }

    private static Holder<Enchantment> holderOf(RegistryAccess access) {
        return access.lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(TEST_ENCHANTMENT);
    }

    private static ItemStack enchantedStack(Holder<Enchantment> enchantment) {
        ItemStack stack = new ItemStack(Items.DIAMOND_SWORD);
        ItemEnchantments.Mutable mutable = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        mutable.set(enchantment, 5);
        stack.set(DataComponents.ENCHANTMENTS, mutable.toImmutable());
        return stack;
    }

    /** 用动态代理伪造一个客户端世界，只实现 registryAccess() */
    private static LevelAccessor fakeClientLevel(RegistryAccess access) {
        return (LevelAccessor) Proxy.newProxyInstance(
            LevelAccessor.class.getClassLoader(),
            new Class<?>[]{LevelAccessor.class},
            (proxy, method, args) -> "registryAccess".equals(method.getName()) ? access : null);
    }
}
