# P26NfcWallet（P26 门禁卡包）— 系统架构与 1:1 方屏 UI 设计规格

本文档定义 Zinwa P26（`1440×1440 @ 416dpi` 1:1 方屏 + 30 键 Passport 物理全键盘 + `ST21NFC` 控制器）原生特权门禁卡包与 NFC 诊断应用 **`P26NfcWallet`**（包名 `org.p26.nfcwallet`）的完整软件架构、底层 NCI 参数映射、1:1 方屏商务拟物视觉布局、物理键盘交互以及研发验证流程。

---

## 1. 设计目标与工程边界

1. **零 Root、零 Hook、零上游仓库污染**：
   - 应用代码独立存放于个人自研仓库 `packages/apps/P26NfcWallet`（远端 `wayneneko/android_packages_apps_P26NfcWallet`，分支 `p26-lab`），编译安装至 `/system_ext/priv-app/P26NfcWallet`。
   - 直接调用 Android 16 (`lineage-24.0`, SDK 36) 官方开放的 `@SystemApi` 接口 `android.nfc.NfcOemExtension`（`sdk_version: "system_current"` + `WRITE_SECURE_SETTINGS` 特权白名单），配合 P26 板载直通型 `nfc_nci.st21nfc.default` HAL 与 `ST21NFC` 芯片（`CE_ON_SCREEN_OFF_STATE=1`），全程不修改 `packages/modules/Nfc`、`hardware/st/nfc`、`packages/apps/Launcher3` 或 `vendor/xelex/*`。
2. **息屏免解锁刷卡与开机自恢复（Direct Boot）**：
   - 启用 `android:defaultToDeviceProtectedStorage="true"` 与 `android:directBootAware="true"`，卡包数据库与激活状态存储于 Device-Protected Storage。手机重启后无需解锁（BFU 状态）即可由 `NfcStateReceiver` 自动恢复门禁模拟，息屏直接贴读头刷卡。
3. **与 Google Wallet / 标准 HCE 移动支付无感共存**：
   - 调用 `emulateNfcTechnologyATag(true, ...)` 接管非 Type-4A 门禁卡参数期间，系统标准 HCE 支付路由会暂时挂起。
   - 主界面顶栏、物理键盘 `Space` 键及下拉快捷设置磁贴（QS Tile）均内置**「一键让位支付（Pause）」**开关：暂停时立即执行 `emulateNfcTechnologyATag(false, ...)` 并恢复默认路由表，无缝将 NFC 控制权交还 Google Wallet 及其他标准支付应用。

---

## 2. 端到端软件与硬件交互架构

```mermaid
flowchart LR
    subgraph App["packages/apps/P26NfcWallet (system_ext 特权应用)"]
        UI["1:1 方屏主界面 & 动效卡面\n物理键盘 1-9 / Alt+WERSDFZXC / Space / N / D"]
        Tile["P26NfcTileService\n下拉磁贴单击循环切卡/让位支付"]
        Diag["TagDiagnosticEngine\nUID/ATQA/SAK 提取 + M1 扇区探测"]
        Ctrl["NfcEmulationController\n路由接管 + NCI 参数下发 + 射频监听"]
        Mapper["NciParamMapper\n纯 Kotlin NCI 参数映射与校验"]
        Hce["P26HostApduService\n自定义 AID -> APDU 息屏响应"]
        DB[("Device-Protected SQLite\n卡片档案 / 材质 / 刷卡日志")]
    end

    subgraph Fwk["Android 16 NFC 模块 (零修改)"]
        Oem["@SystemApi NfcOemExtension\nemulateNfcTechnologyATag()\noverwriteRoutingTable()\nCallback.onCardEmulationActivated()"]
        Nci["NfcService & libnfc-nci\n0x85=0x00 锁定自定义配置\n0x30/0x31/0x32/0x33/0x58/0x59"]
    end

    subgraph HW["P26 硬件层"]
        Hal["nfc_nci.st21nfc.default\n纯直通 I2C NCI HAL"]
        Chip["ST21NFC (/dev/st21nfc)\nCE_ON_SCREEN_OFF_STATE=1"]
    end

    UI --> Ctrl
    Tile --> Ctrl
    Diag --> DB
    DB <--> Ctrl
    Ctrl --> Mapper
    Hce <--> DB
    Ctrl --> Oem
    Oem --> Nci
    Nci --> Hal
    Hal --> Chip
```

---

## 3. NCI 核心参数映射与路由接管规格

