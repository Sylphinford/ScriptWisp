# ScriptWisp 脚本写作规则（给 PC 端 AI 的提示词底稿）

> 输入：流程 SOP（自然语言）+ `contract/capabilities.json` + 页面快照（`pages/<名>/ui.md`、`ui.json`、`ui.png`）。
> 输出：`scripts/<id>.json`（一条 JSON 流程脚本，先 `swisp validate` 再 `swisp push`）。
> 页面快照由 `swisp snapshot <名>` 生成，保存在本地 `pages/` 目录（该目录不进版本库）。

## 1. 硬约束

- 只能使用 capabilities.json 里声明的 `op`、参数名和 `selector.by`（id / idContains / text / textContains / desc / descContains / clickableDesc / className），禁止任何 JS、表达式、字符串拼接。
- 需要用户改的量一律抽成 `settings`（`{{key}}` 引用），不写死在步骤里；key 用 snake_case。
- 文案、坐标、控件 id 必须来自最新页面快照，不许凭经验猜。
- 选择器优先级：`id` > `idContains` > `text` / `desc` > `className`(+`region` 区域限定)。同一页面有多个同文案控件时加 `index` 或换更具体的属性。
- **id 写法与跨版本兜底**：`id` 的 value 写完整 `包名:id/name` 为精确匹配；写短写 `:id/name`（如 `:id/list_item_title`）忽略包名前缀，匹配任意以 `:id/name` 结尾的节点（跨分身/改包名/前缀变化更稳，dump 建议选择器默认给短写）。不同版本 id 后缀被改名/混淆时用 `idContains`（对完整 resource-id 做子串匹配，value 非空，支持模板）。**若某版本节点的 resource-id 为空或根本没有该 id，id/idContains 必然找不到**，必须用 `text`/`textContains`/`desc`/`descContains`/`clickableDesc`(+`region`) 兜底；跨版本/跨机型流程可用 `waitAny` 把“有 id 的新版布局”和“无 id 的 desc+region 兜底”并列成多个 case，哪个命中走哪个。
- 坐标 `x/y` 只在确实没有节点可定位时用，并在 description 里写明原因。
- 除只读的 `read` 外，选择器只匹配**当前可见且屏幕区域非空**的控件（隐藏节点、零尺寸节点会被忽略）：过场动画里的隐藏图标不会让 `waitAny` 提前误命中；相应地，等页面稳定后控件可见才会命中。`read` 允许读取屏幕外/被裁切的节点（如折叠在首屏下方的卡片进度），读取前仍建议下滑到卡片可见以便人工核对。
- 不点弹窗、落地页里的诱导按钮（如「安装」「了解详情」「打开商店」「继续观看」），只点「关闭 / 跳过 / X / 返回」这类退出控件。

## 2. 稳定性规则

1. **看到页面标记 ≠ 可以点了**：`waitFor` 一命中就 `tap`，常在 Activity 转场动画里丢手势。每个页面切换后固定 `sleep 600~900`（等动画结束）再点。
2. **入口先断言**：脚本开头 `launch` 之后先 `assert` 一个入口页必有控件（如底部 tab 的 id），不满足直接失败并保留清晰日志，避免状态错位后一路误点。
3. **流程可能跳出本 App**：例如点击后目标 App 自己通过 `ACTION_VIEW` 拉起浏览器、应用商店或系统页。此时不要设 `targetPackage`（否则防误触校验会拦），等外部页面的特征控件出现后再 `back` 或点关闭返回。
4. **同一步可能有两种收尾**：例如同一个结束动作，有时会自动跳到外部页（出现特征控件后 `back`），有时只在页内出现一个无文字无 desc 的关闭图标。用 `waitAny` 并行等所有信号，每个 case 配对应动作，不要写死其中一种。
5. **数量不固定用 loop + until**：列表中待处理条目数不固定时，不要写死循环次数；`loop` 的 `times` 写上限（如 4~6），`until` 指向结束标志控件，每轮结束后自动判断是否提前结束。
6. **无文字/无 desc/不可点击的图标**：坐标会漂移，但节点还在 `dump --all` 里。用 `className` + `region:[x1,y1,x2,y2]`（只匹配节点中心落在矩形内的控件）写选择器，再 `tap` 这个选择器；`dump`（不加 `--all`）默认会把它过滤掉，探索时要留意。
7. **断言只写稳定前缀**：同一弹窗文案后半句可能变，用 `assert textContains "稳定前缀"`，不要断言整句。但同一弹窗里位置固定的按钮（如 id 固定的关闭按钮）可继续用。
8. **操作后留证**：关键节点 `screenshot`（结果页、结算弹窗），失败时日志才有可回放依据。
9. **写清运行前提**：description 里写明起始页面（如「运行前把 App 停在首页/我的页」）。首个 assert 就是这道门槛。
10. **运行上下文不同 UI 不同**：`swisp run`（HTTP）时手机停在目标 App；在宿主 App 内点运行时界面停在「运行日志」页。脚本不要依赖宿主 App 自身界面（除非就是测试它）。
11. **等真正的前景标记**：跨页跳转后要等新页面里的专属控件，不要等可能还没刷新或已被遮住的旧页面文本。
12. **等待都要有超时**：`waitFor` / `waitAny` 显式写 `timeout`（外部跳转、加载慢的页面可到 90000），失败信息要能定位是哪个选择器。

