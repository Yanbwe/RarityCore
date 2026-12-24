# RarityCore 更新日志

## [1201.14.7]

### 修复
- 发布构建：GitHub Actions 现在从官方 Maven 仓库解析固定版本的 KubeJS、Rhino 与 Architectury 编译依赖，发布的 JAR 完整包含 KubeJS 联动所需的 7 个类，不再依赖本机的 `libs/` 目录。缺少依赖时构建会直接失败，不再静默排除联动源码；工作流也会在创建 Release 前核验这些类已打入 JAR。请使用 `1201.14.7` 替代缺少 KubeJS 联动的 `1201.14.6` 发布包。

### 文档
- GitHub Packages 依赖示例更新为 `1201.14.7`；Modrinth 尚未上传此修复版，其示例继续使用当前可用的 `1201.14.5`。

## [1201.14.6]

### 修复
- 重载与注册表分层：`/raritycore reload` 与数据包 `/reload` 现在按“数据包 < 自动计算 < 手动 `FinalRarity.json`”重建有效结果；删除、改值、切换世界或重载数据包后不再残留旧注册。自动计算配置不再清空手工批处理，`FinalRarity.json` 目录中的文件均能生效；数据包重载后在线客户端无需重进即可获得最新稀有度。
- 缓存与同步：增量同步应用后立即失效相关缓存，其他玩家不再长期看到旧稀有度；自动计算、手动注册与重载后的同步请求不再从网络线程访问服务端数据，重载进度回调也不再使用 `Thread.sleep`。
- 样式配置写回：`RarityStyle.json` 保存时只写入显式指定的逐级字段，保留未修改的 `tooltip`/`star`/`border` 配置和继承关系；逐级 setter 与 `setStyle` 多字段补丁不再互相覆盖；样式热路径复用缓存。
- NBT 规则：数据包与本地规则统一加载并保留本地优先级；`range` 条件接受所有数值标签类型；`equals` 区分数值与字符串；精确结构匹配实际生效；规则表并发更新不再丢失刷新。
- 渲染：容器槽与快捷栏不再重复绘制边框，实心边框不再遮挡物品、数量和耐久条；名称颜色按各等级配置生效并保留物品原名样式；铁魔法显示开关关闭时边框、工具提示与名称颜色一致回退，且不再影响服务端稀有度解析。
- 命令与导出：注册或设置稀有度会拒绝 0 与负数；损坏的 `FinalRarity.json` 会先备份为 `.corrupt-*`，命令失败且不覆盖原文件；`/raritycore-client reload` 改为纯客户端命令，无需 OP；`export rarity` 支持 8 级，`export all` 只导出有效的手动层（数据包与手工配置，不含自动计算、Tag 与原版映射）。
- 公共 API：`registerRarities` 批量注册会向客户端发送增量同步；`syncToClients` 每次调用递增版本并强制全量同步；`getRegistryMap` 返回不可变快照；`getLocalizedTooltip` 仅客户端可用。
- KubeJS：`rarityChanged`、`rarityQuery`、`rarityTooltip` 三个事件现在由 Forge 事件实际桥接派发；新增 `raritycore` 小写绑定，并提供 `registerRarity`、`unregisterRarity`、`getRarityColor`、`getRarityTexture`、`isLevelTooltipEnabled`、`isLevelRendererEnabled` 等文档别名；未安装 KubeJS 时不会加载桥接类。
- 多人游戏（协议 `1.3.0`）：`noRarity.defaultRarity` 以服务端全量同步值为准，断线后恢复本地值；全量/增量包携带会话 epoch 与 revision，过期快照被忽略；增量应用失败时客户端限流请求全量恢复；断线清理编辑状态、面板位置、缓存与同步基线。旧协议客户端连接会被拒绝。
- 发布：工作流校验 tag 与 `mod_version` 一致，仅允许从 `1.20.1-forge` 手动触发；构建使用固定 `SOURCE_DATE_EPOCH`，同一提交可复现同一 jar；Release 与 artifact 同时包含 `sha256sums.txt`。

### 文档
- README 依赖示例更新为 `1201.14.6`，移除 1.21.1 依赖段；Wiki 的 API、KubeJS、样式配置与兼容性说明已与当前实现对齐。

## [1201.14.5]

