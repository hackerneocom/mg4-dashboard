# AGENTS.md

给接手的 AI 看的。**人看 `README.md`，历史坑看 `docs/技术笔记.md`。**

---

## 这是什么

把车机 CAN 信号推给 HTML 的 HUD 浮层，界面完全由网页决定。

- **目标设备**：MG4 车机（高通 8155 / Android 11 AAOS）
  座舱平台代号 **ES33**（与智己同平台），软件栈是 **零束科技（Z-One）**；
  系统 app 由零束的 Secure Boot Root CA 签名。
- **形态**：没有主界面，是常驻前台服务 + 两个 SYSTEM_ALERT_WINDOW 浮层
- **双屏**：主屏 1920×990 overlay（`onlyOnDesktop`）、副屏 1280×768 overlay（常驻）
- **不是普通 app**：改功能主要是在改 HTML，Java 只是数据管道

## 五分钟上手

```bash
./build.sh                                              # 出包（不用 Gradle，10 秒）
adb install -r -i com.zone.hmi.appstore ovdash.apk      # -i 不能省，见"硬约束"
adb shell am start -n ov.dash/.Main                     # 起来后按 HOME 回桌面才有主屏浮层
adb logcat -s OVDASH:*                                  # 看日志
curl http://<车机IP>:8090/json | head -c 500            # 看数据
```

**验证是否正常**：

```bash
adb shell "dumpsys window windows | grep -c APPLICATION_OVERLAY"   # 应为 2
curl http://<车机IP>:8090/health                                   # ok=true, ver=当前版本
```

## 代码地图

### Java（`src/ov/dash/`）

| 文件 | 职责 | 动它之前先知道 |
|---|---|---|
| `DashService` | 服务主体：生命周期、每秒采集、双屏 WebView、广播、配置重载 | 最大的文件；`collectJson()` 是数据总出口 |
| `Signals` | binder 读车机信号（13 个子服务，订阅 + 缓存） | 字段表在 `assets/keys.txt`；`collect()` 组装 `/json` |
| `TripStore` | 行程库（SQLite）：`trip` 汇总 + `point` 秒级点 | 档位状态机在这里，TRIP1 分段 |
| `HttpFeed` | HTTP 服务器（默认 8090） | `/json` `/health` `/trips` `/stats` `/db` `/config` `/keys.txt` `/install` `/files/*` |
| `Updater` | 自动更新：拉 release、比对 versionCode、装包 | `installFile()` 装自己时会杀掉本进程 |
| `AdbShell` | 极简 adb 客户端，连 `127.0.0.1:5555` | `exec()` **只返回第一帧**，见"硬约束" |
| `MediaListener` | 标准 MediaSession 监听 | 车机 app 基本不注册，聊胜于无 |
| `MediaCenterReader` | 车机私有媒体中心 `transact(21)` | 歌名/歌手的真正来源 |
| `TopWatcher` | 当前前台包名 | `onlyOnDesktop` 靠它判断 |
| `Perms` | 权限自检（appops ×3 + 无障碍 + 通知监听） | 重装后必跑，设置页有一键修复 |
| `Config` | `config.json` 读写 | 所有字段用 `optXxx(默认值)`，缺字段不炸 |
| `Paths` | 数据目录选择、文件拷贝 | 内部目录 vs U 盘 |
| `Main` | 设置页 Activity + JS bridge | WebView 加载 `ui-settings.html`，`dash.*` 方法都在这 |
| `Boot` / `Watchdog` | 开机自启 / 存活看护 | 小文件，别乱动 |

### 页面（`assets/`）

| 文件 | 跑在哪 | 尺寸 |
|---|---|---|
| `ui-main.html` | 主屏浮层（display 0） | CSS 视口 1708×880 |
| `ui-cluster.html` | 副屏浮层（display 1） | CSS 视口 1139×684，**上下各 67px 被 QNX 盖住** |
| `ui-settings.html` | 设置页 Activity | 1920×1080 全屏 |
| `index.html` | 手机浏览器访问 `http://车机IP:8090/` | 响应式 |

**页面只维护 `assets/` 一份**，APK 内置的就是它，`dev/preview.py` 也读它。

## 核心机制

### 信号

```java
// Signals.collect() 每秒跑一次
// 1. 订阅：每个子服务 transact(1) 注册监听，服务端变化时推过来存进 cache
// 2. 同步读：transact(4) 兜底（订阅前/缓存空）
// 3. 组装 JSON：车机信号 + GPS + 媒体 + 前台状态
```

`assets/keys.txt` 是字段清单，格式 `KEY|服务名`，约 516 行。页面里直接 `d.KEY` 取。