## 3. 推荐骨架（动态分支型）

```json
{
  "schemaVersion": 1, "id": "xxx", "name": "…", "category": "…",
  "description": "路径…；前提：…；不设 targetPackage 的原因…",
  "steps": [
    {"op": "launch", "package": "<pkg>", "waitMs": 1800},
    {"op": "assert", "selector": {"by": "id", "value": "<入口控件>"}, "timeout": 6000},
    {"op": "tap", "selector": {"by": "id", "value": "<入口控件>"}},
    {"op": "waitFor", "selector": {"by": "text", "value": "<下一节点>"}, "timeout": 6000},
    {"op": "sleep", "ms": 800},
    {"op": "tap", "selector": {"by": "text", "value": "<下一节点>"}},
    {"op": "loop", "times": 6, "until": {"by": "id", "value": "<结束标志控件>"}, "steps": [
      {"op": "waitAny", "timeout": 90000, "cases": [
        {"selector": {"by": "desc", "value": "<分支A信号>"}, "steps": [{"op": "sleep", "ms": 500}, {"op": "back"}, {"op": "sleep", "ms": 2200}]},
        {"selector": {"by": "className", "value": "<分支B图标>", "region": [x1, y1, x2, y2]}, "steps": [
          {"op": "tap", "selector": {"by": "className", "value": "<分支B图标>", "region": [x1, y1, x2, y2]}}, {"op": "sleep", "ms": 2000}
        ]}
      ]}
    ]},
    {"op": "assert", "selector": {"by": "textContains", "value": "<稳定前缀>"}, "timeout": 6000},
    {"op": "screenshot", "name": "result"},
    {"op": "tap", "selector": {"by": "id", "value": "<关闭按钮>"}},
    {"op": "waitFor", "selector": {"by": "text", "value": "<回到的页面>"}, "timeout": 6000}
  ]
}
```

## 4. 常见失败模式（写脚本前对照检查）

- **命中即点**：`waitFor` 一命中就立刻 `tap` → 转场动画吃掉手势 → 后续等待超时。修复：命中后 `sleep 900` 再点。
- **只等一种收尾**：循环里只等一种结束页面 → 遇到另一种收尾方式时等到超时。修复：`waitAny` 同时等多种收尾信号，`loop.until` 等结束标志控件。
- **数量写死**：每轮条目数不固定却写死次数。修复：`loop(times=上限)` + `until`。
- **断言整句文案**：文案随轮次变化导致误判。修复：用 `textContains` 只断言稳定前缀；按钮用固定 id / 索引定位。

## 5. 多轮任务模式（连刷 N 轮）

- 外层 `loop` 写固定轮数（如 `times=3`），每轮开头从「可重复的起始页」重新进入：先 `waitFor` 该页标志 + `sleep 900`，再 `tap` 入口控件进入下一步。
- 内层用 `loop(times=上限)` + `until=结束标志控件` 处理每轮条目数不定的收尾，配 `waitAny` 分流出不同的结束方式。
- 轮与轮之间不用重开 App；每轮结束 `assert` 结果标志 + `screenshot` 留证，再点关闭 / 回退，回到可重复的起始页。
- 上轮的残留弹窗、提示条可能盖住下一页，回起始页前先处理掉，或在 `recovery` 里为它写 handler。

## 6. 点击/滑动随机偏移（jitter，v0.1.1+）

- 目的：降低固定像素落点、固定按住时长的机械特征，抗行为检测；不是用来修正定位的。
- `tap` 可选参数：
  - `jitter`（整数 0~500，默认 0）：落点 X/Y 各自随机偏移 ±jitter 像素。按 `selector` 点击时偏移后仍夹在该控件可见 bounds 内；按 `x/y` 点击时夹在屏幕内。
  - `durationJitter`（整数 0~1000，默认 0）：按住毫秒随机偏移 ±durationJitter，最终夹在 30~5000ms。
