# Issue #1 实施记录

## 遇到的问题

1. 浏览器启动时积压的权威快照可能把完整快照挤掉，导致渲染 replica 从不完整增量开始。
2. 权威快照里部分字段为 null 时，TeaVM 端 JSON 读取会抛异常，页面出现 snapshot rejected。
3. 错误键码传入 `MeleeUI.keyDown` 后，`Input.Keys.toString()` 可能返回 null，F1 会触发帧错误。
4. 英雄技能学习后，权威服务端已经扣点并升技能，但命令卡没有稳定回到无学习按钮状态。
5. 局域网 HTTP 地址打开运行页时，worker 无法使用 OPFS，启动脚本读取 `navigator.storage.getDirectory` 后直接中断，页面停在“正在加载地图”。

## 已确认的证据

- 启动后 worker 日志显示会回放数百条权威快照，必须保留第一条完整快照作为基础。
- 浏览器抓帧确认学习技能后，后续 snapshot 持续包含 `skillPoints=0` 和目标技能等级 `1`。
- 页面 F1 选英雄后不再出现帧错误，底部英雄 UI 能正常显示。
- 二次点击学习按钮区域没有再发送第二条学习命令。
- 使用局域网地址从房间列表创建并进入游戏时，控制台显示 `Cannot read properties of undefined (reading 'getDirectory')`，但远程资源索引已成功加载，说明应降级到平台资源服务而不是终止启动。

## 尝试过的方案

- 先给 snapshot 队列保留完整快照，后续超限时丢弃完整快照之后的旧增量。
- 给 replica 的字符串字段读取增加 null 安全处理，并在实体、物品、可破坏物、玩家、事件应用阶段加上定位错误的上下文。
- 给 `MeleeUI.keyDown` 增加 null 安全处理，并实现 F1/F2/F3 选择本地英雄。
- 命令卡在选中单位、英雄状态变化时显式重建；学习技能命令发出后，本地 UI 先扣除一个技能点并等待权威快照覆盖。
- OPFS 不可用时 worker 启动脚本改为跳过本地文件系统，继续使用平台资源服务；同时让 `buildEngineWorker` 后自动复制 webapp 启动脚本，避免构建后仍服务旧 boot 文件。

## 最终处理

- worker 的权威快照缓冲区保留完整快照，防止新地图初始化后用增量启动 replica。
- `AuthoritativeReplicaController` 对 null 字符串、能力 rawcode、事件字段做安全处理，并把英雄状态同步到单位上的所有 Hero 能力实例。
- `MeleeUI` 修复未知键码崩溃，补 F1/F2/F3 英雄快捷选择。
- 命令卡在英雄状态变化和选择变化时重建；没有技能点时不再添加学习技能按钮；学习命令发出后本地 UI 乐观扣点。

## 验证结果

- `./gradlew :core:test :server:test :html:buildEngineWorker :server:authorityDist` 通过。
- 页面验证：
  - F1 选英雄后没有 `FRAME ERROR`。
  - 学习第一个英雄技能只发送一条 `immediate-order`。
  - 权威快照持续显示 `skillPoints=0`、目标技能等级 `1`。
  - 再点原学习按钮区域不会再发送命令，也不会打开技能学习菜单。
  - 局域网地址创建房间并进入游戏可到达 `已连接 / 可下达命令` 状态。

## 未完成边界

- 仍有资源缺失类普通日志，例如个别替换纹理和升级效果缺省；目前不影响本次验证链路。
- UI 字体缺字、完整资源美术差异和更细的点击命中体验仍需后续专项处理。

## 2026-07-17 补充：网页字体和权威错误提示

### 遇到的问题

1. Web 端 `DynamicFontGeneratorHolder` 仍是占位实现，所有字体都返回 libGDX 默认 `lsans-15`，不含中文字符。
2. 权威服务端已经通过 `COMMAND_ERROR` 事件上报错误，但浏览器渲染副本没有处理该事件，技能魔法不足等失败表现为无反馈。

### 已确认的证据