### 数据流

```
DashService 每秒 collect() → JSON
        ↓
WebView.evaluateJavascript("window.onData(" + json + ")")
        ↓
页面实现 window.onData = function (d) { ... } 自己决定怎么画
```

页面**不需要**轮询、不需要 fetch，数据是推过来的。

### 行程

- 档位：`GEAR` 是顺序编码 **P=2 / R=3 / N=4 / D=5**（这台车实测，别用标准 Android 常量）
- D 档起步开一段，挂 P 结束，中间每秒记一个 `point`
- 电量用**车机自己的账本**：`IPK_AVERAGE_PC_AEC1 × IPK_TRIPMETER_TRIP1 × 10`，和电池容量、车型无关

### 更新

```
Updater.check()  →  读 Gitea release 的 APK → 比对 versionCode
                 →  新的就用内置 adb 跑 pm install -i com.zone.hmi.appstore -r
                 →  装自己会杀掉本进程，靠 pending 文件重启后对账
```

## 硬约束（踩过才知道，别重犯）

1. **`Log.i` 被系统过滤**，调试输出必须用 `Log.e(TAG, ...)`
2. **`pm install` 必须带 `-i com.zone.hmi.appstore`**，否则 launcher 不认这个包，桌面图标消失
3. **重装 APK 会清空 appops 授权和无障碍服务**，装完要去设置页点「一键修复」
4. **拼进 shell 的路径必须加引号** —— 文件名可能带空格或 `(1)`，`(1)` 会被当子 shell 语法
5. **`AdbShell.exec()` 只返回第一帧** —— 要完整命令输出得重定向到文件再单独 `cat`
6. **同版本重装不触发页面同步** —— `versionName` 变了才会把 APK 里的页面刷到 media 目录
7. **SELinux 是 Permissive** —— `avc: denied` 是噪音，不是错误原因，别被它带偏
8. **车机 WebView 是 83** —— 别用太新的 CSS/JS（`?.`、`??`、`structuredClone` 之类）
9. **副屏上下各 67 CSS px 是 QNX 边栏**，内容压进去会被盖住
10. **别在 `dev/pages/` 和 `assets/` 之间复制页面** —— 只有 `assets/` 一份

## 常见任务

### 改页面（最高频）

```bash
# 1. 改 assets/ui-main.html
# 2. 本地先看效果
python3 dev/preview.py          # → http://127.0.0.1:8765
# 3. 推到车机（不用重编、不用重装）
adb push assets/ui-main.html /sdcard/Download/ov.dash/ui-main.html
adb shell am force-stop ov.dash && adb shell am start -n ov.dash/.Main
```

改完记得 `git add` —— 下次 bump 版本时它才会进 APK。

### 加一个信号

1. `grep KEY assets/keys.txt` 确认字段存在
2. 不在的话看 `docs/技术笔记.md` 里「反编译服务端找 key 表」那节
3. 页面里直接 `d.KEY` 用；要参与行程记录就改 `TripStore`

### 加 HTTP 接口

`HttpFeed.handle()` 里加分支，返回用 `sendJson()` / `sendAsset()` / 自己写流。

### 本地预览

`dev/preview.py` 模拟 `window.onData` 和 `/json`，但**不模拟车机 WebView 的兼容性**（本地是新版 Chrome）。

## 调试

```bash
adb logcat -d -s OVDASH:* | grep -E "gear|trip|perms|http"   # 按模块过滤
curl http://<车机IP>:8090/json | python3 -m json.tool | less  # 看全部信号
curl http://<车机IP>:8090/health                              # 版本 / 权限 / IP
```

任务目录里还有 `91-截图/车机截图/shot.sh`（主屏/副屏一键截图）。

## 文档

| 文件 | 什么时候看 |
|---|---|
| `README.md` | 安装、换页面、HTTP 接口清单 |
| `docs/数据源.md` | binder 协议、13 个子服务、怎么读信号 |
| `docs/数据字典.md` | 516 个字段的含义和单位 |
| `docs/HTML设计指南.md` | 写页面必看：`window.onData` 结构、常用字段、兼容性 |
| `docs/显示规格.md` | 两屏分辨率、CSS 视口、QNX 边栏位置 |
| `docs/技术笔记.md` | **改代码前扫一遍**，全是踩过的坑 |
| `docs/发布流程.md` | 发版：版本号 → 构建 → tag → 换 release 附件 |

## 风格

- 注释写**为什么**，不写**是什么**；一句话能说清就别写三行
- 中文注释，代码标识符英文
- 不引第三方库（现在零依赖），能用 Java 标准库就别加
- 页面同理，不引框架、不引 CDN，全部内联
