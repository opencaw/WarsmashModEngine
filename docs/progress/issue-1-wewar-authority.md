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
