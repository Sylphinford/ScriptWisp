# ScriptWisp

ScriptWisp 是一个个人自用的 Android 自动化宿主 App：借助系统无障碍服务读取当前界面控件，按 JSON 脚本执行点击、输入、滑动、等待、断言等操作，并在出错时尝试自检恢复。脚本完全由本地数据描述，不需要写代码或注入目标应用。

当前版本：`0.3.5`（`applicationId`：`io.github.sylphinford.scriptwisp`，`minSdk 26` / `targetSdk 35`）。

> 使用前请阅读 [DISCLAIMER.md](DISCLAIMER.md)（免责声明）。

## 特性

- **JSON 脚本 DSL**：15 种操作（`launch` / `waitFor` / `tap` / `input` / `swipe` / `assert` / `sleep` / `back` / `home` / `if` / `loop` / `waitAny` / `counter` / `read` / `screenshot`），由 `contract/capabilities.json` 统一定义。
- **多种选择器**：`id`（完整 `包名:id/name` 精确匹配，或跨包/跨分身的短写 `:id/name`）、`idContains`（resource-id 子串匹配）、`text`、`textContains`、`desc`、`descContains`、`clickableDesc`、`className`，可叠加 `index`（支持 `{{var}}` 模板）、`region`、`package`。
- **模板与变量**：`{{key}}` 引用设置项或运行时变量；`{{pick:词1|词2|…}}` 随机取值；`counter` / `read` 维护运行时变量；白名单条件表达式（无 eval）。
- **错误自检 `recovery`**：找不到目标或前台应用不符时，按当前界面匹配 handler 或执行 fallback，回到目标界面并重试原步骤（最多 `maxAttempts` 次）。
- **随机偏移**：`tap` / `swipe` 的 `jitter`、`durationJitter` 降低固定落点与固定按压时长的机械特征。
- **悬浮工具条**：贴边把手 → 图标条 → 脚本窗（列表、搜索、设置表单、保存并运行）与日志窗（实时/历史、暂停/继续/停止）；截图时自动避让。
- **任务结束提醒**：脚本完成或中断（失败/手动停止）时按偏好震动或发系统通知（通知音）；首页可分别开关、调节震动时长（100–3000ms）与强度（10–100%）、测试；通知音走高优先级系统通知渠道（默认通知铃声，跟随通知音量，媒体静音不影响）。
- **本地调试端口**：App 内监听 `127.0.0.1:8765`（需 `adb forward`），配合 PC 侧 CLI 完成界面 dump、截图、校验、推送、运行与日志查看。
- **数据全部本地**：脚本、设置与运行日志都保存在设备本地，无云端依赖。

## 目录结构

```
.
├── contract/                 # DSL 契约（单一事实来源）
│   ├── capabilities.json     #   操作、参数、选择器、recovery、模板规则
│   └── script.schema.json    #   脚本包整体结构
├── prompt/
│   └── script-writing.md     # 给 PC 端 AI 的脚本写作规则（提示词底稿）
├── scripts/                  # 示例脚本
│   ├── login-flow.json       #   登录表单 + 分支 + 设置项示例（占位选择器）
│   ├── smoke-self.json       #   冒烟：宿主界面自测
│   └── ui-test.json          #   界面运行流程测试
├── pc/                       # PC 侧工具（仅依赖 Python 标准库）
│   ├── swisp.py              #   CLI：devices / caps / dump / shot / snapshot / validate / push / status / run / logs
│   └── install_miui.py       #   可选：安装 APK 时自动确认 MIUI USB 安装弹窗
└── android/                  # Android 工程（Kotlin + Jetpack Compose）
    └── app/src/main/
        ├── java/io/github/sylphinford/scriptwisp/
        │   ├── engine/       #   ScriptEngine / TemplateEval / RunCoordinator
        │   ├── service/      #   AutoAccessibilityService / RunService
        │   ├── overlay/      #   悬浮把手、图标条、脚本窗、日志窗
        │   ├── ui/           #   Compose 主界面
        │   ├── alerts/       #   任务结束提醒（震动 / 通知音）
        │   ├── debug/        #   本地调试 HTTP 服务
        │   ├── model/        #   脚本数据模型
        │   └── *.kt          #   MainActivity / ScriptImporter / ScriptStore / SettingsStore
        ├── res/              #   图标、字符串、无障碍配置
        └── assets/           #   内置示例脚本与 capabilities.json
```

