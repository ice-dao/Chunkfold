[README.md](https://github.com/user-attachments/files/37081970/README.md)
# Chunkfold
一种节约存档体积的Minecraft Java 存档存储引擎

*本插件主要为地形师及其相关工作者开发，旨在减少过大存档带来的诸多不便。更多阐述见本页末*

Minecraft Java 存档存储引擎（自研格式，不再兼容原版运行时；原版 `.mca` 只作为显式导出目标）。
v1 目标版本锁定 **1.21.1（DataVersion 3955）**，先只做 **Fabric**。许可证 MIT。

预编译 mod jar：`dist/chunkfold-0.1.0-fabric-1.21.1.jar`（Fabric 1.21.1，JDK 21；`cd fabric && gradle build` 会自动更新它）。

当前进度：**P0–P4 完成**（离线核心 + 扫描器 + 往返 harness + 存储引擎 + Fabric 1.21.1 接入 + 语义压缩层：剥光/高度图、zstd 世界字典（**默认启用、导入时自动训练**）、section 去重实验 + 地形差分：生成器指纹、regen 标记、启动强校验、seal）。

## 安装与使用（Fabric 1.21.1）

**需要**：Minecraft Java 1.21.1、Fabric Loader ≥ 0.16.0（Java 21）、Fabric API（0.116.19+1.21.1 已验证），以及 `dist/chunkfold-0.1.0-fabric-1.21.1.jar`（zstd native 已内嵌，无需额外库）。

**安装**

1. 把 `chunkfold-0.1.0-fabric-1.21.1.jar` 和 Fabric API 放进 `mods/`（单人放客户端 `.minecraft/mods/`；多人服放服务端 `mods/`，客户端不用装）。
2. 正常启动。此时**已有世界完全按原版运行**——只有世界下存在 `chunkfold/manifest.cfold` 才会接管存储。
3. 可选配置：`config/chunkfold.properties`（首次启动自动生成）
   `semanticFlags=light,heightmaps`、`trainDictionary=true`、`dictSizeKb=110`、`dictBudgetMb=64`、`dictSamples=4000`、`dictMinRawMb=8`；只在下次 `convert` 建库时生效，之后以 store manifest 为准。

**转换世界**

- 单人：进入存档，确保开启作弊（或「对局域网开放」时允许作弊，命令需要权限等级 2），先手动备份存档目录，再输入 `/chunkfold convert`。
- 服务器：控制台直接输入 `chunkfold convert`（聊天栏加 `/`），或 OP 执行；RCON 同样可用。
- 转换是**同步**的：期间服务器冻结（小世界不到 1 秒；几百 MB 的世界约十几秒到几十秒，含自动训练字典和重压）。完成后原版 `region/`、`entities/`、`poi/`（所有维度）整体移入 `<world>/chunkfold/backup/anvil-<时间戳>/`，此后世界数据只存在 `chunkfold/` 目录中。

**日常命令**（需权限等级 2 / OP）

| 命令 | 作用 |
|---|---|
| `/chunkfold status` | store 体积、存活记录数、语义开关、字典是否启用、各编码分布 |
| `/chunkfold verify` | 全帧 CRC 与解码校验，输出 PASS/FAIL |
| `/chunkfold export` | 把当前世界导出为完整原版目录 `<world>-export-<时间戳>/`（世界目录旁，含 `level.dat`、`data/`、`playerdata/` 与重建的 `region/`、`entities/`、`poi/`） |
| `/chunkfold convert` | 把尚未转换的原版世界转换为 chunkfold 存储（不可重复执行） |
| `/chunkfold diff status / enable / seal` | 可选地形差分（默认关闭，见 P4 一节；启用后版本/数据包/种子变动会被启动校验拦截，升级前先 `seal`） |

- 关闭世界/停服时**不会自动导出**原版副本；需要原版格式时手动 `/chunkfold export`。
- 导出/备份目录都在世界目录旁或 `chunkfold/backup/`，分别是离线回退和分享手段。

**回到原版 / 卸载**

1. 服务器运行中执行 `/chunkfold export`（确保先世界保存；命令内部会 `save-all` 再导出）。
2. 停服，把 `<world>-export-<时间戳>/` 重命名/替换成你的世界目录。
3. 从 `mods/` 移除 chunkfold jar，用原版或任意整合包打开导出后的世界即可（已实测纯原版 1.21.1 服务端可加载、保存并正常关服）。

**注意事项**

- **不要**在没有安装 chunkfold 的情况下直接启动已转换的世界：原版会找不到 `region/` 而重新生成新区块，并进一步写回。真发生了，从 `chunkfold/backup/anvil-*` 恢复 `.mca` 目录并删除/移走 `chunkfold/` 即可回到转换前。
- 与其它替换存储的 mod（Cesium、LinearReader、Intercooler、ChunkSqueeze、Hassium 等）不要同时安装，目前没有自动冲突检测。
- 转换前请备份存档；首次转换后会自动把原 `.mca` 移到 `chunkfold/backup/`，但那是最后一道保险，不是备份。
- 客户端不装也能连装了 chunkfold 的服务器；单人游戏由客户端内置服务端执行，因此必须装在客户端。
- 导出世界的 `level.dat` 原样复制，原版打开时可能提示缺少 fabric 数据包（`Missing data pack fabric / fabric-*`），无害。

## 目录

```
core/    纯 Java 21，无 MC / 加载器依赖
  nbt/    自有 NBT 编解码（modified UTF-8、全 tag 类型）、规范化编码与语义哈希
  anvil/  Anvil region 读写（zlib/gzip/none、外置 .mcc）；LZ4 仅识别报错
  scan/   字段清单扫描器与 Markdown / JSON 报告
  rt/     往返 harness：region -> 记录树 -> 重写 region -> 逐块语义哈希比对
  store/  存储引擎：追加式 pack 帧 + 双槽 manifest + CRC32C + 压实 + 校验/抢救 + zstd 字典
  sem/    语义规范化：剥光/剥高度图（派生数据重算）、section 内容寻址去重（实验性）、区块内容哈希
  world/  世界级转换/导出/比对（dimension id 命名、备份、导出重建 region、语义比对）、生成器指纹
cli/      命令行入口（scan / roundtrip / pack / unpack / verify / stats / doctor / compact / train-dict /
          bench / compare / world-convert / world-export）
libs/     zstd-jni-1.5.7-29.jar（Apache-2.0，随仓库提交，构建离线可用）
fabric/   Fabric 1.21.1 接入：Fabric Loom 1.10.5 / loader 0.16.14 / fabric-api 0.116.19+1.21.1 /
          Mojang 官方映射；mixin 接管 RegionFileStorage；/chunkfold 命令；内嵌 core 源码与 zstd-jni（JiJ）
```

## 构建

需要 JDK 21+（当前用 JDK 25 编译 `--release 21`），离线即可，依赖只有 `libs/zstd-jni-*.jar`：

```
bash build.sh            # 编译 + 跑 32 个自测 + 打 build/libs/chunkfold-cli.jar（fat jar，含 zstd 与各平台 native）
bash build.sh --skip-tests

# Fabric mod（需要 JDK 21；本机 gradle 位于 D:/ai/workbuddy-workspace/tools/gradle-8.14.3）
cd fabric
JAVA_HOME=<jdk21> <gradle> build          # -> build/libs/chunkfold-0.1.0.jar（含 build/chunkfold.refmap.json）
JAVA_HOME=<jdk21> <gradle> runServer      # 开发服务器，run/ 目录（eula.txt、server.properties 自行准备）
```

## 用法

```
# P0
bash chunkfold.sh scan <worldDir> [--out report.md] [--json stats.json] [--limit N] [--only <fileRegex>]
bash chunkfold.sh roundtrip <regionDir> [--out dir] [--limit N] [--only <fileRegex>] [--keep]

# P1 存储
bash chunkfold.sh pack <regionDir> <storeDir> [--dim overworld] [--kind region] [--codec zstd|zlib|raw]
                      [--level N] [--pack-size MB] [--only <fileRegex>] [--limit N]
                      [--flags none|dedup,light,heightmaps|all]
                      [--no-dict] [--dict-size KB] [--dict-budget MB] [--dict-samples N] [--dict-min-raw MB]
bash chunkfold.sh unpack <storeDir> <outRegionDir> [--dim overworld] [--kind region] [--verify-against <regionDir>]
bash chunkfold.sh verify <storeDir>
bash chunkfold.sh stats <storeDir>
bash chunkfold.sh doctor <storeDir> [--repair <newStoreDir>]
bash chunkfold.sh compact <storeDir> [--level N]
bash chunkfold.sh train-dict <storeDir> [--size KB] [--budget MB] [--samples N]
bash chunkfold.sh diff-status <worldDir> [--extra <platformExtra>]
bash chunkfold.sh bench <regionDir> [--limit N] [--only <fileRegex>]
```

## P1 包格式 v1

- 目录：`manifest.cfold` + `data-000001.pack` 追加段（默认 64 MB 轮转）。
- 帧：40 字节头（magic/type/codec/version、keyLen/rawLen/storedLen、timestamp、payloadCrc、headerCrc，CRC32C）+ UTF-8 key + 压缩载荷；type 1=PUT、2=DELETE，按（pack 序号, 帧偏移）排序，后写胜出。
- manifest：8192 字节双槽（magic、格式版本、seq、长度、payloadCrc、headerCrc），交替写入并 fsync；记录 store 配置、activePack 和每个 pack 的 checkpoint 偏移。
- 打开：从 0 开始只读帧头重建内存索引；checkpoint 之前的帧直接信任，checkpoint 之后的尾部帧逐个校验 payload CRC，遇到坏帧/半帧截断到最后一个有效帧。manifest 缺失或损坏时从 pack 文件全量校验重建。孤儿 pack 自动删除。
- 压实：`compact` 把存活记录用冷编码（默认 zstd-19）写进新 pack，原子切 manifest，删除旧 pack。
- 编码 id：0=raw、1=zlib、2=zstd、3=zstd-dict（P3）；帧头 flags 位（P3）：bit0 = 语义归一化载荷。

## P1 实测（`泰拉诺瓦/region`，1.21.10 / DataVersion 4556，134,273 区块）

| 项目 | 结果 |
|---|---|
| 原版 `.mca` | 598.87 MB |
| `pack`（zstd-3） | **237.74 MB**（raw 1931.75 MB 的 8.13x，比 .mca 小 2.52x），134,273 条，7.6 s，253.9 MB/s raw |
| `verify` | 134,273 帧，badFrames=0，3.1 s |
| `stats` / 打开重建索引 | 1.44 s（134,273 条） |
| `unpack --verify-against` | 157 个 region、134,273 块，mismatches/missing/extra 全 0，45.8 s（含重算哈希比对） |
| `compact --level 19` | 237.74 → **203.11 MB**（再省 14.6%，raw 的 9.51x，比 .mca 小 2.95x），耗时 5 分 59 秒（约 5.4 MB/s raw） |
| 压实后 `verify` / `unpack --verify-against` | 全 PASS，0 差异 |
| `doctor` 破坏测试（把压实后单个 pack 中点 1 字节翻转） | 报 1 个坏帧（payload CRC mismatch，key=`overworld/region/215/2`）；`--repair` 复制 134,272 条、仅 1 条坏记录丢失，修复库 `verify` PASS，7 s |

`bench --limit 4000`（前 4000 块样本，偏简单）：zlib-6 1.82 MB / 165.7 MB·s⁻¹，zstd-3 1.86 MB / 726 MB·s⁻¹，zstd-9 1.80 MB / 331 MB·s⁻¹，zstd-19 1.77 MB / 6.3 MB·s⁻¹。样本代表性有限，压缩率结论以全量 `pack`/`compact` 为准。

## P1 已知限制

- checkpoint 之前的帧在 `open()` 时不再重校验（信任 manifest）；要全量校验用 `verify`/`doctor`。被破坏的已 flush 记录在读取时才会报 CRC 失败（`get` 抛错），`doctor --repair` 可救回其余全部记录。
- `doctor --repair` 会把源库的破损尾部截断后再复制（会改动源库）。
- 压实用 zstd-19 很慢（全量 6 分钟），默认冷级别写在 manifest 里，可按需用 `compact --level` 降低。
- 单 pack 是单点失败域（压实后只有 1 个 pack）；P2 再考虑压实分片或冗余。
- 语料是 1.21.10 而非 v1 目标的 1.21.1；LZ4 区域压缩未实现；`.mcc` 写入无真实样本验证。
- 记录只存整块原始 NBT；`entities`/`poi` 文件夹、section 去重、光照剥离、字典训练、地形差分都未开始（`pack` 已支持 `--kind`/`--dim` 写入不同命名空间，但全量验证只用过 `overworld/region`）。

## Fabric 接入（P2，目标 1.21.1）

### 做了什么

- **存储接管**：mixin `RegionFileStorage`（1.21.1 里 `IOWorker` 只用它做真实 I/O，chunk/entities/poi/所有维度都会经过它）：
  `read` / `scanChunk` / `write`（tag 为 null 即删除）/ `flush` / `close` 全部在 HEAD 处拦截，转给 `ChunkStore`。
  仅当 `<world>/chunkfold/manifest.cfold` 存在时生效，未转换的世界完全走原版；客户端不需要装，单人/服务端通用。
  key = `dimId/kind/x/z`，dimId 取 `info.dimension().location()`（`minecraft:overworld` 等），kind 取 region 文件夹名。
  每次读写做一次 `NbtIo.read/write` 与自有 NBT 字节互转（无重编码语义变化）。
- **命令**（需要 OP/权限 2）：`/chunkfold status`、`/chunkfold convert`、`/chunkfold export`、`/chunkfold verify`。
  `convert`：`saveEverything(force)` → 关掉所有 `RegionFileStorage` 的已缓存 `RegionFile`（含清空 cache）→ 同步转换（暂停服务器，
  后台线程另开需处理并发写，留到后续）→ 激活会话；原 `.mca` 目录整体移到 `chunkfold/backup/anvil-<时间戳>/`。
  `export`（默认关闭自动导出，只由命令触发）：先保存并 flush store，再导出到世界目录旁的 `<world名>-export-<时间戳>/`，
  跳过 `session.lock`，失败时清理半成品目录。
- **会话管理**：`StoreManager` 按 region 文件夹路径缓存 `StoreSession`（同一世界所有存储共用同一个 `ChunkStore`），
  `SERVER_STOPPED` 时统一 flush 并关闭；`StorageRegistry` 记录所有 `RegionFileStorage` 实例用于转换前清理缓存。

### 端到端实测（真实 1.21.1 专服，Loom `runServer`，世界为新生成）

1. 不带存档启动 Fabric 服务端：正常生成原版世界（mod 生效但不拦截未转换世界）。
2. RCON `chunkfold convert`：54 条记录（主世界 region 49 + entities 5），raw 3.68 MB → store 0.60 MB，73 ms；
   原 `region/`、`entities/` 移入 `chunkfold/backup/anvil-20270101-213609/`。
3. `chunkfold status` / `chunkfold verify`：54 条、1 个 pack、0.60 MB、verify PASS；`save-all flush` 后仍 54 条。
4. **重启服务端（已转换世界，无 region/ 目录）**：`Done (1.303s)`，日志打印 `chunkfold: world ... uses the chunkfold store`，
   无异常；启动期间新生成/保存的区块全部写入 store：846 条存活记录（876 个 PUT 帧，含重复保存），
   主世界/下界/末地/entities/poi 均无 `.mca` 生成。
5. `chunkfold export`：846 块 → 7 个 region 文件（`region/` 4 个、`entities/` 3 个），另外复制 5 个文件，196 ms。
6. `verify`：876 帧、0 坏帧 PASS。`compare` 原备份 vs 导出：
   主世界 49/49 块语义一致、0 mismatch、0 时间戳差异（多出的 792 块是重启后新生成的）；`entities` 5/5 一致。
7. **纯原版 1.21.1 服务端**（独立下载的 `server.jar`，未装任何 mod）加载导出世界：
   `Done (0.966s)`，`save-all flush`、`stop` 正常，日志 0 ERROR / 0 Exception。

### 已知限制与后续

- 导出世界的 `level.dat` 原样复制，原版启动会 WARN `Missing data pack fabric / fabric-*`（无害，后续可在导出时清理 `DataPacks` 列表）。
- `convert` / `export` 同步执行会冻结服务器（小世界 <1s）；大世界迁移到后台线程并做在线一致性处理是下一步。
- 运行时写入的 chunk 时间戳取当前秒；原样保留实体/POI 等其它 region 目录语义靠 `kind`（region/entities/poi）。
- 没有与其它存储替换 mod（Cesium、LinearReader 等）的冲突检测；没有 `.mca` 防误开保护（用原版打开已转换世界会重新生成 `region/`）。
- 导出的 `region/` 用 zlib 重写（体积大于 store，与 P1 的 `unpack` 相同）。
- 端到端测试只覆盖默认生成的新世界（846 块），未在大型/模组世界做性能测量。

## 语义压缩层（P3）

### 做了什么

- **`core/sem/ChunkSem`**：对区块 NBT 做规范化，entities/poi 等其他记录原样通过：
  - `light`（bit 2）：删除每个 section 的 SkyLight/BlockLight，`isLightOn=0`，游戏加载时由光照引擎重新计算。
  - `heightmaps`（bit 4）：删除 `Heightmaps`，1.21.1 `ChunkSerializer.read` 对缺失的高度图调用 `Heightmap.primeHeightmaps` 重算（已用 javap 核对字节码）。
  - `dedup`（bit 1，**实验性、默认关闭**）：section 规范化后 SHA-256 内容寻址，存为 `#sec/<hash>` 独立帧，区块记录中换成 `=ref` 桩；`compact` 会 GC 不再被引用的 blob。
- 变换在 `ChunkStore.put/get` 内透明完成（帧 flags 标记、读取时还原、缺失 blob 显式报错），Fabric mixin、导出器无需改动。
- **zstd 字典**：`train-dict` 从存活载荷均匀抽样训练字典（默认 110 KB，写入 `dict.bin`，sha 记入 manifest，编码 id 3）；字典对一个 store 固定，缺失或校验不符拒绝打开；`compact` 用字典重压全部记录（详见下节：导入时默认自动训练）。
- CLI：`pack --flags`、`stats` 语义统计、`train-dict`、`compare --strip ...`、`unpack --verify-against` 自动按 store 的剥离开关比对、`world-convert --flags`。
- Fabric：`config/chunkfold.properties` 的 `semanticFlags`（默认 `light,heightmaps`；首次启动自动生成），仅在转换时生效，之后以 store manifest 为准。
- 自测 19 → **24**（新增：去重无损往返、剥离语义等价、字典+压实 GC、缺失 blob 显式失败、flags 解析）。

### 实测（`泰拉诺瓦/region`，134,273 区块，原版 `.mca` 598.87 MB）

| 组合 | 存储 | 相对 `.mca` | 耗时 |
|---|---|---|---|
| P1 基线 zstd-3 | 237.74 MB | 2.52x | 8 s |
| 剥离 light+heightmaps，zstd-3 | 200.72 MB | 2.98x | 11 s |
| 剥离 + 字典 110 KB，zstd-3（压实） | 157.53 MB | 3.80x | 8 s |
| 剥离 + 字典，zstd-19（冷压实） | **117.08 MB** | **5.11x** | 3 分 31 秒 |
| 实验：仅 dedup，zstd-3 | 362.23 MB | 1.65x | 18 s |
| 实验：剥离 + dedup，zstd-3 | 313.50 MB | 1.91x | 17 s |

- 字典收益最大：剥离后再省 21.5%（200.72 → 157.53，level 3 即小于 P1 冷压的 203.11 MB），冷压实再省 25.7%（157.53 → 117.08）。
- **16³ section 内容寻址在本语料是净损失**（比只剥离大 56%）：去重只消除约 500 MB 重复 raw（多为空气/水等小体量均匀 section），而每区块约 24 个 64 字节哈希引用不可压缩（占主记录约一半，压缩后约 96 MB），加 39 万个独立 blob 帧头与独立压缩上下文，代价远大于收益。结论：默认关闭，`--flags dedup` 仅供实验。
- `verify` 0 坏帧；`unpack --verify-against`：157 region、134,273 块，按剥离掩码比对 0 差异、时间戳 0 差异（42.6 s）。

### Fabric 端到端（1.21.1 开发服务器，新世界）

1. `chunkfold convert`（flags=6）：54 条记录 3.67 MB → **0.44 MB**（P2 无 flags 时 0.60 MB）。
2. 停服重启到已转换世界：`Done (1.419 s)`，无异常；剥离光的区块由游戏重新点亮并保存，累计 846 条存活记录 / 861 个 PUT 帧。
3. `chunkfold export`：846 块 → 7 个 region 文件，199 ms；与原备份比对：主世界 49/49 一致（剥离掩码下 0 mismatch），entities 5/5 语义一致（时间戳随保存更新）。
4. 纯原版 1.21.1 `server.jar` 加载导出世界：`Done (1.199 s)`，`save-all flush`、`stop` 正常，0 ERROR / 0 Exception（仅 P2 已知的 fabric 数据包缺失 WARN）。

### 限制

- 字典训练后固定；更换需重建 store（未实现自动重训）。
- 剥离后每个区块首次加载需多算高度图与光照，CPU 开销未在大世界上量化。
- 去重未做进一步优化（如批量 blob 流、二进制引用），当前不启用。
- 建筑实体池、地形差分、`.wpack` 分发仍未做。

## 字典默认启用与导入自动训练（P4.1）

### 做了什么

- **`core/store/DictOptions`**：自动训练参数 `enabled=true`、`size=110 KB`、`sampleBudget=64 MB`、`maxSamples=4000`、`minRaw=8 MB`。`minRaw` 以下的小存档跳过训练（字典文件自身开销会大于收益），保证导入小世界不被拖累也不白付 110 KB。
- **导入流程（`WorldConverter` 与 CLI `pack`）**：
  1. 先完整导入所有记录（普通 zstd，保持快速与可失败保护）；
  2. 统计 store 存活 raw，达到 `minRaw` 时调用 `ChunkStore.trainDict`（从存活载荷均匀抽样，写入 `dict.bin` 并记 manifest `dictSha`）；
  3. 立即 `compact`（热级别，默认 zstd-3）把全部记录改写成 `zstd-dict`（codec id 3）帧；之后游戏运行时的所有新写入自动使用该字典（`putLocked` 检测 `dict != null`）。
  4. 训练或重压任一步失败都**只记日志/备注**，转换继续并返回已完成的普通 store；`WorldConverter.Result` 新增 `dictionaryTrained / dictBytes / dictSamples / dictionaryNote`，CLI 与 `/chunkfold convert` 都会打印结果。
- **CLI**：`pack` 与 `world-convert` 默认自动训练；`--no-dict` 关闭，`--dict-size / --dict-budget / --dict-samples / --dict-min-raw` 可调。`train-dict` 保留用于对旧 store 手动补训（仍只允许 store 创建后无字典时训练一次）。
- **Fabric**：`config/chunkfold.properties` 新增 `trainDictionary=true`、`dictSizeKb=110`、`dictBudgetMb=64`、`dictSamples=4000`、`dictMinRawMb=8`（旧配置缺键时取默认），`/chunkfold convert` 读取并传给转换器；`/chunkfold status` 已显示 `dictionary: yes/no` 与各编码统计。
- **自测 28 → 32**（新增：`dict_auto_train_on_convert`、`dict_skip_below_threshold`、`dict_disabled_by_option`、`dict_training_failure_nonfatal`）。

### 实测

**离线语料（`泰拉诺瓦/region`，134,273 块，`.mca` 598.87 MB，`--flags light,heightmaps`）**

```
chunkfold pack ... --flags light,heightmaps
dictionary trained: 112640 bytes from 4000 samples (35.59 MB), ... recompressed 134273 records at level 3, took 9141 ms
packed: records=134273, raw=1931.75 MB, storeFiles=157.53 MB, ratio=12.26x, errors=0, took=19877 ms
```

- 与原手动两段式结果一致（157.53 MB，比 `.mca` 小 3.80x），现在一条命令、20 秒完成（导入 8 s + 训练 3 s + 重压 9 s）。
- `stats`：134,273 条全部为 `zstd-dict`（live raw 1297.14 MB → payload 148.14 MB）；`verify` 0 坏帧；`unpack --verify-against` 134,273 块 **0 mismatch / 0 missing / 0 extra**，时间戳 0 差异。

**Fabric 1.21.1 端到端（新世界 + forceload 256 块远端）**

1. `chunkfold convert`：920 条，raw 24.91 MB → **2.82 MB**，944 ms；回复 `dictionary: trained 112640 bytes from 920 samples, store recompressed`（同规模无字典时约 3.16 MB）。
2. 运行期间：`status` 显示 1876 条全部 `zstd-dict`、`dictionary: yes`；`verify` PASS。
3. 重启到已转换世界：`Done (1.339s)`，无异常；新生成区块继续用字典写入（2668 条、4.86 MB）。
4. `chunkfold export`：2668 块 → 16 个 region，800 ms；与原备份比对：共享 808 块中 0 missing，49 块为出生点常驻区块在两次启动期间被游戏时钟正常改动（方块状态变化，非字典/存储问题），其余一致；entities 57/57 一致。
5. 停服后离线 `verify`：2805 帧 0 坏帧 PASS，两次服务端日志 0 ERROR / 0 Exception。

### 限制

- 字典在训练后固定于 store（manifest 记 sha）；想换字典/大小需重建 store。
- 自动训练会多花一次全量重压（本机 600 MB raw 约 9 秒；大世界约为导入时间 +50%～100%），峰值磁盘占用短暂约 2 倍 store 大小（新旧 pack 并存后删旧）。
- 训练样本默认 4000 条 / 64 MB，超大存档可能抽不到全部结构与模组数据；可调 `--dict-samples / --dict-budget`。

## 地形差分（P4，默认关闭）

### 做了什么

- **`core/sem/ChunkContent`**：区块内容哈希只覆盖生成器能复现且能反映真实编辑的持久状态：`sections`（方块状态 + 群系，去光照数组）、`block_entities`、`structures`、`CarvingMasks`、`below_zero_retrogen`。易变簿记（LastUpdate、InhabitedTime、Status、isLightOn、Heightmaps、调度刻、PostProcessing、实体列表等）不参与比较，避免存档时机导致误判。
- **`ChunkStore` regen 标记**：键 `~regen/<chunkKey>`，载荷为内容哈希十六进制。打标记 = 删除区块记录 + 写入标记；`get` 对带标记键返回 null（游戏视为缺失，用同一生成器重算）。`put` 遇标记时：内容相等或状态非 `minecraft:full`（探测邻居生成的 proto 中间态）→ 丢弃保存；full 且不同 → 视为玩家改动，清标记写完整记录。压实保留标记；导出/`unpack` 跳过缺失键（原版访问时重新生成）。
- **`core/world/GenFingerprint`**：指纹 = DataVersion + Version + WorldGenSettings（种子/维度/生成器）+ DataPacks + enabled_features + `world/datapacks` 文件树哈希 + 平台附加串（Fabric 为排序后的 `modid@version`），合并 SHA-256；存 manifest `genFingerprint`，`flags` 新增 bit 8 `DIFF_TERRAIN`。
- **Fabric `DiffService`**（`/chunkfold diff status | enable | seal`）：
  - `enable`：要求已转换且无玩家在线；按 tick 批量 4 块（生成区块的 UNKNOWN ticket 1 tick 过期，内存恒定）。对每个未加载 full 区块：置探测使 `read` 返回 null → 游戏重新生成 → 对比内容哈希：相等则删记录打标记；不等保留原记录，并把生成副本加入「写入吞噬」集合（后续任何保存都被拦截，不会覆盖磁盘记录）。中途有玩家加入立即中止。
  - `seal`：对每个标记重新生成并写回完整记录（写前校验哈希与标记一致），完成后清差分位与指纹，可安全升级。
  - **启动强校验**：启用差分且指纹不匹配时 `SERVER_STARTING` 抛异常拒绝启动并给出修复指引，保证零丢失。

### 实测（Fabric 1.21.1 开发服务器，新世界 + forceload 远端 256 块）

1. `convert`：895 条记录（overworld region 834 + entities 55 + poi 6），24.85 MB → 3.16 MB。
2. 重启后 `chunkfold diff enable`：候选 2605，**marked=144 / mismatched=256 / skipped=2205 / failed=0**，约 33 秒。marked 为未加载且与生成器一致的区块；mismatched 为已被时钟/玩家改动的区块（保留原记录）；skipped 为已加载区块与中间态 proto 区块。
3. 标记稳定性：探测邻居生成的 proto 中间态保存被识别为「非 full」不会清标记；停服重启后仍为 144 个标记，存档正常加载。
4. **失配演练（零丢失）**：往 `world/datapacks/` 放一个文件篡改指纹 → 启动被拒绝：
   `chunkfold: generator fingerprint mismatch; ... Refusing to start to prevent terrain loss`；
   store 文件字节不变（29,102,110 B）、2667 键、144 标记完好。移除文件后正常启动并打印 `terrain diff active, fingerprint matches (144 markers)`。
5. `chunkfold diff seal`：144/144 物化，标记归 0，flags 回到 `stripLight+stripHeightmaps`；`verify` PASS（0 坏帧）；`compact` 回收死帧 32.66 MB → 5.38 MB；离线 `unpack` 产出 2605 个区块，与转换前备份比对 `missing=0`（无区块丢失；mismatches 来自期间游戏正常推进/点亮的区块）。

### 已知限制

- 差分只覆盖 `region`（方块与群系）；entities/poi 仍完整保存。
- `enable` 需要对每个候选区块实际生成一次（与预生成同量级 CPU），探测时可能在边界新生成若干 proto 邻居（会作为普通记录保存）。
- 差分期间要求无玩家在线；`enable` 结束后若存在 mismatched 区块会提示先重启再游玩。
- 离线 CLI `diff-status` 的 `--extra` 需与 Fabric 平台串一致才能校验平台部分，否则显示 MISMATCH。
- 顺带修复 P2 遗留缺陷：`StoreManager` 过去按 region 文件夹缓存会话，同一世界不同文件夹会各自打开一个 `ChunkStore` 实例并发写同一 pack 导致损坏；现按世界根目录全局单例。

## P0 实测（同语料）

- 扫描：134,503 区块（region 134,273 + entities 10 + poi 220），raw NBT 1.89 GB，磁盘 599.9 MB（3.2x），0 错误，16 s。
- 往返：157 文件 / 134,273 块，全 0 差异，42.5 s。
- 体积构成（占 raw NBT）：`sections` 89.6%（`block_states` 55.7%、`SkyLight` 25.2%、`biomes` 7.5%）、`Heightmaps` 7.7%；`voxy` 348.6 MB 在区块存储之外。

# 最后

这个项目除了核心压缩逻辑由我构思外，均由deepseek-v4.1-flash-1214生成。这个插件只是我花了2小时、为了解决minecraft地形师们存储与分发时，地形存档存档过大带来的诸多不便而诞生的离奇想法，也望佬们轻喷。技术有限，我真的尽力了
