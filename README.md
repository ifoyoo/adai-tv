<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="88" alt="阿呆 TV" />
</p>

<h1 align="center">阿呆 TV</h1>

<p align="center">
  专为 <b>Android 5.1+ 老旧电视盒子</b> 打造的极简低内存影视 & IPTV 客户端
</p>

<p align="center">
  <a href="https://github.com/ifoyoo/adai-tv/actions/workflows/ci.yml">
    <img src="https://github.com/ifoyoo/adai-tv/actions/workflows/ci.yml/badge.svg" alt="CI" />
  </a>
  <img src="https://img.shields.io/badge/Android-5.1%2B%20(API%2021)-3DDC84?logo=android&logoColor=white" alt="Android 5.1+" />
  <img src="https://img.shields.io/badge/Kotlin-Media3%20ExoPlayer-7F52FF" alt="Kotlin Media3" />
  <img src="https://img.shields.io/badge/APK-~2.7%20MB-0EA5E9" alt="APK Size" />
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-F59E0B" alt="MIT License" />
  </a>
</p>

---

**阿呆 TV** 基于 **Kotlin + AndroidX Media3 (ExoPlayer) + OkHttp** 从零原生开发（非原版 TVBox 二开），协议兼容开源 **TVBox**（`tvbox.json`）、**MacCMS v10**（`type=1`）及通用 TXT / M3U 直播源，交互致敬 **TVBox / FongMi TV** 社区生态。

## 核心功能

- **正交筛选导航**：7 大主频道 + 题材 / 排序（热门·最新·经典）/ 年份任意组合筛选 + 首页继续观看，兼容第三方订阅自动回退。
- **智能去广告**：默认开启，支持 `tvbox.json` 广告域名拦截与 HLS `#EXT-X-DISCONTINUITY` 插片剥离（保留密钥、跳过直播、防误杀熔断）。
- **电视端快搜**：内置 6×6 拼音首字母键盘 + 实时中文联想词，服务端数万级片名拼音词典毫秒命中并自动联查上游多源。
- **电视端播放**：30 集分段选集、智能加速快进、跳片头、倍速/画幅、硬软解切换、故障自动切备用线。
- **IPTV 直播**：多源三栏选台、上下键换台、右键切线路、退后台自动暂停。

## 核心原理

| 老盒子痛点 | 解决方式 | 实测（荣耀盒子 Android 5.1 / 32 位） |
| :--- | :--- | :--- |
| 海报图大导致 OOM 闪退 | `RGB_565` 8MB 硬限缓存 + 快滑暂停 + 10 页受控瀑布流分段 + 服务端缩图 | 空闲 **~23 MB**，连续刷片不涨内存 |
| 高码率缓冲爆内存 | Media3 `DefaultLoadControl` 12MB 缓冲上限 + 硬解优先/软解兜底 | 1080P 硬解播放 **~42 MB** |
| Android 5.1 HTTPS 失效 | 自定义 `Tls12SocketFactory` 强制 TLS 1.2，支持纯 HTTP 中转 | 直连 / 中转均可正常起播 |
| 切片中插广告 | OkHttp 拦截层解析 M3U8 连续块特征并实时剥离 | 自动跳过插片广告 |

## 目录结构

```text
├── app/       # Android TV 客户端（Kotlin + Media3，minSdk 21）
├── server/    # 可选 Python 聚合 / 缩图 / HTTP 中转参考服务端
└── scripts/   # 打包与发布脚本
```

## 快速构建

环境：**JDK 17** + **Android SDK (API 35)**

```bash
cp signing.properties.example signing.properties
# 按需填写签名配置与默认订阅地址（已 gitignore）
./gradlew testReleaseUnitTest assembleRelease --no-daemon
```

产物位于 `app/build/outputs/apk/release/app-release.apk`（V1 + V2 双签名）。

## 免责声明与协议

- 本项目仅包含通用本地播放器与框架代码，**不提供、不托管任何视频内容或数据源**，请仅接入合法合规来源。
- 基于 [MIT License](LICENSE) 开源；致敬 **TVBox / FongMi TV**、**AndroidX Media3** 与 **OkHttp**。
