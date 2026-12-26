# HyperChanger × Glasmio 0.1.7 重构交接文档（Agent Handoff）

> **文档日期**：2026-12-27  
> **适用对象**：接手本项目的任意 AI Coding Agent（Codex / Claude Code / Antigravity 等）  
> **当前分支**：`feat/glasmio-refactor`（个人 Fork `origin`：`https://github.com/Hollowden/HyperChanger.git`）  
> **当前状态**：**阶段 1 已真机验收通过**；**阶段 2 已编码完成并通过 Kotlin `2.4.21` 零错误零警告编译与深度静态自查**，等待 Release R8 合包与真机验收（以及可选的本地 GPT 二次复检）。

---

## 0. 接手 Agent 必读铁律（红线，违反即事故）

1. **编译 / 打包 / 安装铁律**：**未经用户明确允许，绝不擅自编译、打包、安装 APK**。
2. **系统安全铁律**：**绝不擅自重启 `com.android.systemui`、重启手机或向手机发送模拟点击**。
3. **远端安全铁律**：仅向个人 Fork **`origin`**（`https://github.com/Hollowden/HyperChanger.git`）推送；**严禁向 `upstream`（`ColdP/HyperChanger`）执行 push**。
4. **双进程隔离铁律**：Glasmio / Compose / AGSL 代码**严格留在模块 App 进程**；**严禁**将 `GlassAppearance`、`Backdrop`、`GlasmioTheme` 等类型引入 `HookSettings` 或任何 Xposed Hook 目标进程（`SystemUiHooks`、`ControlCenterHooks`、`NotificationHooks` 等）。
5. **上游低冲突铁律**：新增 Glasmio 代码全部收敛在独立包 `btm.m.os4.systemuihook.glasmio`，在宿主文件中仅保留统一共享组件路由（极薄切口），严禁在具体业务页面里散落大量 `if (style == GLASMIO)`，以便未来低成本 `cherry-pick` 上游 `ColdP/HyperChanger` 的新增功能。
6. **Shell 环境注意**：本机为 Windows PowerShell 5.1，**不要使用 `&&` / `||`**（用 `;` 并检查 `$LASTEXITCODE`）。

---

## 1. 仓库、分支与里程碑基线

- **本地工作目录**：`D:\Codex Workplace\.inspect\HyperChanger-kzg-compare`
- **个人 Fork 远端（`origin`）**：`https://github.com/Hollowden/HyperChanger.git`
- **上游远端（`upstream`）**：`https://github.com/ColdP/HyperChanger.git`
- **Git 代理提示**：全局 git config 中残留了旧代理 `socks5://127.0.0.1:7890`，本机实际活跃代理为 `http://127.0.0.1:17890`。执行联网 git 命令时建议显式覆写：
  ```powershell
  git -c http.proxy=http://127.0.0.1:17890 -c https.proxy=http://127.0.0.1:17890 push origin feat/glasmio-refactor
  ```

### 提交链与永久标签（按时间倒序）

| Tag / 分支 | Commit | 说明 | 验收状态 |
|---|---|---|---|
| `glasmio-phase2-compiled` (`feat/glasmio-refactor`) | `c86c125` | 阶段 2：全应用 `AppPage` 底色与渐进模糊顶栏、40+ `WindowDialog`、设置页 `ServiceCard`、`SeamlessCard`、首页 `HomeSearchOverlay`、`GlassToolbarIconButton` 48dp 热区与 `Switch` 无障碍去重 | Kotlin `2.4.21` 零错零警编译通过，深度静态自查通过；**待 Release R8 合包 + 真机验收** |
| `glasmio-phase1-verified` | `53d85c7` | 阶段 1：接入 `Glasmio 0.1.7`、升级对齐 Kotlin `2.4.21`、全新悬浮液态玻璃底栏、统一 Switch/Slider/Arrow/Dropdown/Group 路由、彻底干掉协议动态验证码并改沉浸式勾选页、历经 2 轮本地 GPT 深度审查修复闭环 | **已真机安装并获用户确认“非常好”** |
| `stable-before-glasmio` | `0485b8d` | 重构前稳定基线：6 项 SystemUI 内存泄漏/ANR/卡顿修复 + 锁屏折叠通知展开变方形圆角修复 | **已真机验收通过** |
| `origin/main` | `5e78f8d` | 此前合入桌面 311 与 v1.2.3_kaltsit 历史基线 | 历史存档 |

