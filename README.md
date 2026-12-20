# KeepYourBuilding

> [!NOTE]
> **声明**：本模组为纯Vibe Coding产物，不保证代码质量（（（

跨存档 / 跨周目 Minecraft 服务端建筑迁移模组，支持 **Fabric + NeoForge** 双加载器及 **Minecraft 1.21.1 + 26.1.2**（支持将 1.21.1 保存的建筑通过 Minecraft 原生 `DataFixerUpper` 无缝迁移至 26.1.2）。

## 核心特性

- **服务端独立目录存储**：所有建筑归档默认保存在服务端根目录的 `./keepyourbuilding_schematics/`（与 `world/` 存档目录完全分离，换周目/删存档自动保留，路径可在配置修改）。
- **一图一证加密凭证（纯认密钥不限账号）**：
  - 每保存一份建筑，服务端生成独立的 256-bit 随机令牌并签发 AES-256-GCM 加密 + HMAC-SHA256 签名的 `.kybkey` 凭证文件，自动保存至客户端 `.minecraft/config/keepyourbuilding/credentials/`。
  - 客户端管理界面支持一键**复制/导出 `KYB1:...` 密钥串**、**导入密钥串**及**打开凭证目录**，换电脑或换新账号也可顺利迁移。
  - 服务端仅存密钥哈希，不暴露他人建筑列表；每份原理图**仅可使用一次**，且使用后**绝不在服务端删除原始归档**。
- **专用生存道具「建筑迁跃仪」（`keepyourbuilding:building_wand`）**：
  - 生存模式合成配方（无免费领取指令，管理员可 `/give`）：
    ```
    [空]   [青金石] [纸]
    [空]   [木棍]   [青金石]
    [木棍] [空]     [空]
    ```
  - **左键方块**：设置选区起点（点 1，不破坏方块）
  - **右键方块**：设置选区终点（点 2），或在投影预览状态下移动放置锚点
  - **潜行 + 右键** 或按 **`K` 键**：打开 KeepYourBuilding 管理界面
  - **`Alt + 滚轮`**：沿视线方向逐格微调选区或预览位置
  - **`]` / `[` 键**：快速旋转（0°/90°/180°/270°）和切换镜像模式
- **完整搬家 + 非原版方块红字预警**：
  - 默认完整保留方块状态、容器内物品（箱子、潜影盒、熔炉等）与实体（画、展示框、盔甲架、生物等），支持服务端配置黑名单（方块/物品/实体）与受保护目标方块（防覆盖基岩等）。
  - 选区或归档中包含任何非 `minecraft:` 命名空间方块时，在 HUD、保存界面、凭证详情、确认弹窗及聊天栏显示醒目红字警告：**`存在非原版方块，迁移后可能无法放置！`**；迁移到缺失对应模组的新周目时自动跳过未知方块并汇报清单。
- **3D 半透明投影预览 + 服务端分批生成**：
  - 客户端拉取精简投影数据渲染 3D 半透明建筑虚影（自动剔除内部不可见方块保证流畅帧率），支持旋转、镜像、X/Y/Z 微调、可选“忽略空气”及二次确认弹窗。
  - 确认后服务端按 `blocksPerTick` 分批放置（先实心结构块、再依附类方块、再方块实体与实体），避免大建筑卡服或掉落火把/红石。
- **7 现实日防刷物资撤销（Undo）**：
  - 放置前自动将原地形快照持久化到 `keepyourbuilding_schematics/undo/<id>.kybundo`（服务端重启不失效）。
  - 放置后 **7 现实日**内可执行撤销：服务端先**重捕当前放置区域的最新建筑状态**（含容器现存物品与现存实体）写入 `active.kyb`，随后清理并恢复原地形、返还 1 次放置资格。
  - 旧周目最初保存的 **`original.kyb` 永远保持只读归档，不被覆盖或删除**，既保证历史归档完整，又彻底杜绝“掏空箱子再撤销无限刷物资”的漏洞。

---

## 构建产物

执行 `./gradlew buildAllMods`（Windows: `.\gradlew.bat buildAllMods`）后，所有四个自包含模组 JAR 会输出到 `dist/` 目录：