### 修复
- 修复正常退出存档后、不重启游戏再次进入时可能提示存档数据无效或损坏的问题；现在退出后可以正常重新进入
- 修复退出世界后再次进入时，自动稀有度计算、增量同步和网络重试可能沿用上一次会话的状态而失效的问题；每次进入世界都会从干净状态开始

## [1201.14.4]

### 修复
- 修复 `/raritycore reload` 之后新数据从不推送给客户端的问题：`NetworkRetryManager` 用 `channel instanceof IncrementalSyncPacket` / `instanceof RaritySyncPacket` 分派发送，但形参实为 `IncrementalSyncPacket.INSTANCE`／`RaritySyncPacket.INSTANCE`，其声明类型是 `SimpleChannel`，与包类没有任何继承关系，两个判断恒为假、方法恒返回 `false`（发送从未发生）。而调用方丢弃了返回值、"发送成功"日志又只在重试时打印，因此失败完全静默。后果不只是用户手写配置不生效——**75 个内置数据包 JSON（含 74 个模组）由 `RarityDataLoader` 以 `RarityRegistry.register(item, rarity, false)` 写入数据包层（单条注册不触发同步），随后由 reload 流程调用 `syncRarityToClientsWithRetry` 显式全量推送**，因此同样受发送分派 bug 影响
  - 现在直接用通道形参发送，不再做无意义的类型判断；成功判定改为依据返回值而非"没有抛异常"，失败会真正重试并按玩家粒度只重试失败者，全失败时记录 error
- 修复 `RarityStyle.json` 写盘时丢失逐级 `tooltip` 段的问题：`buildCurrentConfigJson` 的 `rarities` 循环只写出 `color`、`itemNameColor`、`border` 三个键，**从不写 `tooltip`**，而 `parseLevelOverride` 会读取它。于是任何一次保存（含 `setTooltipContent` / `setStarMode` / `setStarRepeatChar` 及 KubeJS 同名绑定触发的写盘）都会把该段从文件里抹掉，setter 改动重启即失，用户手写的逐级 tooltip/star 配置也永久读不回来
  - 同一处 `border` 原本无条件写全 4 个字段，重载时 `parseBorder` 把它们全部标记为"显式指定"，导致**"未指定即向低等级继承"在首次保存后永久失效**；逐级 `border.fallback` 也从不被写出
  - 现在新增 `writeBorder` / `writeTooltip`，按 `*Specified` 标记只写显式指定的字段；`defaults` 段仍完整写出（它是全量默认值的唯一来源）
- 修复批量同步缓冲区在积压时**静默丢弃变更操作**的问题：`SyncBatchManager.addOperation` 在待处理数达到 1000 时直接 `return true` 而不入队，注释里的"立即发送"需要调用方响应返回值才会发生，而所有调用方都忽略了它——超阈值的操作被丢弃，只有下次登录或 reload 才会补上
  - 现在始终入队，阈值到达时通过返回值请求调用方立即排空；常量由 `MAX_PENDING_OPERATIONS` 更名为 `URGENT_FLUSH_THRESHOLD`（它从来不是丢弃上限）
  - `RarityRegistry` 的三处变更登记改为经统一的 `enqueueChange` 入队，收到排空请求时调用 `DelayedSyncManager.flushPendingOperations()`（该方法只向单线程执行器提交任务，不阻塞、也不会与批量锁重入）
- 修复铁魔法（Iron's Spells）开关导致**服务端与客户端算出不同稀有度**的问题：`RarityRegistry.checkIronSpellbooksRarity` 在稀有度解析阶段读取 `ClientConfigManager.isEnableIronSpellsAdapter()`，而该键位于各端独立的 `config/raritycore/client.json`。多人游戏下服务器管理员为排查 issue #14 关掉自己那份，就会使服务端跳过铁魔法分支、客户端仍走该分支，同一物品两边结果不一致，且用户没有任何手段对齐
  - 该开关现明确定义为**纯客户端显示开关**：解析链两端一致地按法术等级解析，关闭仅表示本地不显示；对外 API（`RarityCoreAPI.getRarity()` 等）返回的仍是真实解析结果，联动模组与 KubeJS 在任一端拿到的数据一致
  - 兼容适配器初始化不再受该开关控制（`CompatibilityManager`）——否则关掉开关的一侧根本不初始化适配器，反而解析不出铁魔法
  - 新增 `client.IronSpellsDisplaySwitch` 作为该开关的唯一归属地；开关开启（默认）时第一道判断即返回，渲染热路径零额外开销。关闭时把法术等级派生的稀有度替换为回退值（ID 缓存 → 无稀有度默认值），边框、工具提示、名称颜色三条渲染链路均生效
  - 注意：该开关关闭后，若客户端的 `defaults.noRarity.defaultRarity` 与服务端不同，无任何稀有度来源的物品仍可能出现显示差异（该回退值取自各端独立的 `RarityStyle.json`）。此为本版本有意保留的行为，如需可改为服务端权威来源