### 3.1 NCI Listen-A 参数表（`NfcOemExtension.emulateNfcTechnologyATag`）

`NfcService.emulateNfcATag()` 在下发配置前先暂停射频轮询（`disableDiscovery()`），按以下 NCI Tag 写入 `CORE_SET_CONFIG_CMD` 后重新触发 `applyRouting(true)`：

| NCI 参数 ID | NCI 名称 | 激活门禁卡 (`enable = true`) | 暂停 / 让位支付 (`enable = false`) | 说明与 P26 映射规则 |
| :--- | :--- | :--- | :--- | :--- |
| `0x85` | `NFCC_CONFIG_CONTROL` | `0x00` | `0x01` | `0x00` 锁定主机自定义 NCI 配置，防止 `libnfc-nci` 在路由更新时覆写 `LA_*`；`0x01` 恢复自动管理 |
| `0x30` | `LA_BIT_FRAME_SDD` | 如 `0x04` / `0x44` / `0x84` | 恢复默认 | 对应 `SENS_RES (ATQA)` 第 1 字节；若卡片 `atqaHex` 非默认则优先解析低字节并根据 UID 长度修正级联位（4B -> `0x04`，7B -> `0x44`，10B -> `0x84`） |
| `0x31` | `LA_PLATFORM_CONFIG` | 如 `0x00` | 恢复默认 | 对应 `SENS_RES (ATQA)` 第 2 字节（常规 Type 2 / M1 / Type 4A 均为 `0x00`） |
| `0x32` | `LA_SEL_INFO` | `0x00` / `0x20` / Raw `sakByte` | 恢复默认 (`0x20`) | 决定 `SEL_RES (SAK)` 响应行为，由卡片 `SakCompatMode` 控制（见下表） |
| `0x33` | `LA_NFCID1` | 4 / 7 / 10 字节固定 UID | 空数组 `byte[]{}` | 固定门禁卡号（注意 4 字节 UID 首字节不可为 `0x08`）；清空后恢复动态随机 `08:XX:XX:XX` RID |
| `0x58` | `LI_A_RATS_TB1` | `card.ratsTb1`（默认 `0x00`） | `0x00` | ISO-DEP RATS 响应接口字节 `TB(1)` |
| `0x59` | `LI_A_HIST_BY` | 0..15 字节历史字节 | 空数组 `byte[]{}` | Type 4A CPU 卡 `Historical Bytes`（上限 15 字节） |

### 3.2 `LA_SEL_INFO` 兼容档位（`SakCompatMode`）

| 档位枚举 | 代码值 | 下发 `LA_SEL_INFO` (`0x32`) | 适用场景 |
| :--- | :--- | :--- | :--- |
| `SakCompatMode.AUTO` | `"AUTO"` | 若配置了自定义 APDU 则下发 `0x20`，否则下发 `0x00` | **默认推荐**：纯 UID 门禁读头在 `0x00`（Type 2 Tag，不触发 ISO-DEP RATS 握手）下防冲突选卡最快、兼容性最稳；含自定义 AID/APDU 时自动升为 `0x20` |
| `SakCompatMode.ISO_DEP_20` | `"ISO_DEP_20"` | 强制 `0x20` | 针对要求 `ISO-DEP (Type 4A)` 激活握手或需要路由至 `P26HostApduService` 响应 APDU 的 CPU 门禁读头 |
| `SakCompatMode.RAW_SAK` | `"RAW_SAK"` | 原样透传 `card.sakByte`（如 `0x08` / `0x18`） | 供个别强校验原始 `SAK == 0x08` 的老旧门禁读头在 `st21nfc_fw7.bin` 固件上实测选用 |

### 3.3 路由接管与回调防死锁守则

1. **路由表重定向**：
   - 激活门禁模拟时，调用 `oemExt.overwriteRoutingTable(ROUTE_DH, ROUTE_DH, ROUTE_DH, ROUTE_UNSET)` 将 Listen-A 技术路由与 ISO-DEP 协议路由强制指向设备主机 `DH (0x00)`（覆盖默认的 `UICC` 路由）。
   - 暂停让位支付时，恢复默认路由表并释放自定义 Tag 模拟。
2. **严禁阻塞 `NfcService` 看门狗**：
   - 注册 `NfcOemExtension.Callback` 监听 `onRfFieldDetected` 与 `onCardEmulationActivated(true)` 以触发 `VibrationEffect.createPredefined(EFFECT_CLICK)` 清脆震动、记录刷卡日志及驱动卡面脉冲波纹。
   - 所有带 `Consumer<Boolean>` 返回值的同步拦截回调（如 `onTagDispatch`、`onRoutingChanged`、`onHceEventReceived` 等）**必须在毫秒级立即调用 `isSkipped.accept(false)`**，绝不在回调线程内做耗时 I/O，避免触发 `NfcService` 2000ms 超时看门狗。