---

## 2. 用户总体需求与 4 阶段路线

1. **先完整走通 `NEORUAA/Glasmio` 方案重构**，成功后再探索并行引入 `feice11/mochi-compose` 方案；
2. **保留随时一键切回原版 `Hyper`（MIUIX）/ `Color`（COUI）外壳的能力**（位于「设置 → 外观 / 主题与颜色 → 界面风格」）；
3. **彻底移除首次引导（OOBE）与非 HyperOS 4 警告弹窗中繁琐的“协议底部找动态验证码并输入”流程**，改为沉浸式协议入口 + 必选勾选框「我已阅读并同意…」即可继续（**已完成**）；
4. **未来仍能顺利合并上游 `ColdP/HyperChanger` 的新增非冲突功能**；
5. **4 阶段路线**：
   - **阶段 1（✅ 已完成并真机验收）**：Glasmio `0.1.7` 外壳、通用组件路由、悬浮底栏、无验证码 OOBE、Kotlin `2.4.21` 对齐。
   - **阶段 2（🟡 代码已完且编译通过，待 R8 合包与真机验收）**：核心公共枢纽深度 Glasmio 化（`AppPage` 渐进模糊顶栏与统一底色、全应用 40+ 弹窗 `WindowDialog`、`ServiceCard`、`SeamlessCard`、首页全屏搜索 `HomeSearchOverlay`、顶栏自定义动作按钮与 O7/O8 无障碍精雕）。
   - **阶段 3（⏳ 待开始）**：SystemUI / 控制中心 / 通知中心等 Hook 侧液态玻璃引擎解耦与优化、APK 体积瘦身评估（目前 `glasmio-icons` 完整 `assets/glasmio/sfcompose/*.sfc` 占约 75 MB，成品 R8 APK 为 94.06 MB；若需瘦身可评估按需保留已用图标分片或替换为轻量图标方案）。
   - **阶段 4（⏳ 待开始）**：在 Glasmio 彻底稳定后，并行探索接入 `feice11/mochi-compose` 风格方案。

---

## 3. 核心架构、文件地图与防踩坑红线

### 3.1 RenderNode / LayerBackdrop 采样隔离架构（重中之重）

HyperOS RenderThread 对 `LayerBackdrop` 循环采样零容忍（一旦被录制树中的节点反向采样录制它自身的 `LayerBackdrop`，会直接触发 RenderThread 崩溃）。本项目严格执行以下三层隔离：

```text
GlasmioAppThemeWrapper
│
├─ 外层纯色 Backdrop A（sampledColor = glassColors.groupedBackground）
│
└─ GlasmioShellBackdropHost（位于 MainActivity.Shell）
   ├─ sampledContent → 录制 Shell Backdrop B
   │  ├─ GlasmioBackdropProvider(outerBackdrop = A)   // 保护页内 Switch/Slider 绝不自采样
   │  ├─ LocalBlurBackdrop = B
   │  └─ AppPage（每个一级/二级页面独立实例化）
   │     ├─ 录制层 GlasmioPageRecordedContent → 录制 Page Backdrop C
   │     │  ├─ GlasmioBackdropProvider(outerBackdrop = A)  // 保护页内普通控件
   │     │  └─ LocalBlurBackdrop = C                       // 供 Popup 级联菜单跨窗采样
   │     ├─ 兄弟节点 1：Scaffold topBar（GlasmioTopBarBackground + 返回/刷新/Toolbar 按钮）→ 消费 C
   │     ├─ 兄弟节点 2：DialogLayout（WindowDialog 独立浮层）→ 消费 C（LocalBlurBackdrop）
   │     └─ 兄弟节点 3：overlay()（HomeSearchOverlay）→ 消费 C（LocalBlurBackdrop）
   │
   └─ overlayContent → GlasmioMainBottomBar（悬浮胶囊导航 + 搜索圆球）→ 消费 B
```

### 3.2 Glasmio `0.1.7` 实战防踩坑清单