- 修复神化与铁魔法物品在**边框渲染路径**上一律显示最低档的问题：这两类物品会被 `DualCacheManager` 主动判为未命中（以强制实时计算），而 `ItemBorderRenderer` 在未命中时直接退到 `defaults.noRarity.defaultRarity`。现在先按物品查 ID 缓存，取不到才用默认值
- 修复铁魔法显示开关在**工具提示路径**上不生效的问题：该路径把"已解析出的稀有度"当作回退值传给开关，而对铁魔法物品而言这个值恰恰就是法术等级派生值，开关关闭时会原样返回它，等于该条链路开关失效（边框与名称颜色路径传 `null`，不受影响）。现在统一传 `null`，由开关自行解析回退值

### 其他
- `ClientConfigManager` 类文档明确其"纯客户端显示配置"定位：其中的开关只能影响本地显示，不得参与稀有度解析

## [1201.14.3]

### 修复
- 修复 `client.json` 中的配置项被静默删除、导致手动添加的开关不生效的问题：V14 迁移逻辑 `handleLegacyFiles()` 会把该文件整体重写为"仅含 `enableCacheSystem`"，其余键（包括 1201.14.1 新增的 `enableIronSpellsAdapter`）每次启动都被清除，用户手动添加也会被吞掉，因此铁魔法的法术等级动态映射始终无法关闭
  - 现在改为定向剔除，只移除 `enableItemBorderRendering`、`enableTooltipInsert` 两个已无读取方且默认值一致的死键，文件中其余任何键（本模组开关与用户自定义键）一律原样保留
  - 加载顺序调整为「先清理旧键 → 加载 RarityStyle → 重新加载客户端配置」，补入的开关当次启动即生效
- 修复旧版本生成的 `client.json` 缺少新增配置项的问题：加载时会把缺失的已知键按默认值补入文件并记录日志（原文件其余内容保留），存量安装无需手动改配置即可看到开关；用户已显式设置的值不会被覆盖

## [1201.14.2]

### 修复
- 修复 NBT 匹配规则在重启客户端或重进存档后失效的问题：规则同步包把等值条件的数值/布尔值统一转成字符串，导致 `equals` 条件中的数值（如 `1`）与布尔（如 `true`）在客户端无法匹配原版 `ByteTag`（`getAsString()` 为 `1b`/`0b`）等标签；现在同步包保留原始类型，且旧格式数据包也能被容错匹配（无需重连即可自愈）
- 等值比较新增类型判定：数值条件仅与数值型标签比较（避免数字型期望值误匹配字符串标签内容），布尔条件兼容 `1b`/`0b` 与原版标志位存储形式

### 诊断
- `EqualsCondition` 新增比较过程 debug 日志（路径、实际标签类型与内容、期望值类型与值、匹配结果），便于排查规则为何不生效

### 网络
- 协议版本提升至 `1.2.0`（同步包条件值类型语义变更）。多人游戏需服务端与客户端均为 1201.14.2 及以上，版本不一致会被拒绝连接

## [1201.14.1] - 2026-08-10

### 新增
- 编辑模式面板支持鼠标拖拽移动（位置不持久化，重启后复位）
- 新增 FTB Library 物品边框渲染兼容（Mixin + 兼容管理器登记）
- 新增 `enableIronSpellsAdapter` 配置开关，可禁用铁魔法（Iron Spells）稀有度联动（issue #14）

### 修复
- 修复与精致存储（Refined Storage）的渲染联动失效
- 修复编辑模式折叠面板点击误触发模式切换，恢复右键物品槽编辑
- 修复面板外按下拖动时误触面板移动（增加面板内按下守卫）
- 渲染时钳制面板位置，避免面板拖出屏幕边界

### 构建与其他
- 更新构建和发布工作流，添加版本解析与发布功能
- 更新 .gitignore 以排除新增构建文件
