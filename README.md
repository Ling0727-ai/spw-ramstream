# spw-ramstream

> **Salt RAMStream — 网络音乐内存流**
> 面向 Salt Player for Windows（SPW）创意工坊的网络音频流插件构想：从 SMB、WebDAV、HTTP(S) 直链等网络位置读取音乐，支持**懒加载 + 预加载**与**纯内存分块缓存（不落盘到 Temp）**。

## 1. 可行性结论

**总体可行。**

- **宿主能力**：SPW 创意工坊插件基于 **PF4J（Java/Kotlin，完整 JVM 环境）**，打包为 `.spmod` / `.zip`，可直接集成成熟的网络与协议库（如 SMB2/3 的 `smbj`、HTTP/WebDAV 的 `OkHttp` 等）。
- **社区先例**：已有多个 SPW 远程音源插件验证了接入方案：
  - [`Moriafly/spw-workshop-api`](https://github.com/Moriafly/spw-workshop-api) — 官方插件 API
  - [`FUFUTPR/spw-netease-plugin`](https://github.com/FUFUTPR/spw-netease-plugin) — 网易云在线播放
  - [`Mystery00/spw-navidrome-plugin`](https://github.com/Mystery00/spw-navidrome-plugin) — Navidrome / Subsonic 串流
  - [`guobaisanxiu/Salt-Asmr-One`](https://github.com/guobaisanxiu/Salt-Asmr-One) — 通过本机 `127.0.0.1` 中继媒体流，复用 SPW 原生队列、音量、音效与播放页
- **待 PoC 首要确认**：SPW 自研 **Pisces** 播放引擎在公开 API 下是否原生接受 `http://127.0.0.1:<port>/...`（含 `206 Partial Content` / `Range` Seek），以及是否会自行产生磁盘缓存。若公开 API 不直接接受 HTTP URL，则需评估实验性 `Direct Hook API`（`CLASS_TRANSFORM`）。

## 2. 核心架构设想

```text
SMB2/3 (smbj) / WebDAV / HTTP(S) 直链
            │
            ▼
  SeekableAudioSource (按 [offset, length] 拉取)
            │
            ▼
  内存分块缓存 (Chunked LRU / Ring Buffer, 不写 %TEMP%)
            │
            ▼
  本机回环 HTTP 代理 (127.0.0.1:<random_port>, 支持 Range / 206)
            │
            ▼
  Salt Player (Pisces 播放引擎)
```

### 懒加载与预加载策略

- **懒加载**：浏览目录和加入队列时，仅拉取目录列表、文件名及必要的首尾元信息块，不下载完整音频文件。
- **预加载**：通过 `WorkshopApi.playback` 监听播放状态与进度，在当前曲目缓冲充足或接近尾声时，后台异步预取下一首的开头分块（如前 1–2 MB）及基础元数据，实现切歌快速起播。

## 3. 关键风险与约束

| 风险点 | 说明 | 应对方向 |
| :--- | :--- | :--- |
| **Pisces HTTP 流兼容性** | 需实测 `Range`、精确 Seek、FLAC/WAV/DSD 解码与切歌行为 | Step 1 用最小 PoC 优先验证 |
| **大文件内存压力与 GC** | 高码率无损单曲可达 100 MB–1 GB+，整首进堆易触发 GC 抖动 | 采用定长分块（如 256 KB / 512 KB）+ 总内存上限（如可配置 128 MB / 256 MB）+ LRU 淘汰 |
| **元数据与封面读取** | 常规 Tag 解析库可能触发整文件读取 | 仅按 `Range` 读取头部（ID3v2 / FLAC Metadata / MP4 `moov`）与尾部（APEv2 / ID3v1）；失败则回退文件名 |
| **无 `Range` 支持的直链** | 部分临时直链不支持 `Accept-Ranges: bytes` 或会过期 | 退化为顺序流 + 内存环形缓冲（限制任意向后 Seek），并支持直链过期刷新 |
| **本地代理与凭据安全** | 需防止本机其他进程探测或日志泄漏账号密码 | 仅绑定 `127.0.0.1` + 随机 Path Token；日志屏蔽凭据与完整媒体地址 |
| **实验性 Hook 稳定性** | `UnstableSpwWorkshopApi`（`CLASS_TRANSFORM`）随宿主升级可能失效 | 优先使用公开 API，将 Hook 作为最后兜底 |

## 4. 建议 MVP 路线

1. **Step 1 — 最小 PoC 验证**：插件内起 `127.0.0.1` 内存 HTTP `Range` 服务，将一个本地读入内存的 FLAC 文件通过回环 URL 交给 SPW 播放，确认可正常起播、Seek、切歌，且不产生音频 Temp 文件。
2. **Step 2 — 协议与缓存基础**：先接通 **HTTP(S) 直链** 和 **WebDAV**，实现目录懒加载与定长分块 LRU 内存缓存。
3. **Step 3 — 预加载与 SMB**：接入 `WorkshopApi.playback` 实现下一首首块预取，再引入 `smbj` 支持 SMB2/3。

## 5. 参考资料

- [Salt Player Workshop 文档](https://saltplayer.com/workshop)
- [Moriafly/spw-workshop-api](https://github.com/Moriafly/spw-workshop-api)
- [FUFUTPR/spw-netease-plugin](https://github.com/FUFUTPR/spw-netease-plugin)
- [Mystery00/spw-navidrome-plugin](https://github.com/Mystery00/spw-navidrome-plugin)
- [guobaisanxiu/Salt-Asmr-One](https://github.com/guobaisanxiu/Salt-Asmr-One)