- `WebDynamicFontGeneratorHolder` 注释和实现均显示只创建 `new BitmapFont()`，因此只能加载默认位图字体。
- 权威进程探针在大法师魔法不足时产生 `COMMAND_ERROR: Nomana`；浏览器旧逻辑没有在 `AuthoritativeReplicaController.applyEvent` 中处理 `COMMAND_ERROR`。
- 平台资源 manifest 加入本机 `Fonts/wewar-ui.fnt/png` 并重启后，浏览器 network 能看到 `Fonts/wewar-ui.fnt` 请求返回 200。

### 尝试过的方案

- 不把字体资源提交到仓库，只让 Web 字体加载器优先读取资源目录里的预生成 BitmapFont。
- 资源目录没有 `Fonts/wewar-ui.fnt/png` 时仍退回默认字体，避免缺资源导致启动失败。
- 把权威错误事件桥接到 `War3MapViewer.getCommandErrorListener()`，沿用原有红字和错误音逻辑。

### 最终处理

- `WebDynamicFontGeneratorHolder` 优先加载 `Fonts/wewar-ui.fnt` 与 `Fonts/wewar-ui.png`，失败时退回默认字体。
- `AuthoritativeReplicaController` 处理 `COMMAND_ERROR`，对本地玩家显示命令错误。

### 验证结果

- `./gradlew :html:buildEngineWorker` 通过。
- 浏览器运行页可进入 `已连接 / 可下达命令` 状态。
- 浏览器 console 没有新的快照拒绝异常。
- 浏览器 network 确认本机字体 `Fonts/wewar-ui.fnt` 被请求并返回 200。

### 未完成边界

- 当前 Web 端仍是单套预生成位图字体，不是完整 FreeType 动态字号系统。
- 字体图集由平台资源目录提供；如果资源 manifest 被重建，需要同步保留字体条目。

## 2026-07-17 补充：worker 启动进度和远端资源预取

### 遇到的问题

1. Web worker 首次启动时，引擎内置资源加载完成前只有最终日志，运行页无法显示细分进度。
2. 远端 Warcraft 资源只读取 manifest，数据、UI 和字体文件在引擎访问时同步懒加载，首屏初始化期间容易长时间无反馈。
3. 并发预取统计字节数时，如果直接在 `+= await` 表达式里累加，多个异步任务会覆盖中间结果，导致日志里的字节数倒退。

### 已确认的证据

- 原 `w3FetchEngineAssets()` 对 60 个内置资源使用 `Promise.all`，只输出一次 `fetched 60 engine assets`。
- 浏览器 console 在修改后能看到 `engine asset progress` 和 `remote critical progress` 分批输出。
- 第一次验证发现远端关键资源进度的 byte 计数出现倒退；拆成 `const byteLength = await ...; bytes += byteLength;` 后再次验证计数单调递增。

### 尝试过的方案

- 为 worker boot 增加限流并发队列，默认引擎资源并发 10、远端关键资源并发 8。
- 引擎内置资源每完成一批就通过 `postMessage` 上报进度。
- 远端 manifest 就绪后，先按固定关键清单和资源路径规则预取数据、UI、字体、地形、单位、物品、可破坏物等小文件。

### 最终处理

- `engine-worker-boot.js` 增加 `w3RunLimited()` 和参数化并发数读取。
- 内置资源加载改为限流并发并输出 `engine asset progress done/total`。
- 新增 `w3PreloadRemoteCriticalResources()`，从 manifest 中选择最多 220 个关键小文件并发预取到 `__wewarResourceBytes`，后续同步读取可直接命中缓存。
- 修正远端预取 byte 统计的异步累加写法，避免进度数字回退。

### 验证结果

- `node --check html/webapp-src/engine-worker-boot.js` 通过。
- `./gradlew :html:buildEngineWorker` 通过。
- 浏览器 console 确认输出 `engine asset progress`、`remote critical progress`、`prefetched 213 remote resources`。
- 浏览器运行页最终进入 `setScreen(WarsmashGdxMapScreen)`，无新增 console error。

### 未完成边界

- 当前预取策略没有解析地图实体清单来提前预取对应模型和贴图；模型、纹理和声音仍由引擎按需读取。
- 预取数量上限暂定 220，后续需要根据真实手机冷启动耗时继续调参。

## 2026-07-17 补充：远端预取不能阻塞手机进图

### 遇到的问题

