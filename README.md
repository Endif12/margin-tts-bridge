# 朗读桥（Margin TTS Bridge）

把 **Azure 云端语音** 或 **手机自带离线语音** 借给 Obsidian 的 [Margin Reader](https://github.com/Endif12/margin-reader) 插件，用原生前台服务播放，解决 WebView 做不到的两件事：

- **通知栏与锁屏**：显示书名和当前章节，播放/暂停/上一句/下一句/停止都可操作；点击通知卡片或系统媒体播放器直接回到 Margin Reader 阅读界面。
- **锁屏继续播**（前台服务 + 媒体会话）
- **耳机线控**（播放/暂停/停止/上一句/下一句）

插件通过 `127.0.0.1:8790` 回环接口把句子交给本应用；音频在本应用里原生播放，不经过 WebView。Azure Key 只在本次朗读的内存中使用，不写盘。

## 安装

从本仓库的 [Releases](https://github.com/Endif12/margin-tts-bridge/releases) 下载 `margin-tts-bridge-1.60.apk`，在手机上允许「安装未知来源应用」后安装。没有上架应用商店。

## 使用

1. 打开「朗读桥」即自动开启桥（也可以点 **开启桥** 手动开启），保持运行。
2. 复制首页显示的 **配对 token**。
3. Obsidian → 设置 → Margin Reader → 听书：
   - 把 token 粘到 **App 配对 token**
   - 地址保持 `http://127.0.0.1:8790`
   - 播放语音可选 **Azure 云端** 或 **手机系统语音**
   - 点 **测试**，应提示「已连接」
4. 回书里点喇叭开始朗读。锁屏、耳机、通知栏都由系统接管；回到前台时插件会自动对齐高亮。

## 接口

| 路由 | 方法 | 鉴权 | 说明 |
| --- | --- | --- | --- |
| `/health` | GET | 无 | 探活 |
| `/play` | POST | Bearer token | `{mode: azure\|google\|system, azure:{key,key2,region,region2,keys:[],regions:[]}, google:{key,voice}, rate, title, marks:[{at,chapter}], sentences:[...], start}` |
| `/state` | GET | Bearer token | `{playing, paused, index, total, done, chars, title, chapter, current, error, lastTitle, lastCurrent, lastIndex, lastAt, keyIndex, keyCount, keyChars:[...], googleChars:[chirp,wavenet], engine, fallback, usageMonth, usageChars:[...]}` |
| `/control` | POST | Bearer token | `{action: pause\|resume\|stop\|next\|prev}` |

- 只绑定 `127.0.0.1`，外部网络不可达。
- 除 `/health` 外都要求配对 token；token 首次启动随机生成。
- CORS 允许 Obsidian 的 `http://localhost` 源。

## 限制

- 需要保持本应用运行（前台通知）；重启手机后需重新打开一次。
- 手机必须有可用的离线语音引擎（系统语音模式）；Azure 模式需要能访问 `*.tts.speech.microsoft.com`。
- 通知栏依赖 Android 13+ 的通知权限。
- 自签名 APK，后续升级必须用同一签名（发布时会保留签名密钥）。

## 构建

需要 JDK 17 与 Android SDK（platform 36 / build-tools 36）。不使用 Gradle。构建时先用 aapt2 编译 `res/`（通知栏与按钮的自定义矢量图标），因此顺序是 aapt2 → javac（含生成的 R.java）→ d8：

```
powershell -ExecutionPolicy Bypass -File build.ps1
```

产物在 `dist/`。签名密钥 `bridge.keystore` 不随仓库提供。
