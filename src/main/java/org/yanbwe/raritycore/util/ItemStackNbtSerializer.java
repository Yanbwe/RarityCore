package org.yanbwe.raritycore.util;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LevelAccessor;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import org.yanbwe.raritycore.RarityCore;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ItemStack → NBT 序列化工具。
 * <p>
 * 1.21.1 的物品组件中，部分组件（如 {@code minecraft:enchantments}、{@code minecraft:potion_contents}）
 * 以 {@code Holder} 形式保存注册表元素，其编解码器（{@code RegistryFixedCodec}）必须配合
 * 真实的 {@link RegistryAccess} 才能工作：既要求注册表存在，又要求这个注册表
 * <b>就是创建该 Holder 的那个注册表实例</b>（{@code HolderOwner#canSerializeIn} 是同一性比较）。
 * </p>
 * <p>
 * 因此 {@code itemStack.save(RegistryAccess.EMPTY)} 对任何携带此类组件的物品都会抛出
 * {@code IllegalStateException: Can't access registry ...}，而同一进程内客户端与服务端
 * 各自持有独立的注册表实例（客户端的世界用 {@code ClientLevel#registryAccess()}，
 * 即 {@code ClientPacketListener#registryAccess()}），所以不能简单地固定使用某一端。
 * 本类按“当前线程所属逻辑端”优先排序候选注册表访问，失败后再依次尝试其它候选，
 * 从而保证两端都能正确序列化，且序列化结果一致（注册表元素始终按 ID 编码）。
 * </p>
 */
public final class ItemStackNbtSerializer {

    /**
     * 客户端世界的注册表访问（由 {@code LevelEvent.Load} 捕获）。
     * 服务端（含单人游戏的内置服务端）通过 {@link ServerLifecycleHooks#getCurrentServer()} 实时获取，
     * 无需缓存；多人游戏客户端没有内置服务端，只能通过世界加载事件拿到注册表访问。
     */
    private static final AtomicReference<RegistryAccess> CLIENT_LEVEL_ACCESS = new AtomicReference<>();

    private ItemStackNbtSerializer() {
    }

    /**
     * 世界加载时记录客户端世界的注册表访问。
     * 服务端世界（{@link ServerLevel}）不在此缓存，交由 {@link ServerLifecycleHooks} 实时提供。
     *
     * @param level 本次加载的世界
     */
    public static void onLevelLoad(LevelAccessor level) {
        if (level == null || level instanceof ServerLevel) {
            return;
        }
        RegistryAccess access = level.registryAccess();
        if (access != null) {
            CLIENT_LEVEL_ACCESS.set(access);
        }
    }

    /**
     * 将物品堆序列化为 NBT 复合标签。
     *
     * @param itemStack 要序列化的物品堆，可为 null
     * @return 序列化结果，物品堆为空或所有候选注册表访问均失败时返回 null
     */
    @Nullable
    public static CompoundTag serialize(@Nullable ItemStack itemStack) {
        if (itemStack == null || itemStack.isEmpty()) {
            return null;
        }
        return serialize(itemStack, currentCandidates());
    }

    /**
     * 按给定顺序尝试候选注册表访问进行序列化（核心逻辑，便于测试）。
     *
     * @param itemStack  要序列化的物品堆
     * @param candidates 候选注册表访问，按优先级排列
     * @return 第一个成功的序列化结果，全部失败返回 null
     */
    @Nullable
    static CompoundTag serialize(ItemStack itemStack, List<RegistryAccess> candidates) {
        Throwable lastError = null;

        for (RegistryAccess access : candidates) {
            if (access == null) {
                continue;
            }
            try {
                Tag tag = itemStack.save(access);
                if (tag instanceof CompoundTag compoundTag) {
                    return compoundTag;
                }
                lastError = new IllegalStateException("序列化结果不是 CompoundTag: " + tag);
            } catch (Exception e) {
                // 注册表访问与物品堆所属逻辑端不匹配时会走到这里，继续尝试下一个候选
                lastError = e;
            }
        }

        RarityCore.LOGGER.warn("无法将 ItemStack 序列化为 NBT（物品: {}）: {}",
                BuiltInRegistries.ITEM.getKey(itemStack.getItem()),
                lastError != null ? lastError.getMessage() : "没有可用的注册表访问");
        return null;
    }

    /**
     * 依据当前线程所属逻辑端生成候选注册表访问顺序。
     * <p>
     * 服务端线程上的物品堆由服务端注册表创建，客户端（含单人游戏的渲染线程）上的物品堆
     * 由客户端注册表创建，优先使用匹配的一端即可一次成功；另一端的注册表访问作为兜底，
     * 最后再退回 {@link RegistryAccess#EMPTY}，以便处理不含注册表依赖组件的物品。
     * </p>
     */
    private static List<RegistryAccess> currentCandidates() {
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        RegistryAccess serverAccess = server != null ? server.registryAccess() : null;
        RegistryAccess clientAccess = CLIENT_LEVEL_ACCESS.get();

        List<RegistryAccess> candidates = new ArrayList<>(3);
        if (server != null && server.isSameThread()) {
            addIfAbsent(candidates, serverAccess);
            addIfAbsent(candidates, clientAccess);
        } else {
            addIfAbsent(candidates, clientAccess);
            addIfAbsent(candidates, serverAccess);
        }
        addIfAbsent(candidates, RegistryAccess.EMPTY);
        return candidates;
    }

    private static void addIfAbsent(List<RegistryAccess> candidates, @Nullable RegistryAccess access) {
        if (access == null) {
            return;
        }
        for (RegistryAccess existing : candidates) {
            if (existing == access) {
                return;
            }
        }
        candidates.add(access);
    }
}