1. 远端关键资源预取被接在启动 `Promise.all` 内，手机必须等预取全部完成后才进入 engine bundle。
2. 手机端实际反馈 100 多秒仍卡在最后加载阶段，说明 213 个资源的启动前预取在移动端不可接受。

### 已确认的证据

- worker boot 中 `w3FetchRemoteResourceManifest().then(() => w3PreloadRemoteCriticalResources())` 会把预取 Promise 返回给启动等待链路。
- 修改前验证预取 213 个资源；修改后移动端参数验证只后台预取 72 个资源，且 `gdx.wasm module instantiated` 和 `engine bundle loaded` 不再等待预取完成。
- 新验证 console 显示 `remote critical prefetch scheduled in background`，随后出现预取进度，同时引擎继续启动并最终 `setScreen(WarsmashGdxMapScreen)`。

### 尝试过的方案

- 保留 manifest 等待，避免引擎启动后找不到远端资源路径。
- 把字节预取改成 `setTimeout` 后台任务，并捕获异常只写 WARN。
- 根据移动端、触控、省流量或弱网信号调整默认预取上限和并发。

### 最终处理

- `w3StartRemotePreloadInBackground()` 调度远端预取，但不把预取 Promise 返回给启动等待链路。
- 受限客户端默认 `remoteResourcePreloadLimit=72`、`remoteResourceConcurrency=2`；桌面默认仍可更积极预取。
- worker script 仍支持通过 URL 参数覆盖预取数量和并发，便于后续现场调参。

### 验证结果

- `node --check html/webapp-src/engine-worker-boot.js` 通过。
- `./gradlew :html:buildEngineWorker` 通过。
- 移动端参数验证 console 无 error/warning，并进入 `WarsmashGdxMapScreen`。

### 未完成边界

- 后台预取仍可能和首屏同步资源请求竞争网络；如果真实手机仍慢，应进一步延迟后台预取，或改为引擎进入地图后再按实体清单预取。

## 2026-07-17 补充：启动期权威快照队列压缩

### 遇到的问题

1. 地图 UI 初始化期间，权威渲染副本尚未启用，收到的服务器快照只能暂存在 worker 队列中。
2. 原队列上限为 512，虽然能避免首个完整快照被旧的 64 条队列挤掉，但也可能在手机首帧前回放大量过期增量。
3. 用户看到运行页最后阶段“等待快照、屏幕渲染对齐”很慢，实际瓶颈之一是地图 UI 初始化后还要应用启动期间积压的快照。

### 已确认的证据

- `activatePendingReplica()` 会在地图 UI 初始化后输出 `replaying N authority snapshots` 并逐条 `applySnapshot()`。
- 完整快照是安全基准，后续启动期中间增量在首帧前没有逐条回放价值，保留最新状态即可。

### 尝试过的方案

- 不改变权威副本启用时机，避免把快照应用到未完成初始化的 viewer。
- 保留完整基准快照，启动期增量只保留最新一条。

### 最终处理

- `MAX_PENDING_AUTHORITY_SNAPSHOTS` 从 512 改为 2。
- 收到完整快照时清空旧队列并作为基准；收到增量且队列已满时，保留基准、替换旧增量。
- 如果完整基准尚未到达，仅保留最新增量作为临时兜底。

### 验证结果

- `./gradlew :html:buildEngineWorker` 通过。
- 浏览器移动端参数验证进入 `WarsmashGdxMapScreen`，console 无 error/warning。
- 新启动日志显示 `replaying 1 authority snapshots (full=true)`，确认启动期 worker 队列不再回放数百个过期快照。

### 剩余边界

- 该优化只减少启动期过期快照回放；首帧资源同步读取、UI/FDF/TOC 和技能数据加载仍需要后续按真机耗时继续拆分。

## 2026-07-17 补充：网页字体、重复单位和技能命令卡同步

### 遇到的问题

1. Web UI 位图字体文件实际存在，但 `BitmapFont` 仍认为 `Fonts/wewar-ui.png` 不存在。
2. 首个完整权威快照只隐藏已绑定实体，地图初始化残留的未绑定单位仍可见、可被 F1 或点击选中。
3. 英雄学习技能后，权威快照已经扣点并加上技能，但命令卡可能停在学习菜单，旧 tooltip 也会残留。
4. 能力变化事件只刷新信息面板，没有重建命令卡。

