#!/bin/bash
# 0.4.3：把官方 VLC win64 解压目录里的 libvlc/libvlccore + plugins 拷到 <目标>，并按旧 Windows 项目裁剪表瘦身。
# 用法：scripts/vlc-win-trim.sh <vlc-3.0.x 解压目录> <目标目录，如 desktopApp/resources/windows/vlc>
# （裁剪表与 scripts/pack-windows.sh 相同；windows.yml 用它把 VLC 放进 Compose 的 appResources）
set -euo pipefail
V=${1:?vlc dir}; D=${2:?dest}
mkdir -p "$D"
cp "$V/libvlc.dll" "$V/libvlccore.dll" "$D/"
cp -r "$V/plugins" "$D/plugins"
P=$D/plugins
rm -rf "$P/access_output" "$P/stream_out" "$P/mux" "$P/visualization" "$P/services_discovery" "$P/meta_engine" \
       "$P/stream_extractor" "$P/lua" "$P/text_renderer" "$P/spu" "$P/gui" "$P/control" "$P/video_splitter"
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
# 0.4.3 再瘦身（画面只走 vmem 回调，不用 VLC 自己的窗口输出；只播网络流 / 本地文件）：
rm -f "$P"/codec/{libdav1d,libaribsub,libtheora}_plugin.dll                       # AV1(dav1d)/ARIB 字幕/Theora：采集源用不到
rm -f "$P"/access/{libvnc,libdvdnav,libdvdread}_plugin.dll                        # VNC / DVD
rm -f "$P"/demux/{libsid,libgme,libmod,libmpc,libdemux_chromecast,libsmf,libdmxmus,libnsc,libnuv,libpva,libty,libvoc,libxa,libdemux_cdg,libdiracsys,libtta}_plugin.dll  # 游戏机/MOD 音乐/冷门容器
rm -f "$P"/audio_filter/{libspatialaudio,libsamplerate,libkaraoke,libaudiobargraph_a,libstereo_widen,libchorus_flanger,libdolby_surround_decoder,libspatializer}_plugin.dll  # 环绕声/高质量重采样（有 speex/ugly 重采样兜底）/音效
rm -f "$P"/misc/{libaddonsfsstorage,libaddonsvorepository,libfingerprinter,libaudioscrobbler,libexport,libstats,libvod_rtsp}_plugin.dll   # 保留 gnutls(https)/xml(DASH)/logger
rm -f "$P"/video_output/{libcaca,libglwin32,libgl,libwgl,libglinterop_dxva2,libdirectdraw,libflaschen,libyuv,libdrawable}_plugin.dll   # 只留 vmem/vdummy/direct3d*/wingdi/winhibit
rm -f "$P"/stream_filter/{libaribcam,libadf,librecord}_plugin.dll
rm -f "$P"/plugins.dat
[ -f "$P/video_output/libvmem_plugin.dll" ] || { echo "缺 libvmem（vlcj 回调画面要它）"; exit 1; }
du -sh "$D"
