#!/bin/bash
# ov.dash 部署：推送 + 安装 + 启动
# 用法：./setup.sh [apk路径]      默认 ovdash.apk
#
# 权限（悬浮窗 / 使用统计 / 存储 / 通知监听 / 无障碍）由 app 启动后自己补齐，
# 这里不再手动 appops。定位权限走设置页的系统弹窗，需要用户点一次。
set -e

APK="${1:-ovdash.apk}"
PKG=ov.dash
D=/sdcard/Android/media/ov.dash

echo "==> 推送 $APK"
adb push "$APK" /sdcard/Download/ovdash.apk >/dev/null

# -i 不能省：桌面只认 installer 是这个值的包，否则图标不显示
echo "==> 安装"
adb shell pm install -r -i com.zone.hmi.appstore /sdcard/Download/ovdash.apk

# pm install 是增量安装，Success 只代表命令下发，要等包真的注册上
echo "==> 等装好"
n=0
while [ $n -lt 60 ]; do
    if adb shell pm path $PKG 2>/dev/null | grep -q package:; then
        break
    fi
    sleep 1
    n=$((n + 1))
done
adb shell pm path $PKG

echo "==> 启动"
adb shell am start -n $PKG/.Main >/dev/null 2>&1 || true

# 自检在启动 5 秒后跑，稍等一下再看结果
echo "==> 等自检（约 8 秒）"
sleep 8

echo ""
echo "==> 当前状态"
adb shell "dumpsys package $PKG | grep -E 'versionName|installerPackageName'" 2>&1 || true
adb shell "appops get $PKG SYSTEM_ALERT_WINDOW; appops get $PKG GET_USAGE_STATS; appops get $PKG MANAGE_EXTERNAL_STORAGE" 2>&1 || true
adb shell "settings get secure enabled_accessibility_services" 2>&1
adb shell "ls $D" 2>&1 | tr '\n' ' '
echo ""
echo "==> 浮层数量（应为 2，设置页在前时主屏会让开只剩 1）"
adb shell "dumpsys window windows | grep -cE 'ty=APPLICATION_OVERLAY'" 2>&1 || true