### 已确认的证据

- `DataSourceFileHandle.read()` 能读取资源，但没有覆盖 `exists()`；libGDX `Pixmap` 在读取字体贴图前先检查 `FileHandle.exists()`。
- 浏览器日志确认权威副本把电脑英雄技能点从 1 应用为 0，但 F1 曾选中另一个同名本地残留英雄，命令卡仍显示技能点 1。
- 鼠标点击学习技能后，平台 WebSocket 发出 `human.hero.1` 的 `immediate-order`，服务端后续快照返回 `skillPoints=0` 和 `AHbz:1`。
- 命令卡裁剪图显示主卡已恢复，但旧学习 tooltip 仍显示，说明 hover 状态没有随命令卡清理。

### 尝试过的方案

- 先在字体加载处保留失败日志，确认失败点不是资源接口 404，而是 FileHandle 语义。
- 全量权威快照时隐藏 render replica 里的所有本地单位，再由权威实体重新显隐，避免旧单位残留。
- F1 英雄快捷选择在权威模式下只选择 replica 绑定过的英雄。
- 命令卡重建前检查英雄技能点；没有技能点时关闭学习菜单，并在清空命令卡时同步清理 hover/tooltip。

### 最终处理

- `DataSourceFileHandle.exists()` 改为代理到底层 `DataSource.has(path())`。
- `AuthoritativeReplicaController` 的完整快照隐藏全部本地单位，避免未绑定旧对象继续出现在渲染和选择链路。
- `MeleeUI` 在能力变化时重建命令卡；学习 fallback 路径本地乐观扣点；F1 在权威模式下过滤未绑定英雄。
- `CommandCardPopulatingAbilityVisitor` 在技能点为 0 时不再渲染学习菜单按钮。
- 清空命令卡时统一清理旧 hover 和 tooltip。

### 验证结果

- `./gradlew :core:test :html:buildEngineWorker` 通过。
- 浏览器验证字体资源可加载，运行页中文和数字不再显示方框。
- 浏览器验证 human 英雄学习技能后服务端快照返回 `skillPoints=0`、`AHbz:1`，命令卡回主卡且旧 tooltip 消失。

### 剩余边界

- 当前 Web 字体仍依赖本机资源目录里的预生成位图字体，不是完整动态字体系统。
- 权威模式下的 F1 已过滤未绑定英雄；鼠标直接点击旧残留对象的问题通过完整快照隐藏处理，后续仍应在更大地图上继续验证选择命中链路。

## 2026-07-17 补充：远端资源 URL 增加内容版本

### 遇到的问题

1. 用户禁用浏览器缓存后字体恢复正常，说明 worker 仍可能按旧 URL 命中旧字体图集。
2. worker 旧逻辑只读取 manifest 的 `paths`，请求 `/api/game-assets/file?path=...`，资源更新时 URL 不变。
3. 浏览器可以按旧响应的 immutable 缓存继续使用旧字体，导致页面文字仍显示方框。

### 已确认的证据

- 平台资源 manifest 已有 SHA256 列，可以用于内容版本。
- 字体资源文件已经重新生成，但旧 worker 请求 URL 没有版本参数。

### 尝试过的方案

- 保留旧 `paths` 兼容逻辑，避免平台 manifest 还没升级时 worker 直接不可用。
- 新增 `resources` 解析路径时记录每个资源的 sha256，作为后续 fetch 和同步 XHR 的版本参数。

### 最终处理

- `engine-worker-boot.js` 新增 `self.__wewarResourceVersions`。
- 解析 manifest 时优先读取 `resources[].path/sha256`，没有 `resources` 时退回旧 `paths`。
- 异步预取和同步读取都通过统一的 `w3RemoteResourceUrl()` 生成 `/api/game-assets/file?path=...&v=sha256`。

### 验证计划

- 重建 `:html:buildEngineWorker`，确认生成 worker 后浏览器请求字体和其他远端资源时 URL 带 `v=`。

## 2026-07-17 补充：平台 WebSocket relay 接入原生多人客户端

### 遇到的问题

