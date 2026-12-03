# ov.dash — MG4 车机数据 HUD

在上汽 MG4（高通 8155 / Android 11 AAOS）的主屏和副屏上叠一层浮层。

app 只做两件事：**采集车辆数据** → **推给你自己写的网页**。
界面长什么样完全由 HTML 决定，**改页面不用重编 APK、不用重装**。

<p align="center">
  <img src="docs/ui.webp" alt="主屏与副屏界面示意">
</p>

## 一键安装（推荐）

不用敲命令，手机上装个 app 就能装完。

1. 手机装 [**mg4shell**](https://github.com/kicer/mg4-adb-shell/releases) —— 一个手机端的 adb 客户端
2. 打开它，顶部填车机 IP `xxx.xxx.xxx.xxx:5555`，点「连接」
3. 切到 **批量** 页，长按 `ovdash hud` 那条 → 选「执行」

剩下的它会自己跑完：下载 APK → 推车机 → 安装 → 启动。

**权限由 app 自己处理**：首次启动 5 秒内自动补齐悬浮窗、使用统计、存储访问、通知监听、无障碍，
补完会重建浮层。不需要手动敲 appops，也不用手动改无障碍列表。

> **前提是车机已经能用 adb 连**。无线 ADB 怎么开见 [esp32-mg4](https://github.com/kicer/esp32-mg4)，
> 烧好开发板插上去就有，不需要 USB 线。

装完回到桌面，浮层就在上面了。

---

## 手动安装

```bash
adb push ovdash.apk /sdcard/Download/ovdash.apk
adb shell pm install -r -i com.zone.hmi.appstore /sdcard/Download/ovdash.apk
adb shell am start -n ov.dash/.Main
```

`-i com.zone.hmi.appstore` 不能省 —— 桌面只认 installer 是这个值的包，否则图标不显示。

启动后 5 秒内 app 会自检并补齐权限，日志里能看到：

```
perms: 修复[悬浮窗 使用情况 存储 通知监听 无障碍] 当前=全部正常
perms fixed, rebuild screens
```

**只有定位权限需要手动确认**：打开设置页会弹系统授权框，点一次「允许」即可。

> 重装或升级 APK 后权限会被清掉，但 app 下次启动时会自己补回来，不用重跑命令。

## 换个页面

```bash
adb push 自定义.html /sdcard/Android/media/ov.dash/ui-main.html
adb shell am broadcast -a ov.dash.reload
```

**`adb push` 本身不会触发重载** —— `FileObserver` 只监听 `config.json`，改 html 得发上面那条广播。
懒得记就用 `dev/push-page.sh`，它把 push + chmod + 广播都干了。

也可以推到任意位置，在设置页里选中它，或把 `config.json` 的 `html` 写成绝对路径
（需 `MANAGE_EXTERNAL_STORAGE`）。

**共享目录**指 `/sdcard/Android/media/ov.dash/`，放 `config.json`、`keys.txt` 和各个页面。
下面提到「共享目录」都是指这里。

> 仓库里的 `dev/push-page.sh` 是自用脚本，内部多做了 `chmod 666` 和广播。
> `chmod` 不能省：adb 新建的文件属主是 `shell`、权限 `600`，app 读不到会白屏。

---

# 技术细节

## 写你的页面

页面就是一个普通 HTML，靠 `window.onData(d)` 拿数据：

- `window.onData(d)` 每个 `refresh` 周期调用一次
- 绝大部分字段是 number，少数是字符串（`mediaTitle` `fgApp` 等）和布尔（`onDesktop`）
- 字段清单 → `docs/数据字典.md`（500+ 个）
- 画布尺寸、副屏禁区 → `docs/显示规格.md`
- 最小骨架、性能、config 全解 → `docs/HTML设计指南.md`

## 默认页面

| 文件 | 挂在哪 |
|---|---|
| `ui-main.html` | 主屏 display 0 |
| `ui-cluster.html` | 副屏 display 1 |

这两个是**自定义的起点**，内容还在持续完善。照着改、整个换掉、或者从空文件重写都行。

装好后**两个屏默认都显示**：主屏只在桌面出现（进 app 自动隐藏），副屏常显。
如果只要一个屏，把 `config.json` 里对应那条的 `enabled` 改成 `false`。

**改坏了怎么恢复**：删掉共享目录下的那个文件，发 `am broadcast -a ov.dash.reload`，
app 会自动从 APK 里重新复制一份原版。

**可以带附件**：共享目录下放 css / js / 图片 / 字体，页面里用相对路径引用即可。

## 设置界面

点开 app 图标就是设置页，不用 adb 也能改配置：

| 区域 | 内容 |
|---|---|
| 顶部 | 共享目录、本机 IP、无障碍开关状态 |
| 采集 | 刷新周期 500 / 1000 / 2000 / 5000 ms |
| 每屏一张卡 | 选页面（扫共享目录 / Download / U 盘）、启用、仅桌面显示 |
| 底部 | 「保存并应用」→ 写 `config.json` → 服务热重载 |
| 右上角 | `×` 关闭，Activity 和 WebView 一起销毁 |

**页面扫描范围**：共享目录、`/sdcard/Download/`、U 盘 / SD 卡（动态枚举，插拔后重开设置页可见）。
每个目录最多收 300 个 `.html`，递归 2 层，所以 `my-hud/index.html` 这种带引用的整包也能选。

设置页打开时主屏浮层会主动让开（`Main.visible` + `ov.dash.check` 广播），关掉就恢复。

> 首屏不扫描：`info()` 只回环境信息，页面列表走单独的 `pages()` 接口，
> 因为扫 U 盘可能很慢。所以下拉会比界面晚一点出现。

## 本地预览（不上车机）

```bash
python3 dev/preview.py           # 打开 http://127.0.0.1:8765
```

- 首页按 `dev/config.json` 自动绑屏，点「预览」直接进对应屏幕（主屏 1708×880 / 副屏 1139×684）
- **背景是实车截图**（在 `dev/bg/`），页面真的叠在车机画面上：

  | 文件 | 用于 |
  |---|---|
  | `main.png` | 主屏桌面 |
  | `cluster.png` | 副屏 |
  | `app.png` | 主屏的「设置页」场景 |

  截图就是实车画面，不再额外画 QNX 边栏/导航栏遮罩。
- 顶部按钮：`桌面 / 设置页`（切背景 + `onDesktop`，只主屏有）；
  `一直显示 / 只桌面显示`（模拟 `onlyOnDesktop`：选“只桌面”时切到设置页，页面直接隐藏）
- 滑块：`车速` `0~180`、`电量` `0~100`，拖动即时生效
- 假数据每秒推一次 `window.onData`，**500+ 个字段，key 就是真实 key**（从 `assets/keys.txt` 生成）
- `index.html`（手机控制台）预览走 `/json`：有 `dev/mock.json` 就用它（车机导出的真数据），没有才回落到假数据
- `/files/*` 也有一套 mock，映射到临时目录并预置假文件，文件浏览能完整走一遍（浏览/下载/上传/删除）
- 改完 HTML 自动刷新，不用手动重启服务
- 页面直接读 `assets/`，`ui-settings.html` 不列入（它依赖 dash 接口）

> 本地是新版 Chrome，**测不出车机 WebView 83 的兼容问题**。
> 上线前对照一下 `docs/HTML设计指南.md` 4.1 的不能用清单。

### 页面改哪一份？

**只有一份**：`assets/ui-main.html`、`assets/ui-cluster.html`。

它既是预览源，也是打进 APK 的出厂页，改完不用再同步第二处。

上车流程：

```bash
# 1. 改 assets/ui-main.html，浏览器里看效果（preview.py 直接读 assets/）
# 2. 推到车机（共享目录），热重载
dev/push-page.sh assets/ui-main.html
# 3. 要随 APK 出厂，重新编译即可，不用复制
./build.sh
```

## 硬限制（先看这条）

**副屏有三种模式**：P 档、D 档信息流、D 档地图。

- **P 档 / D 档信息流**：画面由 **QNX** 渲染，不经过 Android，任何浮层都盖不上去
- **D 档地图**：显示源切到 Android 的 HDMI(display 1)，浮层才可见

副屏还有两块 QNX 区域盖不住：**上下各 75 物理像素的边栏**、**右侧导航信息栏**。
详见 `docs/显示规格.md`。

## 配置

`/sdcard/Android/media/ov.dash/config.json`

```json
{
  "refresh": 1000,
  "topCheckMs": 500,
  "http": { "enabled": false, "port": 8090 },
  "trip": { "enabled": true, "storage": "internal", "retainDays": 90,
            "flushSec": 30, "gearP": 4, "gearD": 8 },
  "screens": [
    { "display": 0, "html": "ui-main.html", "name": "main",
      "enabled": true, "onlyOnDesktop": true,
      "launcherPkg": "com.zone.hmi.launcher" },
    { "display": 1, "html": "ui-cluster.html", "name": "cluster", "enabled": true }
  ]
}
```

保存后自动热重载。字段说明见 `docs/HTML设计指南.md` 第 6.3 节。

## HTTP 接口

默认**开启**，端口 8090（`config.json` 的 `http.enabled` / `http.port`）。

**手机连上车机热点，浏览器打开 `http://<车机IP>:8090/` 就是控制台**：
安装应用 / 文件浏览 / 实时数据 / API接口 四个页面，装包、传文件、看全部字段都在这里。

| 接口 | 说明 |
|---|---|
| `/` | 手机控制台（安装 + 文件浏览 + 实时数据） |
| `/json` | 全部字段（500+ 个，约 13 KB） |
| `/json?keys=SPEED,BMS_SOC_PERCENT` | 只取指定字段，给脚本用 |
| `/health` | `{"ok":true,"ts":…,"ver":"<版本>","ip":"…","adb":…,"perm":…,"trip":…}` |
| `/config` | 运行配置 |
| `/keys.txt` | 字段分类表（`key\|服务名`），控制台按它分组 |
| `/trips?page=1&size=20` | 行程记录分页 |
| `/trips/{id}?step=5` | 单段行程汇总 + 曲线采样点 |
| `/stats?days=30` | 按日聚合（里程/时长/电量/最高时速） |
| `/db` | 下载行程数据库快照（`VACUUM INTO` 一致性副本） |
| `POST /install?icon=1&name=` | 上传 APK 安装，只收 `.apk`；`icon=0` 时不带 `-i`，桌面不显示图标 |
| `/files/list?path=` | 列目录 |
| `/files/get?path=` | 下载文件 |
| `POST /files/put?path=&name=` | 上传文件到指定目录 |
| `POST /files/del?path=` | 删除文件或整个目录（系统目录有保护） |
| `POST /files/mkdir?path=&name=` | 新建文件夹 |

读接口只支持 GET，响应带 `Access-Control-Allow-Origin: *`，外部网页和脚本可以直接 `fetch`。
读的是内存里最近一次采集结果，不额外触发采集。`/files/*` 直接读车机本地文件系统，不经过 adb。

## 行程记录

挂 D 档开一段行程，挂 P 档结束并结算；只在行程中按 1Hz 记点，停车不记。

- **库**：`Android/media/ov.dash/ovdash.db`（或 U 盘，见配置 `trip.storage`），
  两张表 `trip`（行程汇总）和 `point`（秒级点）；坐标存 ×1e7 整数，其余车机信号存原始 float
- **写入**：点先进内存缓冲，每 `flushSec` 秒批量提交一次，挂 P 档立即 flush
- **滚动**：只删 `point` 里超过 `retainDays` 的数据，`trip` 永不删
- **备份**：服务启动时把 `trip` 导成 `Download/ov.dash/trips.jsonl`；
  设置页「配置 → 行程记录」里的两个按钮可以把整个数据目录同步到 `Download/ov.dash/`，或反向导入（导入后服务自动重启，`keys.txt` 也会重新加载）

档位编码按这台车机实测的顺序编码：`GEAR` 的 **P=2 / R=3 / N=4 / D=5**（`ORG_GEAR` 恒为 GEAR-1）。
换车或换固件后对不上，改 `trip.gearP` / `trip.gearD` 即可。

## 广播

```bash
adb shell am broadcast -a ov.dash.reload   # 重载配置和页面（重建所有 WebView）
adb shell am broadcast -a ov.dash.config   # 只热更新 refresh / topCheckMs / http，不碰 WebView
adb shell am broadcast -a ov.dash.stop     # 停止服务
adb shell am broadcast -a ov.dash.check    # 重新判定浮层显隐（设置页自己用）
adb shell am broadcast -a ov.dash.json     # 打印当前 JSON
adb shell am broadcast -a ov.dash.media    # 打印媒体/前台状态
```

`ov.dash.config` 是给「改刷新周期」「改接口端口」这类改动用的：只把标量字段搬到运行中的配置上，
页面不重载，曲线和轨迹不会丢。设置页保存时会自己选：改了「屏幕」就发 `reload`，只改采集/接口就发 `config`。

还有几个开发用的：`ov.dash.probe`（枚举 binder pool）、`ov.dash.scan`（扫全部 key）、
`ov.dash.top`（打印前台包名）、`ov.dash.mc`（强制刷媒体）。

## 目录

```
assets/          打进 APK 的默认页面、keys.txt、安装页
dev/             开发期脚本和本地预览
  setup.sh         一键装包 + 启动
  push-page.sh     推页面到共享目录并热重载
  enable-a11y.sh   手动启用无障碍（一般用不到，app 会自己开）
  preview.py       本地预览服务，见「本地预览」
  gen_report.py    生成测试报告
  bg/              预览用实车背景图
  config.json      预览用的配置
  mock.json        本地预览时替代 /json 的真车导出数据（gitignore）
build/           构建中间产物
ovdash.apk       构建产物，每次 ./build.sh 自动刷新，直接 adb push 这个
docs/            文档
res/             无障碍服务配置
src/ov/dash/     源码
AGENTS.md        接手这个项目先看它：代码地图、硬约束、常见任务
```

## 文档

| 文件 | 面向 | 内容 |
|---|---|---|
| **`docs/HTML设计指南.md`** | 写页面的人 | 骨架、接口、config、硬性规则、部署 |
| **`docs/数据字典.md`** | 写页面的人 | 全部字段清单 |
| **`docs/显示规格.md`** | 写页面的人 | 画布尺寸、QNX 禁区 |
| **`docs/数据源.md`** | 维护者 | 4 个数据源的协议、权限 |
| **`docs/技术笔记.md`** | 维护者 | 逆向过程、实测数据、踩过的坑 |
| **`docs/发布流程.md`** | 维护者 | 改版本号 → 打 tag → 换 release 附件 |
| **`AGENTS.md`** | 接手开发的人 / AI | 代码地图、硬约束、常见任务 |

## 相关项目

- [**mg4shell**](https://github.com/kicer/mg4-adb-shell) — 手机端 adb 客户端，本项目的安装就是用它一键跑的
- [**esp32-mg4**](https://github.com/kicer/esp32-mg4) — 无线 ADB 硬件方案
