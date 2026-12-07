# Access Cards (`P26NfcWallet`)

面向 AOSP / LineageOS 的原生系统特权级 **NFC 门禁卡包与标签诊断应用**（安装路径 `/system_ext/priv-app/P26NfcWallet`，包名 `org.p26.nfcwallet`）。

## 核心特性

- **NCI 2.0 固定卡号模拟**：支持 4 / 7 / 10 字节固定 `LA_NFCID1 (0x33)`、`ATQA (0x30/0x31)`、`SAK (0x32)` 及 `ATS Historical Bytes (0x59)` 下发，并自动将 Listen-A / ISO-DEP 默认路由重定向至主机 `DH (0x00)`。
- **0 MB 杀后台硬件保持 & Direct Boot 息屏直刷**：退至后台立即解除 Binder `linkToDeath`，划掉杀后台后应用进程零驻留、NFC 芯片持续被动模拟（零额外待机耗电）；采用 Device-Protected Storage，手机重启未解锁（BFU）即可自动恢复模拟。
- **移动支付一键让位**：主页总开关与快捷设置磁贴（QS Tile）支持一键暂停门禁模拟、释放默认路由给 Google Wallet 等标准 HCE 支付应用。
- **M1 扇区加密探测 & 可选 HCE APDU**：贴卡录入时自动轮询全部 MIFARE Classic 扇区默认密钥并给出真实可用性评估；支持为自建 Type-4A CPU 门禁读头绑定自定义 `SELECT AID -> Response APDU`。
- **原生 Material 3 UI & 双后端跨版本兼容**：支持深浅色与壁纸动态取色（Dynamic Color），自动检测设备是否带物理全键盘显隐快捷键提示；同一套代码同时支持 **Android 16+ 零补丁接入**与 **Android 14 AOSP 轻量补丁接入**。

---

## ⚠️ 无法满足的场景与底层技术原因（必读）

集成或使用前请明确以下**无法通过本应用解决**的硬件与协议限制：

1. **不支持破解或模拟强校验 MIFARE Classic (`Crypto-1`) 扇区密文的加密门禁卡**
   - **原因**：M1 卡的 `Crypto-1` 三次互认鉴权运行在 ISO/IEC 14443-3 链路层（含非标准加密奇偶校验帧），而 Android 主机卡模拟（HCE）仅接管 ISO/IEC 14443-4（`ISO-DEP` APDU）层。在没有独立板载安全芯片（eSE）及厂商专有 Mifare 模拟固件的常规 NCI 控制器（如 `ST21NFC`、普通 `NXP` 控制器）上，应用层软件无法响应读头的扇区密钥挑战。
   - **实际表现**：应用录入加密 M1 卡时会提示「扇区已加密 · 仅模拟固定卡号」。若物业读头仅校验 UID 仍可正常开门；若读头校验扇区密文则必定刷卡失败。
2. **不支持模拟首字节为 `0x08` 的 4 字节固定卡号（`08:XX:XX:XX`）**
   - **原因**：ISO/IEC 14443-3 与 NFC Forum NCI 2.0 规范将首字节为 `0x08` 的 4 字节 NFCID1 强制保留给「动态随机 RID」，NFC 控制器固件遇到该前缀会按随机卡号处理，无法固定输出。
3. **门禁模拟激活期间，无法同时响应 Google Wallet 等默认 HCE 移动支付**
   - **原因**：纯 UID 门禁读头通常要求 `NFCC_CONFIG_CONTROL (0x85) = 0x00` 且 `LA_SEL_INFO (0x32) = 0x00`（Type 2 Tag 防冲突直通，不进入 ISO-DEP 握手），这与移动支付依赖的 `ISO-DEP (0x20)` 协议路由在射频防冲突阶段互斥，因此两者只能通过主页总开关或下拉磁贴**分时切换**。
4. **不支持作为普通第三方 APK 安装，亦无法「零系统补丁」运行在原版 Android 14 及以下系统**
   - **原因**：写 NCI 核心配置与覆盖路由表属于高危射频管理操作，强依赖系统 `platform` 签名与 `WRITE_SECURE_SETTINGS` 特权白名单。此外，AOSP 直到 Android 15 QPR2 / Android 16 才在 `@SystemApi` 中开放 `NfcOemExtension.emulateNfcTechnologyATag`；原版 Android 14 框架层无此通道，必须配合本仓库 `patches/android-14/` 补丁编译。