1. 原生 RTS 不应继续由权威快照副本驱动画面，否则 UI、动画、技能和音效容易和 Warsmash 本地机制不一致。
2. 平台上一版只做到 JSON 命令中继，尚未接入 Warsmash 原生二进制 lockstep 包。
3. 现有 web 多人 transport 依赖 WebRTC/P2P；当前方向要求平台 WebSocket 作为房主/中继。

### 已确认的证据

- `WarsmashClient` 可以通过注入 `OrderedUdpCommuncation` transport 工作，不强制依赖 UDP 或 WebRTC。
- `MenuUI.startMultiplayerGameDirect()` 已经是原生多人启动路径，会创建 `WarsmashClient`、order listener 和 turn manager。
- worker 与主线程之间已有 `postMessage` 桥，可以传递 `Int8Array` 二进制帧。

### 尝试过的方案

- 不在引擎里继续补权威副本 UI 细节；原生 RTS 改走完整多人客户端。
- 保留旧 WebRTC transport，不删除已有 Poki/Netlib 路径。
- 新增平台 relay transport，只在 host 标识为 `platform-relay` 时启用。

### 最终处理

- 新增 `PlatformRelayClient`，继承 `OrderedUdpCommuncation`，通过 `wewar-net-send` 发送二进制帧，通过 `wewar-net-frame` 接收服务端二进制帧。
- `WebGameClientStarter` 识别 `platform-relay` host 标识，创建 `PlatformRelayClient` 而不是 WebRTC client。
- `WebWarsmashGame` 始终安装 web client starter；WebRTC 初始化失败时也不影响平台 relay。
- `EngineWorkerMain` 新增 `wewar-start-relay-map` 消息，缓存 wewar 地图 JSON 后调用 `startMultiplayerGameDirect()`。
- `EngineWorkerMain` 新增 `wewar-net-frame` 消息入口，直接投递给 `PlatformRelayClient.receive()`。

### 验证结果

- `./gradlew :core:test :html:buildEngineWorker` 通过。
- 浏览器运行页日志出现 `engine-worker: launching relay wewar map for server slot 0`。
- 浏览器进入 `WarsmashGdxMapScreen`，未出现权威快照回放日志。

### 剩余边界

- WebRTC/P2P 多人路径仍保留；平台 relay 目前只覆盖 WeWar 运行页的原生 RTS 模式。
- 平台侧的等待房间、开始按钮、迟到玩家拒绝和完整 desync report 聚合还需要继续在平台仓库完善。

## 2026-07-17 补充：运行页中文化和服务器资源选择

### 遇到的问题

1. 原生运行页首次进入时仍显示英文提示，用户无法直接判断下一步。
2. 页面检测到平台资源后会自动启动，缺少“使用服务器资源 / 使用本地资源”的显式选择。
3. 如果浏览器里曾经上传过本地 OPFS 资源，选择服务器资源时需要避免继续混用本地 `/w3`。

### 已确认的证据

- 平台资源 manifest 可正常返回资源列表，当前资源数量为 17282。
- `EnginePage` 原逻辑在检测到平台资源后直接调用 `tryBootEngine()`。
- `engine-worker-boot.js` 同时支持 OPFS 与平台资源服务，启动阶段可以通过 URL 参数区分本次资源来源。

### 尝试过的方案

- 保留原有本地资源上传流程，不删除 OPFS 路径。
- 在检测到服务器资源时先展示选择页，不再自动启动。
- 给 worker 增加 `resourceSource=server` 启动参数，服务器资源模式下跳过 OPFS 索引。

### 最终处理

- `/play/` 启动覆盖层改为中文文案，并新增“选择资源来源”界面。
- “使用服务器资源”按钮启动 worker 时传入 `resourceSource=server`。
- worker 收到服务器资源模式后跳过 OPFS，本次启动只依赖平台资源服务。
- 首页入口和 HTML 语言标记同步改为中文。

### 验证结果

- `./gradlew :html:buildWebSrc :html:buildEngineWorker` 通过。
- 服务重启后 `/play/` 返回 200，页面显示“选择资源来源”和“使用服务器资源”。
- 浏览器验证点击“使用服务器资源”后，worker 请求 URL 带 `resourceSource=server`，画布进入运行态。
- 截图已保存：`wewar-play-source-choice-zh.png`、`wewar-play-server-resource-zh.png`。