3. **前台作用域注册回调（防杀后台触发 `NfcService.restartStack()`）**：
   - AOSP `NfcService.registerOemExtensionCallback` 会对客户端 Binder 挂载 `mOemExtensionCbDeathRecipient`（`linkToDeath`）；若进程在仍持有回调时被最近任务划掉或系统强杀，死亡通知会立即调用 `NfcService.restartStack()` 重启整个 NFC 协议栈，将已固化在 `ST21NFC` 芯片 RAM 内的固定门禁 `LA_NFCID1` 冲刷回随机 `08:XX:XX:XX`。
   - 因此 `NfcOemExtension.Callback` **严格限定在 `WalletMainActivity` 前台可见期间（`onResume` -> `onPause`）注册**；退至后台或锁屏时同步调用 `unregisterCallback` 解除 `linkToDeath`。杀掉后台后应用进程 0 MB 驻留，`ST21NFC` 芯片与 `com.android.nfc` 继续保持固定门禁模拟不中断；开机（`LOCKED_BOOT_COMPLETED` / `BOOT_COMPLETED` / `USER_UNLOCKED`）、读卡弹窗关闭及下拉磁贴检测到 NFC 重开时均自动校验 `routingStatus.defaultOffHostRoute == ROUTE_DH` 并幂等自愈重挂。

---

## 4. 1:1 方屏（`498dp × 498dp`）视觉与布局体系

针对 P26 `1440×1440 @ 416dpi`（逻辑视口约 `498dp × 498dp`）的正方形屏幕特征（横向宽裕、纵向紧凑），采用 **BB10 Passport 商务拟物上下双层舱 + 右侧实体按键栏**一屏无滚动布局：

| 纵向分区 | 高度预算 | 视觉与交互定义 |
| :--- | :--- | :--- |
| **顶栏状态舱 (BB10 Bevel Header)** | `44dp` | 深灰拉丝金属渐变条（`#232830 -> #171B21`，顶部 `1dp` 高光棱线）。左侧呼吸灯圆点实时指示 `● 模拟就绪 · 息屏可用`（翠绿）/ `◐ 已暂停 · Google Pay 优先`（琥珀黄）/ `○ NFC 未开启`；右侧常驻 `[⇄ 让位支付]` 与 `[＋ 录卡]` 斜切金属按钮。 |
| **上半主舞台 (Active Card + Tactile Rail)** | `~248dp` | **左侧（占宽 ~76%）**：标准银行卡比例（`1.586:1`）高质感门禁卡面悬浮于碳纤维暗纹凹槽之上，展示槽位键帽标 `[1]`、场景分类徽标、卡片名称、底部烫金/烫银等宽字体 `UID`、`SAK · ATQA` 与 `上次刷卡时间`；右上角非接波纹图标在检测到读头射频场时扩散双层翠绿/鎏金脉冲环。<br>**右侧（占宽 ~24%，`96dp`）**：纵向排列 3 枚 BB10 倒角实体感功能键——`[激活/暂停]`、`[卡面/APDU]`、`[读卡诊断]`，充分利用 1:1 方屏横向空间。 |
| **下半卡槽坞 (Compact Card Rolodex)** | `~148dp` | 横向紧凑微缩卡槽（首屏直显 4 张常用卡，超出支持横向吸附滑动及电容键盘左右滑动选焦），高亮当前激活卡并微抬升 `2dp`。 |
| **底部键盘提示条 (Keyboard Micro-Bar)** | `28dp` | 经典黑莓底栏等宽键位引导：`[Alt+九宫/1-9] 秒切卡片  [Space] 支付让位  [N] 录卡  [D] 诊断`。 |

### 五款内置商务拟物卡面材质（`CardSkin`）

1. **黑金拉丝 (`OBSIDIAN_GOLD`)**：暗夜碳纤底纹 + 香槟金边框与烫金字符（适合主园区/公司工卡 `OFFICE`）
2. **钛银金属 (`ANODIZED_TITANIUM`)**：阳极氧化冷灰斜拉丝 + 冰蓝射频徽标（适合实验室/写字楼）
3. **深海蓝陶 (`MIDNIGHT_CERAMIC`)**：深海藏蓝缎面 + 银白饰条（适合住宅小区单元门 `COMMUNITY`）
4. **祖母绿徽章 (`RACING_EMERALD`)**：暗调墨绿 + 黄铜铭牌（适合地库道闸/车库卡 `GARAGE`）
5. **勃艮第暗红 (`EXECUTIVE_BURGUNDY`)**：深酒红金属漆 + 纯银等宽字印（适合高管门禁/自定义 CPU 卡 `CUSTOM_CPU`）