1. **绝不使用 `@RestrictTo(LIBRARY_GROUP)` 内部 API**：如 `LocalControlLensHostBackdrop` 已被移除，统一使用公开 API `GlasmioBackdropProvider(backdrop = outerBackdrop)`。
2. **`GlasmioSlider` 严禁显式传入外部 `LayerBackdrop`**：保持默认 `emptyBackdrop()` 即可自动读取 `GlasmioGroupedList` 的 `controlLensCardBackground`；且必须做 `value`/`valueRange` 有限值与 `span > 0f` 校验防 `require` 崩溃，`steps in 1..1000` 优先使用原生 `GlasmioSliderTrackConfiguration`。
3. **关键包名与属性名（已实编译踩坑验证）**：
   - 连续曲率超圆角：`com.kyant.capsule.ContinuousRoundedRectangle`（**不是** `io.github.kyant.shapes`）；
   - 分组卡片背景色：`LocalGlassColors.current.elevatedBackground`（**不是** `groupedItemBackground`）；
   - 页面底色：`LocalGlassColors.current.groupedBackground`；
   - `Modifier.navigationGlassBackground(...)` 无需手动传内部 `materialContext`，留默认即可；
   - `Glasmio` 渐进模糊修饰符：`Modifier.progressiveBlurBackdrop(backdrop, active, alpha = { ... }, maxRadius)`，配合 `remember` 缓存的渐变 `Brush` 可实现滚动零对象分配。
4. **风格切换保活**：`AppInterfaceTheme` 与 `MainActivity.Shell` 均使用 `rememberUpdatedState` + `movableContentOf` 保活内容子树，连续切换 `Glasmio ↔ Hyper ↔ Color` 不会重置列表滚动位置。
5. **老用户配置注意**：用户手机原有 `hyper_system_ui_hook.xml` 中保存着 `app_interface_style = "hyper"`，为尊重老配置未强行覆写，用户已在设置内手动切换至 `Glasmio 液态玻璃`；新装无记录时默认进入 `GLASMIO`，导入缺少该字段的历史旧预设时兼容回退 `HYPER`。
6. **`LocalAppInterfaceStyle` 安全默认值**：`staticCompositionLocalOf` 默认值保持 `AppInterfaceStyle.HYPER`，避免未经过 `AppInterfaceTheme` 的孤立视图/预览误触发 `LocalGlassBackdrop` 异常。

### 3.3 文件改动地图

- **独立 Glasmio 包**（`app/src/main/java/btm/m/os4/systemuihook/glasmio/`）：
  - `GlasmioThemeBridge.kt`：`GlasmioAppThemeWrapper`、`GlasmioShellBackdropHost`、`LocalGlasmioPageBackdrop`
  - `GlasmioBottomBar.kt`：`GlasmioMainBottomBar`（悬浮胶囊导航栏 + 独立搜索圆球、窄屏防挤压、搜索退场禁点与无障碍隐藏）
  - `GlasmioInterfaceComponents.kt`：`GlasmioGroupCard`、`GlasmioSwitchPreferenceRow`（O7 语义去重）、`GlasmioArrowPreferenceRow`、`GlasmioSliderPreferenceRow`、`GlasmioDropdownPreferenceRow`、`GlasmioTopBarBackButton` / `RefreshButton`（48dp 热区 + 页面 Backdrop 采样）、`GlasmioPrimaryPillButton`
  - `GlasmioPageComponents.kt`（阶段 2 新增）：`rememberGlasmioPageBackdrop`、`GlasmioPageRecordedContent`、`GlasmioTopBarBackground`、`GlasmioTopBarIconActionButton`、`GlasmioServiceStatusCard`、`rememberGlasmioDialogShape`、`Modifier.glasmioDialogSurface`、`Modifier.glasmioSearchGlassSurface`、`GlasmioSearchCloseCircleButton`
  - `GlasmioOobeAgreements.kt`：无验证码沉浸式液态玻璃协议确认页与深浅自适应勾选卡片