5. **无法与后台常驻独占 `NfcOemExtension` 的商业闭源原厂钱包共存**
   - **原因**：AOSP `NfcService` 全局只允许单个特权回调持有 `NfcOemExtension`。在 AOSP / LineageOS 等类原生 ROM 上无任何冲突；但若目标 ROM 已预装常驻抢占该扩展接口的商业原厂钱包，则会产生控制权冲突。
6. **能否「息屏刷卡」受限于目标机型底层的 NFC 厂商供电配置**
   - **原因**：若目标设备 `/vendor/etc/libnfc-*.conf` 将息屏电源状态配置为彻底断电（如 `SCREEN_OFF_POWER_STATE=0` 或未开启 `CE_ON_SCREEN_OFF_STATE=1`），屏幕关闭后 NFC 芯片射频场检测器断电，任何上层应用都无法在息屏时被读头唤醒。

---

## 系统集成指南

同一份源码兼容 **Android 16+（API 36+）** 与 **Android 14 AOSP（API 34）**，无需修改 `Android.bp` 或业务代码。

### 1. 放入源码树并声明编译模块（通用步骤）

将本仓库克隆至源码树 `packages/apps/P26NfcWallet`，并在目标机型的 `device.mk`（或 `vendor/extra/product.mk`）中加入：

```makefile
PRODUCT_PACKAGES += \
    P26NfcWallet
```

> `Android.bp` 已内置 `certificate: "platform"`、`system_ext_specific: true` 及 `required: ["privapp_whitelist_org.p26.nfcwallet"]`，会自动安装特权白名单至 `/system_ext/etc/permissions/org.p26.nfcwallet.xml` 并复用系统标准 `platform_app` SELinux 域，**无需编写任何额外 sepolicy**。

---

### 2A. Android 16+（AOSP 16 / LineageOS 23.2 / 24.0）接入

- **无需打任何系统补丁**。
- 运行时 `NfcControllerBridge` 会自动识别系统自带的 `@SystemApi android.nfc.NfcOemExtension` 并直接驱动底层 NCI 配置。

---

### 2B. Android 14 AOSP（API 34 / LineageOS 21.0）接入

Android 14 原版缺少 `NfcOemExtension`，需向 `system/nfc` 与 `packages/apps/Nfc` 打入 [`patches/android-14/`](patches/android-14/) 下的两份轻量补丁（**不修改 `frameworks/base`，无需执行 `m update-api`**）：

```bash
# 1. 允许 libnfc-nci 锁定上层下发的自定义 Listen-A 参数（防止 RF Discovery 重启时覆写 LA_SEL_INFO）
git -C system/nfc apply -3 packages/apps/P26NfcWallet/patches/android-14/0001-system-nfc-support-custom-Listen-A-NCI-config.patch

# 2. 在 com.android.nfc 内暴露受 WRITE_SECURE_SETTINGS 保护的 Listen-A 配置 Provider (content://com.android.nfc.listen_a_ext)
git -C packages/apps/Nfc apply -3 packages/apps/P26NfcWallet/patches/android-14/0002-packages-apps-Nfc-expose-privileged-Listen-A-provider.patch
```

> 若目标分支行号略有偏移，可加上 `--reject` 或按补丁内新增函数手工合入；编译时执行 `m libnfc-nci NfcNci P26NfcWallet` 即可。运行时 `NfcControllerBridge` 检测到无 `NfcOemExtension` 会自动无缝切换至 `content://com.android.nfc.listen_a_ext` 后端。

---

### 3. 目标机型息屏刷卡配置核查（移植新硬件必查）

在目标机型的 `vendor/<oem>/<device>/.../etc/libnfc-nci.conf`（或芯片对应的 `libnfc-hal-st.conf` / `libnfc-nxp.conf`）中，确认已开启息屏卡模拟供电：

```ini
# 允许息屏状态下保持被动卡模拟监听
CE_ON_SCREEN_OFF_STATE=1
# 息屏保持供电或进入低功耗卡模拟态（依 HAL 定义通常为 1 或 2，不可为 0）
SCREEN_OFF_POWER_STATE=1
```

---

## 编译与单元测试

```bash
source build/envsetup.sh
lunch <target>-userdebug

# 编译系统特权 APK 与主机侧纯 Kotlin 单元测试（零 Android 设备依赖）
m P26NfcWallet P26NfcWalletHostTests

# 在相同 platform 签名固件上免重刷极速覆盖升级
adb install -r $ANDROID_PRODUCT_OUT/system_ext/priv-app/P26NfcWallet/P26NfcWallet.apk
```