---

## 5. P26 30 键 Passport 物理全键盘与电容触控联动

Zinwa P26 内置 `aw95016` 驱动的 **3 行 30 键 Passport 物理全键盘**（无独立顶部数字行，物理 `ALT` 键扫描码 `222` 映射为 `KEYCODE_ALT_LEFT`）：

```text
第 1 行: [ Q ] [ W(1) ] [ E(2) ] [ R(3) ] [ T ] [ Y ] [ U ] [ I ] [ O ] [ P ]
第 2 行: [ A ] [ S(4) ] [ D(5) ] [ F(6) ] [ G ] [ H ] [ J ] [ K ] [ L ] [ DEL ]
第 3 行: [ ALT ] [ Z(7) ] [ X(8) ] [ C(9) ] [ V ] [ SPACE ] [ B ] [ N ] [ M ] [ ENTER ]
```

为了在无顶部独立数字行的硬件形态下实现单手极速盲切，`WalletMainActivity` 键盘引擎同时兼容三种卡槽选择手势与全局单键指令：

| 物理按键 / 组合手势 | 映射目标 | 交互行为 |
| :--- | :--- | :--- |
| **`KEYCODE_1` .. `KEYCODE_9`** | 卡槽 `1` .. `9` | 若系统层 KCM/输入法已转换出数字键码，直接秒切并激活对应卡槽 |
| **按住 `Alt` + `W/E/R/S/D/F/Z/X/C`** | 卡槽 `1` .. `9` | 组合键直映左侧 3×3 丝印数字九宫格（`W=1, E=2, R=3, S=4, D=5, F=6, Z=7, X=8, C=9`），立即激活对应槽位门禁卡并震动确认 |
| **Sticky `Alt`（单击一下 `Alt` 松开，再按 `W/E/R/S/D/F/Z/X/C`）** | 卡槽 `1` .. `9` | 单手拇指免长按粘滞模式：单按 `ALT_LEFT` 进入一次粘滞态，紧接着敲击九宫格字母键同样映射为数字槽位 `1..9`（按其他键或超时自动解除粘滞） |
| **`Space`（空格键）** | 激活 ↔ 让位支付 | 一键切换「当前门禁卡模拟激活 ↔ 暂停模拟（Google Wallet 支付优先）」 |
| **`DPAD_LEFT` / `DPAD_RIGHT`** | 左右选焦 | 电容触控键盘左右轻扫或方向键顺滑移动下半卡槽坞焦点 |
| **`Enter`（回车键）** | 激活选中卡 | 立即激活当前焦点所在的门禁卡槽 |
| **`N`** | 贴卡录入 | 拉起「贴卡智能诊断与录入」抽屉（注意：`N` 不在九宫数字区内，零冲突） |
| **`D`（无 `Alt` 修饰时）** | 读卡诊断 | 拉起纯「读卡诊断器」面板（有 `Alt`/粘滞 `Alt` 时优先映射为卡槽 `5`） |
| **`E`（无 `Alt` 修饰时）** | 编辑卡片 | 打开当前激活卡片的名称、分类、材质、兼容档位与自定义 APDU 编辑器（有 `Alt`/粘滞 `Alt` 时优先映射为卡槽 `2`） |
| **`Del` / `Backspace`** | 删除卡片 | 弹出当前卡片安全删除确认对话框 |

---

## 6. 智能读卡与 M1 扇区加密诚实诊断规则

贴卡录入或诊断时通过 `NfcAdapter.enableReaderMode` 捕获 `Tag`，由 `TagDiagnosticEngine` 按以下规则诚实判定 `EncryptionVerdict`：

1. **特殊 4 字节 `0x08` 随机 RID 前缀冲突拦截（`UNSUPPORTED_RANDOM_RID_08`）**：
   - 若检测到 `uid.size == 4 && (uid[0].toInt() and 0xFF) == 0x08`：依据 ISO/IEC 14443-3 规范，4 字节 `0x08` 首字节保留给动态随机 RID，NFC 控制器固件会将其视为随机卡号而非固定 UID。界面立即给出红色协议限制说明，避免用户误以为硬件故障。