- **宿主薄切口文件**：
  - `build.gradle.kts`：AGP `9.2.1` + 显式对齐 `kotlin-gradle-plugin:2.4.21` 与 `org.jetbrains.kotlin.plugin.compose:2.4.21`
  - `app/build.gradle.kts`：引入 `io.github.neoruaa.glasmio:glasmio-{core,glass,ui,preference,icons}:0.1.7`（**刻意不引入**含 navigation3 冲突风险的 `glasmio-scaffold`），并将 `io.github.kyant0:shapes` 对齐至 `1.2.1`
  - `AppInterfaceStyleSettings.kt`：新增 `GLASMIO` 枚举（追加在末尾保持原 `HYPER=0/COLOR=1` 序号）、展示排序优先 Glasmio、类型容错读取与历史预设兼容
  - `AppInterfaceComponents.kt`：`AppInterfaceTheme`、`InterfaceSwitch/Arrow/SliderPreference` 路由
  - `GlassDropdownMenu.kt`：`GLASMIO` 转发至 `GlasmioDropdownPreferenceRow`
  - `Oobe.kt`：彻底移除 `CaptchaDialog` 与验证码参数，三重校验 `agreementsAccepted`
  - `MainActivity.kt`：彻底移除残留验证码与修复 `OsWarningDialog`（`acceptedOsVersion` 绑定版本）、`Shell` 跨风格保活与搜索防竞态、`AppPage` 页面级 Backdrop 与渐进模糊顶栏、`ServiceCard` / `GlassToolbarIconButton` / `Group` 路由
  - `SeamlessCard.kt`：`GLASMIO` 下连续超圆角 26dp 与 `elevatedBackground`（保留自定义彩色卡原色）
  - `GlassWindowDialog.kt`：`WindowDialog` 接入 `glasmioDialogSurface`（保留预测性返回与键盘避让）
  - `HomeSearchOverlay.kt`：`GLASMIO` 下搜索卡片、输入胶囊、关闭圆球与标题配色统一
  - 语言文件：`app/src/main/assets/languages/en.json`、`ja.json`、`languages/example.json`（均已补齐新增翻译键并通过 JSON 校验）

---

## 4. 构建、R8 合包与真机调试速查

### 4.1 环境与版本
- **Gradle**：`9.6.1`
- **AGP**：`9.2.1`（启用内置 Kotlin）
- **Kotlin & Compose Compiler**：`2.4.21`
- **compileSdk / targetSdk / minSdk**：`37 / 37 / 35`
- **NDK**：`rootProject.file(".build-tmp/android-ndk-r30")`
- **应用包名**：`kzg.os4.systemuihook`（`versionName = "1.2.3_kaltsit"`）
- **真机无线 ADB 设备名**：`adb-8a942c35-BnNJqT._adb-tls-connect._tcp`（小米 17 PM / `model:2509FPN0BC`，以 `adb devices -l` 为准）

### 4.2 标准构建与 R8 合包命令（PowerShell 5.1，**仅在用户明确允许后执行**）

```powershell
# 1. 快速验证 Kotlin 编译
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
Set-Location 'D:\Codex Workplace\.inspect\HyperChanger-kzg-compare'
.\gradlew.bat :app:compileReleaseKotlin --no-daemon `
  -PreleaseStoreFile="$env:USERPROFILE\.android\debug.keystore" `
  -PreleaseStorePassword=android -PreleaseKeyAlias=androiddebugkey -PreleaseKeyPassword=android

# 2. 完整 Release 构建（含 R8 混淆与 Lint）
.\gradlew.bat :app:assembleRelease --no-daemon `
  -PreleaseStoreFile="$env:USERPROFILE\.android\debug.keystore" `
  -PreleaseStorePassword=android -PreleaseKeyAlias=androiddebugkey -PreleaseKeyPassword=android

# 3. 执行 R8 合包、16KB 对齐与签名校验（合并个人 pack DEX 与 xposed 元数据）
python 'C:\Users\Xiechen\.gemini\antigravity\brain\48e48c55-5e07-40ec-84a8-293e79753f07\scratch\package_r8_kzg10.py'
# 产物：D:\Codex Workplace\output\HyperChanger-kzg-1.2.3\HyperChanger-v1.2.3_kaltsit-R8.apk

# 4. 保留数据安装到真机（绝不重启 SystemUI）
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
& $adb -s 'adb-8a942c35-BnNJqT._adb-tls-connect._tcp' install -r --no-incremental `
  'D:\Codex Workplace\output\HyperChanger-kzg-1.2.3\HyperChanger-v1.2.3_kaltsit-R8.apk'
