package org.yanbwe.raritycore.nbtmatching;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 精确 NBT 结构匹配器。
 *
 * <p>精确匹配比较的是“叶子路径集合”，而不是 Tag 实例：
 * 条件路径覆盖到的所有叶子路径必须恰好覆盖物品 NBT 的全部叶子路径，
 * 多出一个未覆盖的键、列表元素或嵌套字段都会导致匹配失败。
 * 路径包含复合键和列表下标（例如 {@code Enchantments[0].id}）。</p>
 */
public final class NbtStructureMatcher {
    private static final String WILDCARD_INDEX = "[*]";

    private NbtStructureMatcher() {
    }

    /**
     * 检查 NBT 的叶子路径是否全部被条件路径覆盖，且不存在额外叶子。
     *
     * @param nbt        物品的 NBT 复合标签
     * @param conditions 已经通过值匹配的条件列表
     * @return 当且仅当实际叶子路径集合等于允许的叶子路径集合时返回 true
     */
    public static boolean matches(CompoundTag nbt, List<NbtCondition> conditions) {
        if (nbt == null) {
            return false;
        }

        Set<List<String>> actualLeaves = new HashSet<>();
        collectLeafPaths(nbt, new ArrayList<>(), actualLeaves);

        Set<List<String>> allowedLeaves = new HashSet<>();
        if (conditions != null) {
            for (NbtCondition condition : conditions) {
                if (condition == null) {
                    continue;
                }
                List<String> pattern = parseConditionPath(condition.getPath());
                if (pattern == null || pattern.isEmpty()) {
                    continue;
                }
                for (List<String> leaf : actualLeaves) {
                    if (covers(pattern, leaf)) {
                        allowedLeaves.add(leaf);
                    }
                }
            }
        }

        return allowedLeaves.equals(actualLeaves);
    }

    /**
     * 收集 NBT 的全部叶子路径。空的 CompoundTag 和空 ListTag 也视为叶子，
     * 这样“条件指向空复合标签”和“NBT 多出空复合标签”都能被区分。
     */
    private static void collectLeafPaths(Tag tag, List<String> prefix, Set<List<String>> leaves) {
        if (tag instanceof CompoundTag compound) {
            if (compound.isEmpty()) {
                leaves.add(List.copyOf(prefix));
                return;
            }
            for (String key : compound.getAllKeys()) {
                Tag child = compound.get(key);
                if (child == null) {
                    continue;
                }
                prefix.add(key);
                collectLeafPaths(child, prefix, leaves);
                prefix.remove(prefix.size() - 1);
            }
            return;
        }

        if (tag instanceof ListTag list) {
            if (list.isEmpty()) {
                leaves.add(List.copyOf(prefix));
                return;
            }
            for (int i = 0; i < list.size(); i++) {
                prefix.add("[" + i + "]");
                collectLeafPaths(list.get(i), prefix, leaves);
                prefix.remove(prefix.size() - 1);
            }
            return;
        }

        leaves.add(List.copyOf(prefix));
    }

    /**
     * 把条件路径解析成路径段：普通键、具体下标（[0]）或通配下标（[*]）。
     * 根级伪字段（Count/id）无法被 {@link NbtPathResolver#resolve} 解析，
     * 因此不覆盖任何叶子路径。
     */
    private static List<String> parseConditionPath(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }

        String normalized = path;
        if (normalized.startsWith("tag.")) {
            normalized = normalized.substring(4);
        } else if (normalized.equals("Count") || normalized.startsWith("Count.")
                || normalized.equals("id") || normalized.startsWith("id.")) {
            return null;
        }

        List<String> tokens = new ArrayList<>();
        int i = 0;
        while (i < normalized.length()) {
            char c = normalized.charAt(i);
            if (c == '.') {
                i++;
                continue;
            }
            if (c == '[') {
                int end = normalized.indexOf(']', i);
                if (end < 0) {
                    return null;
                }
                String inner = normalized.substring(i + 1, end);
                if ("*".equals(inner)) {
                    tokens.add(WILDCARD_INDEX);
                } else {
                    try {
                        int index = Integer.parseInt(inner);
                        if (index < 0) {
                            return null;
                        }
                        tokens.add("[" + index + "]");
                    } catch (NumberFormatException e) {
                        return null;
                    }
                }
                i = end + 1;
                continue;
            }
            int start = i;
            while (i < normalized.length() && normalized.charAt(i) != '.' && normalized.charAt(i) != '[') {
                i++;
            }
            tokens.add(normalized.substring(start, i));
        }
        return tokens;
    }

    /**
     * 条件路径指向的节点是否覆盖某个叶子：模式必须匹配叶子路径的前缀。
     * 条件指向复合标签或列表时，它下面的所有叶子都被视为允许；
     * 条件直接指向叶子时，只允许该叶子本身。
     */
    private static boolean covers(List<String> pattern, List<String> leaf) {
        if (pattern.size() > leaf.size()) {
            return false;
        }
        for (int i = 0; i < pattern.size(); i++) {
            String expected = pattern.get(i);
            String actual = leaf.get(i);
            if (WILDCARD_INDEX.equals(expected)) {
                if (!actual.startsWith("[") || !actual.endsWith("]")) {
                    return false;
                }
            } else if (!expected.equals(actual)) {
                return false;
            }
        }
        return true;
    }
}