- `swipe` 可选参数：`jitter`（整数 0~500，默认 0），起点与终点 X/Y 各自随机偏移 ±jitter 像素。
- 推荐写法：
  - 按钮/标签足够大时：`{"op":"tap","selector":{"by":"text","value":"登录"},"jitter":8,"durationJitter":25}`；
  - 小图标（如弹窗关闭 X、`region` 锁定的小控件）：`jitter` 取 0 或不超过控件半宽的一半，避免偏出控件；
  - 精度敏感（表单精确点选、小勾选框、滑条端点）：不要加 `jitter`，只加 `durationJitter`；
  - `swipe` 的 `jitter` 建议 20~40（滚动、翻页），极短的精确滑动（如滑条调到固定值）保持 0。
- 日志会打印实际落点与偏移：`点击 text("登录") @ (542, 1187) · 偏移 ±8px / 时长 ±25ms → 96ms`，便于回归时核对偏移已生效且未偏出控件。

## 7. 错误自检与回到目标界面（顶层 `recovery`，v0.2.0+）

- **目的**：当某个步骤找不到目标（`waitFor` 超时、`tap` 按 `selector` 找不到、`input` 找不到输入框、`assert` 断言失败、`waitAny` 全部超时），或前台应用不是 `targetPackage` 时，不立刻报错停止；引擎会先读取当前界面（前台包名 + 可见文本写入日志），再按 `recovery` 规则尝试回到目标界面，然后自动重试刚才失败的那一步。重试仍失败会继续自检，最多 `maxAttempts` 次，耗尽才最终失败。
- **结构**（放在脚本顶层，与 `steps` 同级）：

```json
"recovery": {
  "maxAttempts": 2,
  "settleMs": 800,
  "handlers": [
    {"screen": {"by": "desc", "value": "<干扰界面的稳定控件>"},
     "steps": [{"op": "back"}, {"op": "sleep", "ms": 1200}]},
    {"screen": {"by": "textContains", "value": "<弹窗标题前缀>"},
     "steps": [{"op": "tap", "selector": {"by": "text", "value": "<关闭按钮>"}}, {"op": "sleep", "ms": 600}]}
  ],
  "fallback": [{"op": "back"}, {"op": "sleep", "ms": 900}]
}
```

- `handlers[].screen`：识别“现在偏离到了哪个界面”的 selector（按顺序匹配，命中第一个就执行它的 `steps`）；`steps` 里可以写 `back / home / launch / tap / sleep / waitFor` 等任意合法步骤（不能写 `recovery`）。
- `fallback`：所有 handler 都没命中时的兜底动作，例如 `launch` 目标 App 再 `sleep`；`handlers` 与 `fallback` 至少写一个，否则校验不通过。
- `maxAttempts` 0~5 默认 2（0 等于关闭）；`settleMs` 0~5000 默认 600（恢复动作之后、重试原步骤前的稳定等待，内部已 pause-aware）。
- **写法建议**：
  - 只给“可恢复的意外”写规则：误入外部落地页/商店页（`screen` 匹配该页特征 → `back` + `sleep`）、误弹更新/权限/提示弹窗（→ 点关闭或 `back`）、被切到桌面或其他 App（`fallback` → `launch` 目标 App）。
  - 恢复动作要短、可重复、幂等；恢复步骤自身失败会被记为 WARN 并继续按剩余次数重试，不会无限递归。
  - `assert` 的 `onFail: "screenshot"` 只会在自检耗尽、最终失败时截图一次，不会每次重试都拍。
- **日志**：触发时出现 `WARN 未找到目标（…）；自检恢复 1/2：当前界面：<包名>｜<可见文本…>` → `recovery INFO 命中界面规则 #1（…），执行恢复动作` → `tap INFO 自检恢复成功（第 1 次），已回到目标界面并完成该步骤`；最终失败会带 `自检恢复 N 次仍失败` 与最后一次当前界面摘要，便于 AI 据此加/改 handler。

## 8. 不设全局 targetPackage（跨 App 脚本）时怎么防误触

- 有些流程必须跨 App（如拉起系统设置、支付页、外部应用），`targetPackage` 留空即可：选择器会按当前前台界面的控件匹配，`recovery` 自检仍然生效（靠 `waitFor/tap/input/assert/waitAny` 找不到目标触发，不依赖 `targetPackage`）。代价是失去“整脚本级”防误触——脚本可能误操作碰巧有同名控件的其他 App 界面。
- 解决方法：**在关键步骤的选择器上写可选 `package`**（优先级高于脚本 `targetPackage`，支持 `{{key}}` 模板）：只在指定 App 处于前台时该选择器才匹配；若此时前台是别的应用，会抛“目标缺失”并交给 `recovery` 处理，从而把“回到目标 App”变成自检恢复的一部分。

