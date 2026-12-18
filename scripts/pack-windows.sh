#!/bin/bash
# ⚠ 0.4.3 起停用：Windows 改由 CI（.github/workflows/windows.yml）出 ZXYS.exe（jpackage）+ msi。本脚本只留作参考。
# 3期：在 Linux 上组装 Windows x64 绿色版 zip（用户规则：Windows 本地打包，不走 CI）。
# 用法：scripts/pack-windows.sh <版本> <输出 zip> [缓存目录]
#   需要先跑 gradle :desktopApp:winUberJar（→ desktopApp/build/win/ZXYS.jar）
#   缓存目录里放（没有就下载）：jre17-win.zip（Temurin 17 JRE windows x64）、vlc-win64.zip（VLC 3.0.x win64）
# 产物：ZXYS-Next-<版本>-windows/{ZXYS.vbs, ZXYS-软件渲染.vbs, ZXYS-调试.bat, 说明.txt, app/ZXYS.jar, jre/, vlc/{libvlc.dll,libvlccore.dll,plugins/}}
set -euo pipefail
VER=${1:?version}; OUT=${2:?out zip}; CACHE=${3:-$HOME/.cache/zxys-winpack}
VLC_VER=${VLC_VER:-3.0.24}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
JAR=$ROOT/desktopApp/build/win/ZXYS.jar
[ -f "$JAR" ] || { echo "先跑 :desktopApp:winUberJar"; exit 1; }
mkdir -p "$CACHE"
[ -s "$CACHE/jre17-win.zip" ] || curl -fL -o "$CACHE/jre17-win.zip" "https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jre/hotspot/normal/eclipse?project=jdk"
[ -s "$CACHE/vlc-win64.zip" ] || curl -fL -o "$CACHE/vlc-win64.zip" "https://download.videolan.org/pub/videolan/vlc/$VLC_VER/win64/vlc-$VLC_VER-win64.zip"

NAME=ZXYS-Next-$VER-windows
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
D=$TMP/$NAME; mkdir -p "$D/app" "$D/vlc"
cp "$JAR" "$D/app/ZXYS.jar"

# JRE
unzip -q "$CACHE/jre17-win.zip" -d "$TMP/jre"
mv "$TMP"/jre/*/ "$D/jre"
[ -f "$D/jre/bin/javaw.exe" ] || { echo "JRE 里没有 javaw.exe"; exit 1; }

# VLC：只要 libvlc/libvlccore + plugins，按旧 Windows 项目 build.yml 的裁剪表瘦身
unzip -q "$CACHE/vlc-win64.zip" -d "$TMP/vlc"
V=$(ls -d "$TMP"/vlc/vlc-*/ | head -1)
cp "$V/libvlc.dll" "$V/libvlccore.dll" "$D/vlc/"
cp -r "$V/plugins" "$D/vlc/plugins"
P=$D/vlc/plugins
# 整目录不要：转码输出/混流/可视化/服务发现/元数据/lua/字幕渲染/界面（Qt 那个最大）/控制接口
rm -rf "$P/access_output" "$P/stream_out" "$P/mux" "$P/visualization" "$P/services_discovery" "$P/meta_engine" \
       "$P/stream_extractor" "$P/lua" "$P/text_renderer" "$P/spu" "$P/gui" "$P/control" "$P/video_splitter"
# access：保留 http/https/hls/file/tcp/udp 等，删光盘/专用协议（旧表；libaccess_wasapi、idummy、attachment 不能删）
for f in libaccess_srt_plugin.dll librist_plugin.dll libdcp_plugin.dll liblibbluray_plugin.dll libbluray-j2se-1.4.1.jar \
         libbluray-awt-j2se-1.4.1.jar libcdda_plugin.dll libdtv_plugin.dll librtp_plugin.dll libsftp_plugin.dll libsatip_plugin.dll \
         libvdr_plugin.dll libvcd_plugin.dll libaccess_mms_plugin.dll libnfs_plugin.dll libscreen_plugin.dll libshm_plugin.dll \
         libtimecode_plugin.dll libsdp_plugin.dll libimem_plugin.dll libaccess_imem_plugin.dll libaccess_concat_plugin.dll libdshow_plugin.dll; do
  rm -f "$P/access/$f"
