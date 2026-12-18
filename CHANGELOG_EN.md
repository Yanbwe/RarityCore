# RarityCore Changelog

## [260x.14.3]

### Fixed
- Fixed auto rarity calculation progress, pending rarity changes and world tick listeners lingering after a normal world exit and carrying over into the next entry; every world entry now starts from a clean state
- Fixed datapack rarity loading triggering client sync; clients are now covered by the full sync on login

## [260x.14.2]

### Fixed
- Fixed the batch sync buffer **silently dropping change operations** under backlog (26.1 and 26.2 share one source tree, so both are affected): `SyncBatchManager.addOperation` returned `true` without enqueueing once the pending count reached `MAX_PENDING_OPERATIONS` (1000), and its only caller `ConfigLoaderUtils` ignored the return value — so config entries past the threshold were neither registered nor synced, with no log at all. The bulk loading paths (`FinalRarityConfigFolderLoader` / `RarityConfigLoader`, both loading file by file in batch mode) do not drain while loading, so this is genuinely reachable
  - Operations are now always enqueued, and reaching the threshold requests an immediate flush via the return value and logs a WARN; the constant was renamed to `URGENT_FLUSH_THRESHOLD` with a note that it is not a drop limit
  - Added guards for `operation == null` and `priority == null` (the latter would otherwise throw an NPE on the `EnumMap`, causing already-enqueued operations to be missed when draining by priority)
  - `ConfigLoaderUtils` now honours the return value and flushes once after a whole file has loaded; each operation is isolated so that a single listener throwing cannot abort the entire config reload or discard the remaining drained operations

## [260x.14.1]

### Fixed
- Fixed silently failing `equals` conditions on numeric/boolean values: item data flags are commonly stored numerically (legacy NBT tags resolve to `Double(1.0/0.0)`, boolean components resolve to `Boolean`), so `equals(true)` and `equals(1)` could never match through string comparison (`"1.0"` vs `"true"`)
- Equality comparison is now type-aware: numeric expectations compare numerically against `Double/Integer/Long/Short` (0.001 tolerance), and boolean expectations accept both `Boolean` and numeric `0`/`1`
- Packets produced by older builds, where the expected value was stringified (`"1"`, `"true"`), still match correctly
- Strings and numbers are no longer conflated: `equals(3)` no longer matches the text of a string component (numeric values under `tag.xxx` still compare numerically)


## [260x.14.0] - 2026-08-16

### Added
- V14 config integration: added `RarityStyle.json` to centralize color, border, tooltip, star and no-rarity fallback settings; `client.json` is trimmed to only the cache and Sophisticated Core adapter switches; legacy `RarityClientConfig.json` is automatically removed on startup
- Removed the 7-level rarity cap: rarities 8+ now use the same inheritance/fallback path as levels 1-7, supporting higher-level tooltips, borders and colors
- Public API upgraded to V14: added global switches, per-level visual read/write, `RarityConfigReloadEvent` / `RarityStyleChangedEvent` / `RarityRegistryChangedEvent`, collection queries, batch registration, style snapshots and version awareness
- Level names can now be shown through translation keys (default `rarity.core.1` ~ `rarity.core.7`)

### Fixed
- Fixed tooltips showing the raw Arabic numeral as the level name: `@{level}` now resolves to localized text via the `translationKey` in `RarityStyle.json`, falling back to `fallback` when the translation is missing

### Changed
- Removed legacy `RarityClientConfig`, `StarDisplayConfigManager` and named rarity constants
- Unified command/reload flows with `RarityStyleConfigManager` and `RarityConfigReloadEvent`

### Build & Other
- 26.1 and 26.2 share the same source and build separately as `raritycore-2601.13.7.jar` and `raritycore-2602.13.6.jar`

## [2602.13.6] - 2026-08-16

### Added
- V14 config integration: added `RarityStyle.json` to centralize color, border, tooltip, star and no-rarity fallback settings; `client.json` is trimmed to only the cache and Sophisticated Core adapter switches; legacy `RarityClientConfig.json` is automatically removed on startup
- Removed the 7-level rarity cap: rarities 8+ now use the same inheritance/fallback path as levels 1-7, supporting higher-level tooltips, borders and colors
- Public API upgraded to V14: added global switches, per-level visual read/write, `RarityConfigReloadEvent` / `RarityStyleChangedEvent` / `RarityRegistryChangedEvent`, collection queries, batch registration, style snapshots and version awareness
- Level names can now be shown through translation keys (default `rarity.core.1` ~ `rarity.core.7`)

### Fixed
- Fixed tooltips showing the raw Arabic numeral as the level name: `@{level}` now resolves to localized text via the `translationKey` in `RarityStyle.json`, falling back to `fallback` when the translation is missing

### Changed
- Removed legacy `RarityClientConfig`, `StarDisplayConfigManager` and named rarity constants
- Unified command/reload flows with `RarityStyleConfigManager` and `RarityConfigReloadEvent`

### Build & Other
- 26.1 and 26.2 share the same source and build separately as `raritycore-2601.13.7.jar` and `raritycore-2602.13.6.jar`