| 目标环境 | 输出文件名 | Java 要求 | 依赖 |
| :--- | :--- | :--- | :--- |
| Fabric 1.21.1 | `dist/keepyourbuilding-fabric-1.21.1-1.0.1.jar` | Java 21+ | Fabric Loader 0.20.1+ & Fabric API |
| NeoForge 1.21.1 | `dist/keepyourbuilding-neoforge-1.21.1-1.0.1.jar` | Java 21+ | NeoForge 21.1+ |
| Fabric 26.1.2 | `dist/keepyourbuilding-fabric-26.1.2-1.0.1.jar` | Java 25+ | Fabric Loader 0.20.1+ & Fabric API |
| NeoForge 26.1.2 | `dist/keepyourbuilding-neoforge-26.1.2-1.0.1.jar` | Java 25+ | NeoForge 26.1.2+ |

> 客户端与服务端均需安装对应版本的模组 JAR。

---

## 服主跨周目迁移最佳实践

1. **旧周目末期（保存期）**：
   - 执行 `/kyb admin config allowSaving true` 与 `/kyb admin config allowPlacing false`（防止玩家在旧周目当场复制建筑翻倍物资）。
   - 玩家合成「建筑迁跃仪」，框选建筑（默认最大 `128 × 128 × 256`）并保存；玩家可在界面一键复制 `KYB1:...` 密钥串或备份 `.minecraft/config/keepyourbuilding/credentials/`。
2. **切新周目（迁服 / 换档 / 升 26.1.2）**：
   - 将服务端根目录下的整个 **`keepyourbuilding_schematics/`** 文件夹（包含 `server_secret.key` 与 `schematics/`）完整复制到新周目服务端根目录。
   - 在新周目执行 `/kyb admin config allowSaving false` 与 `/kyb admin config allowPlacing true`。
3. **新周目（放置期）**：
   - 玩家按 `K` 打开管理界面，选中自己的建筑凭证加载 3D 投影，调整好位置、旋转与镜像，二次确认后完成一键搬家！若放歪可在 7 个现实日内随时撤销重放。

---

## OP 管理指令（权限等级 2+）

| 指令 | 说明 |
| :--- | :--- |
| `/kyb admin list [creatorName]` | 列出服务端所有建筑归档（可按保存者筛选），显示短 ID、尺寸与使用状态 |
| `/kyb admin info <idPrefix>` | 查看归档完整详情（保存时间、MC/DataVersion、非原版方块清单、放置坐标与撤销截止时间） |
| `/kyb admin reset <idPrefix> [active\|original]` | 重置为 `UNUSED`（`active` 使用最新重捕版，`original` 回退到旧周目原始归档） |
| `/kyb admin reissue <idPrefix> <player>` | 为指定归档签发全新加密凭证（立即吊销旧密钥）并直接发送给目标玩家 |
| `/kyb admin undo <idPrefix>` | 强制执行撤销并重捕当前状态（不受 7 天时限与玩家身份限制） |
| `/kyb admin config allowSaving <true\|false>` | 热切换是否允许保存建筑（实时写回 `server.json`） |
| `/kyb admin config allowPlacing <true\|false>` | 热切换是否允许放置建筑（实时写回 `server.json`） |
| `/kyb admin reload` | 重载 `config/keepyourbuilding/server.json` 并刷新归档索引 |

---

## 服务端配置（`config/keepyourbuilding/server.json`）

```json
{
  "storageDirectory": "keepyourbuilding_schematics",
  "allowSaving": true,
  "allowPlacing": true,
  "requireServerSignature": true,
  "maxSizeX": 128,
  "maxSizeZ": 128,
  "maxSizeY": 256,
  "maxSchematicsPerPlayer": 0,
  "blocksPerTick": 4096,
  "undoWindowDays": 7,
  "preserveContainerItems": true,
  "preserveEntities": true,
  "blacklistedBlocks": ["minecraft:bedrock", "..."],
  "blacklistedItems": [],
  "blacklistedEntities": ["minecraft:ender_dragon", "minecraft:wither", "minecraft:player"],
  "protectedTargetBlocks": ["minecraft:bedrock", "minecraft:end_portal_frame", "..."]
}
```