```

> **R8 核验提醒**：Glasmio `0.1.7` 自带 `consumer-rules.pro` 保留 `LiquidMenuNativeField` JNI；阶段 1 实测 `missing_rules.txt` 为空，且 `lib/arm64-v8a/libglasmio_liquid_menu_sdf.so` 与 `META-INF/xposed/*` 完整保留。不要添加宽泛的 `-keep class io.github.neoruaa.glasmio.**` 或 `-dontwarn`。

---

## 5. 重要备份、参考源码与审查资料索引

- **用户全量配置与 12 张图片备份（2026-12-26）**：`D:\Codex Workplace\backups\HyperChanger-backup-20261226\`
  - 原生可直接一键导入「配置 + 全图片/卡面」预设包：`HyperChanger-preset-full-20261226.zip`（25.66 MB）
  - 纯 JSON 配置：`HyperChanger-preset-config-only-20261226.json`
  - 手机 Root 全量原始归档：`phone_app_data_backup.tar.gz`（含 `shared_prefs`、`files`、`databases`）+ 解压目录 `raw_app_data/`
  - 12 张按真实扩展名导出的可预览图片：`exported_images/`
  - 阶段 1 已验收成品 APK 留档：`HyperChanger-v1.2.3_kaltsit-Glasmio-Stage1-R8.apk`（94.06 MB，SHA-256 `cffcae1cacfed49dc90c204475ca37e511ff26b9c7535dae457f3b11129bcae7`）
- **Glasmio `0.1.7` 本地解压参考源码**：
  `C:\Users\Xiechen\.gemini\antigravity\brain\48e48c55-5e07-40ec-84a8-293e79753f07\scratch\glasmio-0.1.7\src\`
- **代码审查包与本地 GPT 审查报告**：
  - 阶段 1 一轮审查报告：`C:\Users\Xiechen\.gemini\antigravity\brain\48e48c55-5e07-40ec-84a8-293e79753f07\scratch\gpt_phase1_review_reply.md`
  - 阶段 1 二轮复检报告：`C:\Users\Xiechen\.gemini\antigravity\brain\48e48c55-5e07-40ec-84a8-293e79753f07\scratch\gpt_phase1_r2_review_reply.md`
  - **阶段 2 待审审查包**（已生成，48 KB，此前因本地 Codex 额度上限暂停）：`D:\Codex Workplace\output\HyperChanger-kzg-1.2.3\glasmio_phase2_gpt_review.md`

---

## 6. 接手后的推荐行动步骤

1. **先向用户确认**：是否先用 [glasmio_phase2_gpt_review.md](file:///D:/Codex%20Workplace/output/HyperChanger-kzg-1.2.3/glasmio_phase2_gpt_review.md) 对阶段 2 补跑一次外部复检，或直接获准执行 **阶段 2 Release R8 合包并安装到手机真机验收**；
2. **阶段 2 真机验收重点**：
   - 首页 / 设置页 / 任意二级子页面上下滑动时，顶部渐进模糊背景与顶栏返回 / 刷新 / 动作圆钮的实时折射与帧率（确认零 RenderThread 崩溃、无色差）；
   - 设置页顶部 `GlasmioServiceStatusCard` 在线/点击跳转表现；
   - 点击重启作用域、预设导出、文字输入等 `WindowDialog` 弹窗，验证液态玻璃表面、预测性返回手势与输入法顶起避让；
   - 点击右下角搜索圆球展开 `HomeSearchOverlay`，验证搜索卡片、输入胶囊与关闭圆球的 Glasmio 视觉与退场交互；
   - 连续切换 `Glasmio ↔ Hyper ↔ Color` 验证状态保持与零闪退。
3. **阶段 2 验收通过并打 tag `glasmio-phase2-verified` 后**：
   - 评估 APK 体积瘦身（按需精简 `glasmio-icons` 未用到的 `sfcompose/*.sfc` 资源或按用户意愿保留）；
   - 进入 **阶段 3**（SystemUI / 控制中心 / 通知中心液态玻璃引擎解耦与优化）及后续 **阶段 4**（`feice11/mochi-compose` 方案并行探索）。
