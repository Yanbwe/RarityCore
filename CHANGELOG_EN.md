# RarityCore Changelog

## [1201.14.7]

### Fixed
- Release build: GitHub Actions now resolves pinned KubeJS, Rhino and Architectury compile dependencies from their official Maven repositories, so the published JAR includes all seven classes required by the KubeJS integration without relying on a local `libs/` directory. A missing dependency now fails the build instead of silently excluding the integration sources, and the workflow verifies that these classes are packaged before creating the Release. Use `1201.14.7` instead of the `1201.14.6` release JAR, which lacked the KubeJS integration.

### Documentation
- The GitHub Packages dependency example now uses `1201.14.7`; this fix has not been uploaded to Modrinth, so its example stays on the currently available `1201.14.5`.

## [1201.14.6]

### Fixed
- Reload and registry layering: `/raritycore reload` and datapack `/reload` now rebuild the effective result as datapack < auto-calculated < manual `FinalRarity.json`; deleted or changed entries and old registrations no longer survive across reloads or world changes. Auto-rarity loading no longer clears the manual batch queue, all files under the `FinalRarity.json` folder take effect, and online clients receive the new rarities after a datapack reload without rejoining.
- Caching and sync: applying an incremental sync now invalidates the affected caches immediately, so other players no longer keep seeing stale rarities. Auto-calculation, manual registration and reload sync requests no longer touch server data from network threads, and the reload progress callback no longer uses `Thread.sleep`.
- Style write-back: saving `RarityStyle.json` writes only the explicitly specified per-level fields, preserving untouched `tooltip`/`star`/`border` configuration and inheritance; per-level setters and multi-field `setStyle` patches no longer overwrite each other; hot style paths reuse cached values.
- NBT rules: datapack and local rules load through one path while keeping local priority; `range` accepts every numeric tag type; `equals` distinguishes numbers from strings; exact structure matching now actually applies; concurrent rule-table updates no longer lose refreshes.
- Rendering: container slots and the hotbar no longer draw a duplicate border, and solid borders no longer cover the item, count or durability bar; name colour follows each level's configuration while preserving the item's original name styling; with the Iron's Spells display switch off, border, tooltip and name colour fall back consistently without changing server-side rarity resolution.
- Commands and export: registering or setting rarity rejects 0 and negative values; a corrupt `FinalRarity.json` is backed up as `.corrupt-*` before the command fails, leaving the original untouched; `/raritycore-client reload` is a client-only command requiring no OP; `export rarity` supports level 8 and `export all` exports only the effective manual layer (datapack and manual entries, without auto, Tag or vanilla mappings).
- Public API: `registerRarities` sends an incremental sync for the batch; every `syncToClients` call bumps the revision and forces a full sync; `getRegistryMap` returns an immutable snapshot; `getLocalizedTooltip` is client-only.
- KubeJS: the `rarityChanged`, `rarityQuery` and `rarityTooltip` events are now dispatched through real Forge event bridges; a lowercase `raritycore` binding and documented aliases `registerRarity`, `unregisterRarity`, `getRarityColor`, `getRarityTexture`, `isLevelTooltipEnabled` and `isLevelRendererEnabled` are available; bridge classes are not loaded when KubeJS is absent.
- Multiplayer (protocol `1.3.0`): `noRarity.defaultRarity` follows the server's full-snapshot value and returns to the local value on disconnect; full and incremental packets carry the session epoch and revision, stale snapshots are ignored; a client whose incremental apply fails requests a throttled full recovery; disconnect clears edit state, panel position, caches and the sync baseline. Old-protocol clients are rejected.
- Release: the workflow verifies that the tag matches `mod_version` and allows manual dispatch only from `1.20.1-forge`; builds pin `SOURCE_DATE_EPOCH` so the same commit yields the same jar; the Release and artifact both include `sha256sums.txt`.

### Documentation
- README dependency examples now use `1201.14.6` and the 1.21.1 dependency section is gone; the Wiki pages for the API, KubeJS, style configuration and compatibility match the current implementation.

## [1201.14.5]