done
for f in libx26410b_plugin.dll libx264_plugin.dll libx265_plugin.dll libaom_plugin.dll liblibass_plugin.dll libzvbi_plugin.dll libfluidsynth_plugin.dll \
         libtwolame_plugin.dll libspeex_plugin.dll libcrystalhd_plugin.dll libpng_plugin.dll libjpeg_plugin.dll libkate_plugin.dll \
         libttml_plugin.dll libwebvtt_plugin.dll libdvbsub_plugin.dll libqsv_plugin.dll; do
  rm -f "$P/codec/$f"
done
find "$P/video_filter" -type f ! -name libdeinterlace_plugin.dll ! -name libsharpen_plugin.dll -delete
rm -f "$P"/plugins.dat
[ -f "$P/audio_output/libwasapi_plugin.dll" ] || [ -f "$P/audio_output/libmmdevice_plugin.dll" ] || ls "$P/audio_output"
[ -f "$P/video_output/libvmem_plugin.dll" ] || { echo "缺 libvmem（vlcj 回调画面要它）"; exit 1; }

# 启动器：wscript 启 javaw（javaw 是窗口程序，不弹黑框；.vbs 本身也不弹）
crlf() { sed 's/$/\r/'; }
cat <<'VBS' | crlf > "$D/ZXYS.vbs"
' ZXYS Next launcher (no console window)
Set fso = CreateObject("Scripting.FileSystemObject")
d = fso.GetParentFolderName(WScript.ScriptFullName)
Set sh = CreateObject("WScript.Shell")
sh.CurrentDirectory = d
sh.Run """" & d & "\jre\bin\javaw.exe"" -Xms64m -Xmx1024m -Dfile.encoding=UTF-8 -Dzxys.vlc.dir=""" & d & "\vlc"" -jar """ & d & "\app\ZXYS.jar""", 1, False
VBS
cat <<'VBS' | crlf > "$TMP/soft.vbs"
' ZXYS Next launcher - software rendering (old GPU / black window / green screen)
Set fso = CreateObject("Scripting.FileSystemObject")
d = fso.GetParentFolderName(WScript.ScriptFullName)
Set sh = CreateObject("WScript.Shell")
sh.CurrentDirectory = d
sh.Run """" & d & "\jre\bin\javaw.exe"" -Xms64m -Xmx1024m -Dfile.encoding=UTF-8 -Dskiko.renderApi=SOFTWARE -Dzxys.vlc.dir=""" & d & "\vlc"" -jar """ & d & "\app\ZXYS.jar""", 1, False
VBS
mv "$TMP/soft.vbs" "$D/ZXYS-软件渲染.vbs"
cat <<'BAT' | crlf > "$D/ZXYS-调试.bat"
@echo off
chcp 65001 >nul
cd /d "%~dp0"
"%~dp0jre\bin\java.exe" -Xms64m -Xmx1024m -Dfile.encoding=UTF-8 -Dzxys.vlc.dir="%~dp0vlc" -jar "%~dp0app\ZXYS.jar"
echo.
echo 程序已退出（退出码 %errorlevel%），把上面的日志截图发给我。
pause
BAT
{ printf '\xEF\xBB\xBF'; cat <<TXT | crlf; } > "$D/说明.txt"
ZXYS Next $VER（Windows x64 绿色版）

启动：双击 ZXYS.vbs（不弹黑框）。
画面黑屏/窗口花屏/很卡：改用「ZXYS-软件渲染.vbs」。
闪退或打不开：双击「ZXYS-调试.bat」，把黑框里的日志截图发回来。

自带：Java 17 运行时（jre\）、VLC $VLC_VER 播放组件（vlc\，已瘦身），不用另外安装。
数据目录：%APPDATA%\ZXYS\files（导入的源、收藏、断点都在这里）。
照旧 Windows 版：支持采集接口（type 0 XML / type 1 JSON）、直播 m3u/txt；jar / py / js 爬虫源导入时跳过（只有安卓版能跑，可投屏到安卓电视看）。
导入：设置 → 源与导入 →「点播」/「直播」行（点行导入，🏠 选首页源/删源/测速，⟲ 历史重导）。
返回：Esc、鼠标侧键「后退」或左上角返回钮；播放页按 F / F11 切全屏，Esc 退出播放并退出全屏。
TXT

mkdir -p "$(dirname "$OUT")"
rm -f "$OUT"
( cd "$TMP" && python3 - "$NAME" "$OUT" <<'PY'
import os, sys, zipfile
name, out = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
    for root, dirs, files in os.walk(name):
        dirs.sort()
        for f in sorted(files):
            p = os.path.join(root, f)
            z.write(p, p)
PY
)
du -sh "$D" "$OUT"