```json
{"op": "tap", "selector": {"by": "text", "value": "继续", "package": "com.demo.app"}, "timeout": 4000, "jitter": 8}
```

- 适用位置：`waitFor / tap / input / assert` 的 `selector`、`waitAny.cases[].selector`、`loop.until`、以及 `recovery.handlers[].screen`（例如用 `package` 精确识别系统应用商店或系统设置界面）。
- 建议：跨 App 脚本给“属于主 App 的关键步骤”都加 `package`；对确实可能出现在任意 App 的通用操作（系统返回键、通用权限弹窗）不加；配合 `recovery.handlers` 按 `screen + package` 识别干扰页，再 `back` / `launch` 回到主 App。
- 校验：`package` 必须是非空字符串，非模板时必须是合法包名（如 `com.demo.app`）；模板需引用已定义的设置项。

## 9. 复杂日常脚本：动态界面、随机词库与进度核对（v0.3.0+ 新能力）

- **新选择器 `descContains`**：内容描述包含匹配，用于文字/数值会变的卡片（如 `{"by":"descContains","value":"进度"}`）。
- **新选择器 `clickableDesc`**（value 可为空）：匹配“可点击且 content-desc 非空”的控件，常配 `region` 点列表里的动态卡片：`{"by":"clickableDesc","value":"","region":[60,420,880,1150]}`。
- **通用 id：短写与 `idContains`**：`id` 用 `:id/name` 短写忽略包名前缀；`idContains` 对 resource-id 做子串匹配（如 `{"by":"idContains","value":":id/list_item_"}`），适合 id 后缀随版本改名/混淆的差异；节点没有 resource-id 时两者都无效，改用 desc 类选择器或 `waitAny` 多布局分支。
- **选择器 `index` 支持模板**：`{"by":"id","value":"com.demo.app:id/list_item_title","index":"{{row_idx}}"}`，配合 `counter` 可在循环里切换匹配项。
- **随机词库**：模板函数 `{{pick:词1|词2|...|词100}}`，每次渲染随机选一个；放进 `input.text` 即可每次输入随机内容（如随机搜索词）。校验器会检查 pick 列表非空。
- **运行时变量**（只在本次运行内有效）：
  - `counter`：`{"op":"counter","name":"task_pts","set":"{{task_ui}}"}` / `{"op":"counter","name":"task_pts","add":3}`。
  - `read`：读取控件 text/desc，可正则提取数字存入变量：`{"op":"read","selector":{"by":"descContains","value":"进度"},"prop":"desc","regex":"(\\d+)\\s*/\\s*\\d+","group":1,"var":"task_ui","timeout":7000,"default":"{{task_target}}"}`。
  - **关键：`read.default`**：目标卡片在完成后常常**结构变化或消失**，原 `descContains` 不再匹配。`default` 让读取超时（或正则不匹配）时直接按默认值处理、不报错：卡片在→读实际进度；卡片消失→视为已完成。若没有 `default`，读取会抛目标缺失并触发 `recovery`（错误的兜底）。
  - 变量可在任意模板 `{{var}}` 与 `when` / `whileWhen` 条件中引用。
- **循环动态控制**：
  - `loop.whileWhen`：轮前求值条件，不成立正常退出（如 `{{task_pts < task_target}}`）。
  - `loop.whileExists`：轮前检查控件是否存在（可带 region），如 `descContains("待完成")@region[...]`，用于把列表里当前可见的未完成项做完；不存在则正常退出。
  - `loop.until` 仍保留。
- **写法建议**：
  - 不设 `targetPackage` 时，优先用界面上稳定的“回首页/回主界面”入口控件导航；不要把系统返回键当主路径（可能退出应用，或被自动重定向的页面卡住）。回主界面按钮常是稳定锚点，可同时用于导航和 `recovery.fallback`。
  - 带延迟到账/冷却时间的操作：操作后先 `sleep` 足够的时间再读取进度/返回，过快可能不计数；次数与冷却时长抽成 `settings`。
  - 完成后卡片结构变化、节点消失 → 用 `read.default` 按目标值处理；进度核对采用“`read` 读实际值 + 外层 `whileWhen` 按实际值补差 + 内层批次循环”的方式，避免只靠估算。
  - 列表顺序会重排、已处理项会变样 → 用 `loop whileExists` + 可见区域点击 / 轮询，不依赖固定位置；处理完重新进入列表页再判断。
  - 动态标题卡片用 `clickableDesc + region` 交替点不同位置（多个 slot 轮换），避免反复点同一项。
  - 每次搜索/提交尽量换不同的随机内容（`pick` 配合 `index` 切换下拉项），不要连续重复同一输入，否则页面模板可能变化导致选择器失效。