### Fixed
- Fixed a false "invalid or corrupted save data" error that could appear when re-entering a save after a normal exit without restarting the game; the save can now be re-entered normally
- Fixed auto rarity calculation, incremental sync and network retries carrying stale state from the previous session after leaving and re-entering a world; every world entry now starts from a clean state

## [1201.14.4]

### Fixed
- Fixed new data never being pushed to clients after `/raritycore reload`: `NetworkRetryManager` dispatched packets with `channel instanceof IncrementalSyncPacket` / `instanceof RaritySyncPacket`, but the arguments are actually `IncrementalSyncPacket.INSTANCE` / `RaritySyncPacket.INSTANCE`, whose declared type is `SimpleChannel` — unrelated to the packet classes. Both checks were therefore always false and the method always returned `false`, so no packet was ever sent. Callers discarded the return value and the "sent successfully" log only fired on a retry, so the failure was completely silent. The impact went beyond hand-written configs: **all 75 bundled datapack JSONs (74 mods) are loaded by `RarityDataLoader` via `RarityRegistry.register(item, rarity, false)` into the datapack layer (individual registrations do not sync); the reload flow then explicitly pushes them with `syncRarityToClientsWithRetry`**, so they were affected by the same dispatch bug
  - The channel argument is now used directly instead of being type-checked, success is judged by the return value rather than "no exception was thrown", and failures retry per-player (only the players that actually failed) with an error logged when all attempts are exhausted
- Fixed the per-level `tooltip` block being lost when `RarityStyle.json` is written: the `rarities` loop in `buildCurrentConfigJson` only wrote `color`, `itemNameColor` and `border` and **never wrote `tooltip`**, even though `parseLevelOverride` reads it. As a result every save (including those triggered by `setTooltipContent` / `setStarMode` / `setStarRepeatChar` and their KubeJS bindings) erased that block from the file: setter changes were lost on restart and hand-written per-level tooltip/star config could never be read back
  - In the same loop `border` was written with all four fields unconditionally, so on reload `parseBorder` marked them all as explicitly specified — **"unspecified means inherit from the lower level" silently stopped working after the first save**. Per-level `border.fallback` was never written either
  - Two new helpers, `writeBorder` / `writeTooltip`, now write only the fields marked `*Specified`; the `defaults` block is still written in full since it is the single source of default values
- Fixed the batch sync buffer **silently dropping change operations** under backlog: `SyncBatchManager.addOperation` returned `true` without enqueueing once the pending count reached 1000. The "send immediately" promised by the comment only happened if callers honoured the return value, and every caller ignored it — so operations past the threshold were dropped until the next login or reload
  - Operations are now always enqueued and the threshold merely requests an immediate flush; the constant was renamed from `MAX_PENDING_OPERATIONS` to `URGENT_FLUSH_THRESHOLD`, which reflects what it always was
  - The three change registrations in `RarityRegistry` now go through a shared `enqueueChange`, which calls `DelayedSyncManager.flushPendingOperations()` when a flush is requested (that method only submits to a single-threaded executor — it does not block and cannot re-enter the batch lock)
- Fixed the Iron's Spellbooks switch causing **the server and client to compute different rarities**: `RarityRegistry.checkIronSpellbooksRarity` read `ClientConfigManager.isEnableIronSpellsAdapter()` during rarity resolution, but that key lives in the per-installation `config/raritycore/client.json`. In multiplayer, a server admin disabling their own copy (while investigating issue #14) made the server skip the Iron's Spellbooks branch while clients still took it, producing different results for the same item with no way for users to align them
  - The switch is now explicitly a **client-side display switch**: both sides resolve spell level identically, and disabling it only means "do not display locally". Public API (`RarityCoreAPI.getRarity()` and friends) still returns the true resolved value, so integration mods and KubeJS see identical data on either side
  - Compatibility adapter initialization is no longer gated on that switch (`CompatibilityManager`) — otherwise the side that disabled it would not even initialize the adapter and would resolve nothing, which is worse
  - Added `client.IronSpellsDisplaySwitch` as the single home for the switch; when it is on (the default) it returns on the first check, so the rendering hot path pays nothing. When off, the spell-level-derived rarity is replaced by a fallback value (ID cache → no-rarity default), and this applies to all three rendering paths: border, tooltip and name colour
  - Note: with the switch off, items that have no rarity source at all can still display differently if the client's `defaults.noRarity.defaultRarity` differs from the server's (that fallback comes from the per-installation `RarityStyle.json`). This is deliberate in this release; it can be moved to a server-authoritative source if desired
