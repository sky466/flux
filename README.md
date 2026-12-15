# Flux

iOS 直播流解析与 m3u8 播放器，单文件 Objective-C 原生实现（`main.m`），
通过 TrollStore 安装，iOS 14+。

## 功能

- **直播间解析**：粘贴分享口令 / 短链 / 完整链接，解析出多清晰度、多线路流地址
  - 支持抖音、虎牙、哔哩哔哩
  - 解析历史记录（平台徽章、主播名、流条数）
  - 点流地址直接播放，长按保存 / 复制
- **m3u8 播放**：链接管理与播放
  - 分组（新建 / 重命名 / 删除 / 长按拖动排序）、搜索、最近
  - 长按链接：移动、移动到分组、修改、复制链接、删除
  - 保存的直播间链接每次播放自动重新解析，不怕流地址过期
  - 剪贴板导入、备份导入 / 导出（标准 m3u，含 group-title）
  - 浅色 / 深色模式、震动反馈开关
- **分享扩展**：在抖音等 App 点分享选 Flux，自动打开并解析
- **剪贴板自动识别**：打开解析页自动填入并解析剪贴板里的直播口令
- **播放器**：画中画、后台播放、倍速、画面比例、码率上限、睡眠定时；
  手势：横滑快进/快退、左半屏上下滑亮度、右半屏上下滑音量；
  虎牙自动重签名、多 CDN 线路卡顿自动切换；同名链接失败自动切备用线路

注：iOS 系统播放器不支持 FLV / RTMP / RTSP / MKV，解析结果只列 m3u8 / mp4。

## 构建

Linux + LLVM + iPhoneOS SDK + ldid：

```sh
SDK=/path/to/iPhoneOS16.5.sdk LDID=/path/to/ldid ./build.sh
```

产物 `Flux-v1.1.ipa`，用 TrollStore 安装。

包名 `app.flux.live`。

## Flux TV（安卓电视版）

`tv/` 目录是电视版源码，包名同为 `app.flux.live`，最低 Android 4.0
（API 14），为乐视 X50 Air（Android 4.3）等老电视打造。APK 见
[Releases 的 tv-v1.1](https://github.com/sky466/flux/releases/tag/tv-v1.1)。

- **播放内核**：ijkplayer（FFmpeg），硬解 / 软解自动回退，本地 HLS 中继
  解决抖音 CDN 等老设备直连超时；Conscrypt 现代 TLS 兼容 Cloudflare
- **虎牙续签**：保存的虎牙链接每次播放自动重新签名 + 多线路切换，
  不怕流地址十几分钟过期
- **直播间解析**：手机推送页粘贴分享口令解析多清晰度线路
  （抖音 / 虎牙 / B站），
  也可以直接把房间链接推到电视，播放时自动解析
- **手机推送页**：电视显示二维码，手机浏览器打开即可推送链接、
  导入频道表、批量管理、上传视频（最大 2GB）、上传安装包更新、
  电视截图、链接测速；推送 / 链接 / 管理 / 工具四页
- **链接管理**：分组、收藏、最近播放、搜索、失效标记与健康检测、
  备份导出 / 导入（与 iOS 版同格式，带 group-title）
- **点播**：断点续播、画面比例、码率显示、定时关闭、开机自动播放
- **DLNA 投屏接收**、遥控器 + 触摸双操作、浅色模式
- **AirPlay 屏幕镜像接收**（v1.1 新增）：iPhone / Mac 镜像到老电视，
  默认 720p30，锁屏保声音与最后一帧，镜像时自动暂停电视播放；
  日志在手机推送页工具页。接收端源自开源项目
  [coderhwz/airplay-fit](https://github.com/coderhwz/airplay-fit)（GPL-3.0，
  见 `tv/LICENSE-airplay-gpl3.txt`），降级适配 Android 4.3

构建：`tv/build.sh`（需要 JDK + Android SDK build-tools）。
