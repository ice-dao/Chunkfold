# fabric

Fabric 1.21.1 入口：
- `ChunkfoldMod`：入口点，注册 `/chunkfold` 命令、启动时生成器指纹强校验、tick 钩子。
- `RegionFileStorageMixin`：接管 `RegionFileStorage` 的 read/scanChunk/write/flush/close，
  仅当 `<world>/chunkfold/manifest.cfold` 存在时把 I/O 转给 `ChunkStore`。
- `StoreManager` / `StoreSession`：按世界根目录全局唯一的 session（所有 region 文件夹共享同一 store）；
  `StoreSession` 还承载地形差分的探测/写入吞噬（probe）。
- `ChunkfoldCommands`：`/chunkfold status | convert | export | verify | diff status|enable|seal`。
- `ChunkfoldConfig`：`config/chunkfold.properties` 的 `semanticFlags`（默认 `light,heightmaps`）与字典训练项
  （`trainDictionary=true`、`dictSizeKb=110`、`dictBudgetMb=64`、`dictSamples=4000`、`dictMinRawMb=8`），
  只在 `convert` 建库时生效，之后以 store manifest 为准；`convert` 导入后自动训练字典并重压（小世界跳过）。
- `DiffService`（P4）：地形差分，按 tick 批量重新生成未加载区块并与存储内容哈希比对，
  相等则删除记录只留 regen 标记；`seal` 反向物化全部标记。指纹不匹配时启动即被拒绝。

构建与运行见根目录 README 的「构建」「语义压缩层（P3）」「地形差分（P4）」。
