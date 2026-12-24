package org.yanbwe.raritycore.registry;

import net.minecraft.resources.ResourceLocation;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Immutable manual rarity layer.
 *
 * <p>Positive values are explicit entries. A zero value (or {@link #remove}) is a tombstone
 * that hides lower-priority data-pack entries. Negative values are never accepted by this type.
 */
public final class RarityManualLayer {

    private static final RarityManualLayer EMPTY = new RarityManualLayer(Map.of(), Set.of());

    private final Map<ResourceLocation, Integer> entries;
    private final Set<ResourceLocation> tombstones;

    private RarityManualLayer(Map<ResourceLocation, Integer> entries,
                              Set<ResourceLocation> tombstones) {
        this.entries = Collections.unmodifiableMap(new HashMap<>(entries));
        this.tombstones = Collections.unmodifiableSet(new HashSet<>(tombstones));
    }

    public static RarityManualLayer empty() {
        return EMPTY;
    }

    public static Builder builder() {
        return new Builder();
    }

    public Map<ResourceLocation, Integer> entries() {
        return entries;
    }

    public Set<ResourceLocation> tombstones() {
        return tombstones;
    }

    public Builder toBuilder() {
        Builder builder = new Builder();
        builder.entries.putAll(entries);
        builder.tombstones.addAll(tombstones);
        return builder;
    }

    public static final class Builder {
        private final Map<ResourceLocation, Integer> entries = new HashMap<>();
        private final Set<ResourceLocation> tombstones = new HashSet<>();

        /**
         * Positive values add an explicit entry; zero adds a tombstone.
         * @throws IllegalArgumentException for negative values
         */
        public Builder put(ResourceLocation itemId, int rarity) {
            if (itemId == null) {
                return this;
            }
            if (rarity < 0) {
                throw new IllegalArgumentException("Negative rarity is not a tombstone: " + rarity + " for " + itemId);
            }
            if (rarity == 0) {
                entries.remove(itemId);
                tombstones.add(itemId);
            } else {
                entries.put(itemId, rarity);
                tombstones.remove(itemId);
            }
            return this;
        }

        public Builder remove(ResourceLocation itemId) {
            if (itemId == null) {
                return this;
            }
            entries.remove(itemId);
            tombstones.add(itemId);
            return this;
        }

        /** Apply another layer in order: explicit entries first, then its tombstones. */
        public Builder merge(RarityManualLayer layer) {
            if (layer == null) {
                return this;
            }
            for (Map.Entry<ResourceLocation, Integer> entry : layer.entries().entrySet()) {
                entries.put(entry.getKey(), entry.getValue());
                tombstones.remove(entry.getKey());
            }
            for (ResourceLocation id : layer.tombstones()) {
                entries.remove(id);
                tombstones.add(id);
            }
            return this;
        }

        public RarityManualLayer build() {
            return new RarityManualLayer(entries, tombstones);
        }
    }
}