- Fixed Apotheosis and Iron's Spellbooks items always rendering at the lowest tier in the **border path**: `DualCacheManager` deliberately reports a miss for these items (to force live computation), and `ItemBorderRenderer` fell straight back to `defaults.noRarity.defaultRarity` on a miss. It now consults the per-item ID cache first and only then the default
- Fixed the Iron's Spellbooks display switch not taking effect in the **tooltip path**: that path passed the already-resolved rarity as the fallback value, but for an Iron's Spellbooks item that value *is* the spell-level-derived one, so the switch returned it unchanged and had no effect on that path (the border and name-colour paths pass `null` and were unaffected). All paths now pass `null` and let the switch resolve the fallback itself

### Other
- `ClientConfigManager` class documentation now states its role as **pure client-side display configuration**: its switches may only affect local display and must not take part in rarity resolution

## [1201.14.3]

### Fixed
- Fixed config options in `client.json` being silently deleted, which made manually added switches ineffective: the V14 migration routine `handleLegacyFiles()` rewrote the whole file as "`enableCacheSystem` only", wiping every other key (including the `enableIronSpellsAdapter` option added in 1201.14.1) on each startup and also swallowing keys added by hand, so the dynamic spell-level mapping of Iron's Spells could never be turned off
  - The routine now removes only the two dead keys `enableItemBorderRendering` and `enableTooltipInsert` (no remaining readers, identical defaults) and leaves every other key in the file — mod switches and user-defined keys alike — untouched
  - Initialization order is now "clean legacy keys → load RarityStyle → reload client config", so a newly added switch takes effect on the same startup
- Fixed `client.json` files generated by older versions missing newly added options: missing known keys are now written back with their default values on load, with a log entry, while everything else in the file is preserved. Existing installations no longer have to edit the config by hand to see the switch, and values the user set explicitly are never overwritten

## [1201.14.2]

### Fixed
- Fixed NBT matching rules becoming inactive after restarting the client or re-entering a world: the rule sync packet stringified numeric and boolean `equals` values, so values such as `1` or `true` could no longer match vanilla `ByteTag` storage (`getAsString()` returns `1b`/`0b`) on the client. The packet now preserves the original value types, and packets in the old stringified format are still tolerated and match correctly (no reconnect required)
- Equality comparison is now type-aware: numeric conditions only compare against numeric tags (so a numeric expectation can no longer match the text of a string tag), and boolean conditions accept both `1b`/`0b` and `1`/`0`

### Diagnostics
- `EqualsCondition` now logs each comparison in debug mode (path, actual tag type and content, expected type and value, result) to make "why does my rule not apply" diagnosable

### Network
- Protocol version raised to `1.2.0` (condition value typing in the sync packet changed). Multiplayer requires both server and client on 1201.14.2 or later; mismatched versions are rejected

## [1201.14.1] - 2026-08-10

### Added
- Edit-mode panel can now be dragged with the mouse (position is not persisted; resets on restart)
- Added FTB Library item border rendering compatibility (Mixin + compatibility manager registration)
- Added `enableIronSpellsAdapter` config option to disable Iron Spells rarity integration (issue #14)

### Fixed
- Fixed broken rendering integration with Refined Storage
- Fixed collapsible panel click accidentally triggering mode switch; restored right-click editing of item slots
- Fixed dragging outside the panel causing unintended panel movement (added press-guard inside the panel)
- Panel position is now clamped during rendering to keep it within the screen bounds

### Build & Other
- Updated build and release workflow with version parsing and publishing support
- Updated .gitignore to exclude new build files
