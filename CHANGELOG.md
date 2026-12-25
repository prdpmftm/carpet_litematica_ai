# 更新日志

## 0.0.2-beta

### 新增

- 新增 Carpet 规则 `fakeplayerPrinterBuildOrder`，支持三种构建顺序：
  - `LAYER_ASC`：从下往上逐层（默认，保留逐层校验）
  - `NEAREST_FIRST`：最近目标优先
  - `CLUSTER_BFS`：按 26 邻域连通簇推进，簇内 BFS
- 新增框选与区域系统：
  - `/fakeplayerprint pos1 [x y z]`、`/fakeplayerprint pos2 [x y z]`
  - `/fakeplayerprint region info|clear|preview`
  - `/fakeplayerprint region mode align|subset`
  - `/fakeplayerprint region origin <x> <y> <z>`
  - `/fakeplayerprint start <假人>` 不写坐标时使用当前选区
- 对齐定位模式：以选区最小角作为投影原点，并输出完整覆盖边界。
- 子区域裁剪模式（SUBSET）：只打印/校验选区内的投影目标；支持用显式 `start <假人> <x> <y> <z>` 指定投影原点。
- 新增 `ScaffoldTracker`：记录脚手架坐标、服务过的目标与重建历史。

### 修复

- 脚手架不再放置一个目标就立即拆除：同一工作区有可复用目标时保留脚手架；`LAYER_ASC` 下当前层没有其它可放目标时可保留脚手架跨层推进；没有可达目标、脚手架占据目标位置、前往远处区域或任务结束时才回收。
- 同一柱位在短时间内拆除后重建会被记为抖动并写入 WARN 日志，同时获得短暂保留窗口，减少反复拆搭。
- `LAYER_ASC` 当前层遇到暂时无法到达、缺料、区块未加载、流体或侦测器延后时，会跳过并继续处理其它目标，条件满足后回填；权限关闭等不可跳过的等待仍会暂停任务。
- 漏斗安全拆除升级为检查曼哈顿距离 3 格内以及正下方 5 格柱体内的漏斗/漏斗矿车。
- 防止脚手架占用投影目标位置：搭脚手架时会避开所有本次任务范围内的目标坐标。
- 规则翻译键改为 Carpet 当前支持的 `carpet.rule.*` / `carpet.category.*` 格式，消除启动时的 outdated translation keys 警告。

### 变更

- 版本号更新为 `0.0.2-beta`。
- 子区域模式下，候选选择、材料统计、进度、自动/手动校验和最终验收都只处理选区内目标。
- `NEAREST_FIRST` / `CLUSTER_BFS` 是全局顺序，不做逐层校验，最终执行全量校验；需要逐层校验请使用 `LAYER_ASC`。
- 选区为服务器全局选区，所有操作者共用。

### 已知注意事项

- 0.0.2-beta 已在开发服实测通过：规则/指令注册、选区 ALIGN/SUBSET、三种构建顺序完成 `test_small`（11/11）、高空脚手架连续服务 10 个目标（9 格脚手架）并在完成后清理。
- 尚未完成完整回归：`LAYER_ASC` 缺料/不可达跳过、漏斗附近拆除、流体/侦测器在 0.0.2-beta 下未重新全跑；建议先在测试存档验证。
- 0.0.1-beta 已实现的流体延后、侦测器链防护、漏斗安全拆除与逐层验证机制仍然保留；`LAYER_ASC` 跳过的目标会在后续轮次回填，并在最终验收中再次检查。