2. **`MifareClassic` 扇区密钥探测（如 `SAK = 0x08 / 0x18`）**：
   - 自动使用 3 组公开出厂默认密钥（`FFFFFFFFFFFF`、`A0A1A2A3A4A5`、`D3F7D3F7D3F7`）轮询鉴权全部 16/40 个扇区：
   - **全扇区默认密钥鉴权通过且非 0 扇区无私有非零业务块** -> `PLAIN_UID_READY`（🟢 **未加密普通 IC 卡，完美支持固定 UID 模拟**）。
   - **任一扇区默认密钥鉴权失败，或非 0 扇区检出非空业务数据** -> `M1_SECTOR_ENCRYPTED_UID_ONLY`（🟡 **检测到第 X 扇区加密，仅支持模拟固定 UID**）：明确提示用户已提取固定卡号，若物业读头仅校验 UID 仍可直接刷开；若读头严格执行 Crypto-1 扇区认证，因 P26 无板载 Mifare eSE 将无法通过，建议保存后贴门禁实测一次。
3. **`IsoDep` Type 4A CPU 卡（`SAK = 0x20` 等）**：
   - 提取 `UID`、`ATQA`、`SAK` 及 `HistoricalBytes`，标记 `ISO_DEP_CPU_CARD`（🔵 **ISO-DEP CPU 卡**），支持固定 UID 模拟或绑定自定义 `AID -> Response APDU`（默认演示 AID `F0503236444F4F52`，并支持动态注册 `CATEGORY_OTHER` AID）。
4. **其他 NFC-A / 复合标签**：
   - 归类为 `OTHER_TAG`，若 UID 长度为合法 4 / 7 / 10 字节且无 `0x08` 冲突，同样允许提取固定 UID 进行模拟尝试。

---

## 7. 编译测试与 `p26-dev` 快速上机工作流

### 7.1 纯 Kotlin 主机单元测试（`P26NfcWalletHostTests`）

`HexUtils.kt`、`Models.kt` 与 `NciParamMapper.kt` 保持 **100% 纯 Kotlin（零 `android.*` 依赖）**，通过 Soong `java_test_host` 在开发机 JVM 上毫秒级回归：

```bash
export PATH="$HOME/.local/bin:$HOME/.local/share/jdks/jdk-17/bin:$PATH"
export JAVA_HOME="$HOME/.local/share/jdks/jdk-17"
export USE_CCACHE=1 CCACHE_EXEC="$HOME/.local/bin/ccache"
source build/envsetup.sh
lunch lineage_P26-cp2a-userdebug
m P26NfcWalletHostTests
```

### 7.2 P26 真机单模块极速热更（`p26-dev`）

日常开发验证无需刷入完整 OTA 包或清除数据/GApps，直接使用 `p26-dev` 推送至 `/system_ext/priv-app/P26NfcWallet`：

```bash
# 首次刷机后执行一次挂载可写 overlay
.agents/skills/p26-build-sync/scripts/p26-fast-dev.sh remount

# 首次新增 privapp-permissions 白名单或修改 AndroidManifest 组件时，带 --reboot 推送
.agents/skills/p26-build-sync/scripts/p26-fast-dev.sh push P26NfcWallet -p system_ext --reboot

# 后续纯 UI / 业务逻辑迭代：
# - userdebug 固件：通过 p26-dev 免重启推送
.agents/skills/p26-build-sync/scripts/p26-fast-dev.sh push P26NfcWallet -p system_ext --no-reboot
adb shell am force-stop org.p26.nfcwallet
# - user 正式版固件（相同 platform 签名）：无需 Root 或重刷 OTA，直接覆盖升级特权应用
adb install -r out/target/product/P26/system_ext/priv-app/P26NfcWallet/P26NfcWallet.apk

# 实时观察 ST21NFC HAL、NfcService 与卡包日志
adb logcat -s StNfcHal com.android.nfc NfcService P26NfcWallet
```

### 7.3 `1440×1440 @ 416dpi` 方屏模拟器隔离校验

如需在无真机连接时验证 1:1 方屏极端字号与多卡槽 UI 排版，**必须显式指定 `OUT_DIR=out_emu`**，严禁污染真机默认 `out/` 编译缓存：

```bash
export OUT_DIR=out_emu WITH_ADB_INSECURE=true
source build/envsetup.sh
lunch lineage_sdk_phone_x86_64-cp2a-userdebug
m P26NfcWallet
```