## 环境要求

- **Android 部分**：JDK 17、Android SDK 35、Gradle 8.9（工程未附带 wrapper，可用 Android Studio 打开 `android/`，或使用已安装的 Gradle 8.9）。
- **PC 工具**：Python 3.10+，`adb` 在 `PATH` 中；设备已开启 USB 调试并授权本机。

## 构建

```bash
# 在仓库根目录
gradle -p android :app:assembleDebug
# 产物：android/app/build/outputs/apk/debug/app-debug.apk
```

也可以直接用 Android Studio 打开 `android/` 目录后 Build。构建时会自动把 `contract/capabilities.json` 同步进 `assets/`。

Release 构建（`gradle -p android :app:assembleRelease`）需要签名：在 `android/keystore.properties`（已被 `.gitignore` 排除，不会入库）中提供：

```properties
storeFile=相对或绝对 keystore 路径
storePassword=…
keyAlias=…
keyPassword=…
```

没有该文件时 release 产物将不带签名配置。

## 安装与首次设置

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk

# 可选：MIUI 上安装时自动点掉 USB 安装确认弹窗
python pc/install_miui.py android/app/build/outputs/apk/debug/app-debug.apk
```

1. 打开 ScriptWisp，按界面提示开启「悬浮窗」权限；
2. 在系统「无障碍」设置中启用 ScriptWisp 的自动化服务；
3. 首次运行前按要求授予通知权限。

> 不同厂商系统可能会限制后台服务，必要时在电池/自启动设置中放行本应用。

## 快速上手

```bash
# 查看已连接设备与契约能力
python pc/swisp.py devices
python pc/swisp.py caps

# 采集目标应用的界面结构与截图（保存到本地 pages/<name>/，不进版本库）
python pc/swisp.py dump --all
python pc/swisp.py snapshot home-page

# 校验并推送脚本到设备，然后通过 App 悬浮条或命令行运行
python pc/swisp.py validate scripts/login-flow.json
python pc/swisp.py push scripts/login-flow.json
python pc/swisp.py run login-flow
python pc/swisp.py logs
```

写脚本前请先阅读 `prompt/script-writing.md` 与 `contract/capabilities.json`。

## 脚本是什么样子

```json
{
  "schemaVersion": 1,
  "id": "hello-demo",
  "name": "示例：打开并截图",
  "category": "示例",
  "description": "启动目标 App，等待入口文本出现后截图。",
  "settings": [
    {"key": "wait_ms", "label": "等待毫秒", "type": "number", "default": 800, "min": 100, "max": 5000}
  ],
  "steps": [
    {"op": "launch", "package": "com.demo.app", "waitMs": 1500},
    {"op": "waitFor", "selector": {"by": "text", "value": "登录"}, "timeout": 8000},
    {"op": "sleep", "ms": "{{wait_ms}}"},
    {"op": "screenshot", "name": "home"}
  ]
}
```

完整的操作、参数、选择器、模板与 `recovery` 说明见 `contract/capabilities.json`。

## 说明

- 本项目为个人自用工具，默认不附带任何面向具体第三方应用的脚本；`scripts/` 中只包含占位示例与宿主自测脚本。
- `scripts/` 中的 `login-flow.json` 使用虚构包名 `com.demo.app` 与占位选择器，实际使用时请按页面快照替换。
- 页面快照 `pages/`、构建产物与编辑器配置已列入 `.gitignore`，不会进入版本库。

## 免责声明

本项目按“现状”提供，不附带任何明示或暗示的担保。请在合法合规、已获授权的设备与账号上使用，并自行承担使用风险。完整条款见 [DISCLAIMER.md](DISCLAIMER.md)。

## License

本项目采用 [MIT License](LICENSE) 授权。
