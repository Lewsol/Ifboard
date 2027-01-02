<p align="center">
  <img src="docs/images/icon-if.png" width="88" height="88" alt="Ifboard 的 If 图标">&nbsp;&nbsp;
  <img src="docs/images/icon-keyboard.svg" width="88" height="88" alt="Ifboard 的键盘图标">
</p>

<h1 align="center">Ifboard</h1>

<p align="center">手机和电脑通用的中文输入法。开源，无广告，不上传输入内容。</p>

<p align="center">Android · Windows · iPhone / iPad（测试版）</p>

<p align="center">
  <a href="https://github.com/Lewsol/Ifboard/releases/latest"><b>下载最新版</b></a>
  · <a href="#安装">安装</a>
  · <a href="#多设备同步">多设备同步</a>
  · <a href="#常见问题">常见问题</a>
</p>

<p align="center">
  <img src="docs/images/keyboard.png" width="31%" alt="浅色页面上的键盘">
  <img src="docs/images/keyboard-dark.png" width="31%" alt="键盘颜色跟随深色页面">
  <img src="docs/images/settings.png" width="31%" alt="设置">
</p>

## 功能

- **输入方案**：全拼、双拼、九键、注音、仓颉、五笔、笔画等，另有英文和近 30 种语言。各平台支持的方案不同，安卓最全。
- **纠错与滑行**：按偏时根据前后文纠正，手机上中英文都能滑行输入。
- **[中英文连续混输](#中英文连续混输)**　在中文模式连打拼音、英文和型号，支持 Windows 和安卓。
- **混排空格（安卓）**：在「输入方案与语言 → 中文」中开启「字母和数字前后自动加空格」。打字和内置语音输入都会把「用AI写了3篇」变成「用 AI 写了 3 篇」。
- **词库**：雾凇拼音或万象词库，可选语法模型。可管理[个人词库](#统一个人词库)，安卓还能根据上文联想下一个词。
- **候选**：电脑上按 ↓ 可以展开更多候选词，用方向键或数字键选。
- **选词粘贴（安卓）**：轻点刚复制的文字提示或剪贴板记录，直接粘贴全文。只想粘贴一部分时，长按提示，或长按剪贴板记录后点「选词」。按词或按字点选，也可以横滑连选，再点「粘贴所选」按原文顺序粘贴。
- **外观**：主色可调，键盘可以和软件用同一个颜色，也可以跟随当前应用；横屏可左右分开，或加一块数字键（安卓）。皮肤可以导入和导出（安卓）；iPad 使用和系统键盘相近的排法。
- **语音、手写和翻译**（安卓）：语音可离线识别，也可以按住空格说话；手写支持手指和手写笔；翻译可在线、离线，或使用自己的接口。
- **多设备同步**：剪贴板、截图、文件、词库和设置，发出前加密。
- **隐私**：打字、学词、离线语音、离线翻译和手写认字都在本机完成。只有同步、下载、翻译、检查更新等功能会联网。

## 安装

| 系统 | 文件 | 下载 |
|---|---|---|
| Android | `Ifboard-<版本>-arm64-v8a.apk` | [最新版](https://github.com/Lewsol/Ifboard/releases/latest) |
| Windows | `Ifboard-Windows-Setup-<版本>.exe` | [所有版本](https://github.com/Lewsol/Ifboard/releases) |
| iPhone / iPad（测试版） | `Ifboard-iOS-<版本>-unsigned.ipa` | [所有版本](https://github.com/Lewsol/Ifboard/releases) |

各平台不一定同时更新。Windows 和 iPhone 请在「所有版本」里找最近一个带对应文件的版本。

<!-- 国内网盘：填好链接后去掉这行注释的头尾就会显示
从 GitHub 下载太慢的话，也可以用国内网盘：[网盘名](链接)（提取码：xxxx）。网盘里的文件和 GitHub 上的一样，更新可能晚一点。
-->

- **Android**：首次打开有新手引导。小米、vivo 等手机上，如果键盘上的按钮没反应，请允许「后台弹出界面」。小米、红米可以在系统设置的「全面屏键盘优化」里选「多功能键盘」，显示系统自带的底部功能条。
- **Windows**：双击安装，详见 [Windows 说明](windows/README.md)。
- **iPhone**：需要用 Sideloadly 或 SideStore 自行签名。安装后在「设置 → 通用 → 键盘 → 键盘」里添加 Ifboard；同步剪贴板需要打开「允许完全访问」。

## 长句智能纠错

内置全拼和双拼都支持长句纠错，包括雾凇、明月拼音（繁体）和小鹤、自然码、微软、搜狗、智能 ABC、紫光、拼音加加双拼。Android 还支持中文九键、14 键和 18 键拼音。

例如用全拼输入 `jintianwanshangyiqichifna`，或用自然码输入 `jntmwjuhyiqiiijf`，都可以选到「今天晚上一起吃饭」。原候选仍可选，拼音也可以继续编辑。

Android 自动启用，雾凇和小鹤还会参考触点。Windows 在「按键与纠错 → 拼写纠错」打开后启用。全拼超过 14 键、双拼超过 8 键时开始分段检查，最多检查 64 键，每次尝试修正一处邻键误按、颠倒、漏键或多键。已选定部分文字、九键手动锁定读音或输入分隔符后，保留原组字。错按后仍能拼成完整音节时，可能不会触发纠错。

## 统一个人词库

在电脑上多次输入 `Ifboard`，开启「词库和设置」同步后，手机上打 `ifbo` 就能补全为 `Ifboard`。安卓的英文滑行、触摸纠错和下一词联想也会沿用常用写法。使用支持热词的精准语音模型时，打开「认识你常用的词」，语音输入也能参考这些词。

在「词库与联想 → 学到的词」管理中英文词条。请把两端都更新到支持个人词库的版本，再同步清除和屏蔽记录。

| 想做什么 | 操作和效果 |
| --- | --- |
| 让一个词从头学 | 选「清除学习记录」。基础词库和手动添加的词条保留，以后还可以重新学 |
| 让一个词停止参与推荐 | 选「不再推荐这个词」。英文不区分大小写，屏蔽期间暂停学习。想用回来时，在「已屏蔽」里点「恢复」 |
| 只改一个接法 | 安卓长按联想词，选「忘掉这个接法」。例如只取消「明天 → Ifboard」，不影响「今天 → Ifboard」。可在本机「词库与联想 → 自动联想 → 已隐藏的接法和联想词」恢复 |

屏蔽只影响推荐和学习。你仍可照原样打字，语音也可能听出你实际说的词。清除会重置学习次数，旧同步快照中可能仍有历史记录。

## 中英文连续混输

使用雾凇全拼或内置双拼，在简体中文模式下可以直接连打拼音、英文和型号。全拼输入 `wozaiyongchatgptxiedaima`，开启混排空格后按空格可上屏「我在用 ChatGPT 写代码」。常用英文沿用学词记录里的大小写。

- **调整分段**　`woaini` 首选「我爱你」，也能选「我 AI 你」和原始字母串。要把 AI 放在首选，输入 `wo'ai'ni`。Windows 用英文单引号，安卓全拼可以按「分词」键。
- **输入型号**　`woyongiphone17pro` 可选「我用 iPhone 17 Pro」。识别到型号时数字会接着写入，按空格确认。普通拼音后仍可用数字选词。
- **混排空格**　Windows 在「输入方案 → 标点与空格」设置，默认开启。安卓沿用「输入方案与语言 → 中文 → 字母和数字前后自动加空格」，提交时生效。关闭后上例为「我用iPhone 17 Pro」。

## 候选词置顶与调序

在安卓上长按候选词，在 Windows 上先用方向键选中候选。手动顺序只对当前输入方案和完整编码生效。例如在雾凇全拼里把「微信」固定到 `wx` 的第一位，`weixin` 和小鹤双拼的顺序都不变。

| 操作 | Windows 快捷键 |
| --- | --- |
| 置顶、取消固定 | `Ctrl+Shift+Home`、`Ctrl+Shift+End` |
| 前移、后移一位 | `Ctrl+Shift+↑`、`Ctrl+Shift+↓` |
| 在当前编码下隐藏 | `Ctrl+Shift+Delete` |
| 添加到常用语 | `Ctrl+Shift+Enter` |
| 取字 | `Ctrl+Shift+→`，再按数字选字，按 `Esc` 返回 |

带 ↑ 标记的词已固定。在「词库与联想 → 候选词置顶与调序」中可拖动同一编码下的固定词、取消固定或恢复隐藏的词。添加常用语时，触发码取自当前编码中的字母和数字。只有一位时会重复一次，例如输入 w 时添加的常用语可用 ww 触发。

开启词库和设置同步后，两端相同方案的记录会一起同步。离线改动按词合并，同一条记录保留较新的操作。

## 多设备同步

在「同步与传输 → 同步设置向导」里设置第一台设备，其他设备粘贴配对信息即可。

| 方式 | 说明 |
|---|---|
| **Cloudflare**（推荐） | 速度最快，使用自己的免费账号，由向导部署 |
| **[自建中继服务器](server/README.md)** | 使用自己的服务器，同步剪贴板、词库、设置和文件。需要 1.7.4 或更新的版本 |
| **同一个 Wi-Fi** | 不用账号，只同步剪贴板和文件 |

Android 和 Windows 选择 Cloudflare 或自建中继后，可以在「同步与传输 → 同步设备」查看当前组的设备数量、最近同步时间，给设备改名或清理旧记录。仅局域网模式不提供设备管理。

- 设备总数包含本机。近 7 天同步过的设备按中继收到的记录统计，频繁收发时每半小时更新一次。旧版名片没有可靠的时间，会显示「暂无记录」。
- 清理只移除该设备的记录和同步别名，保留词库、设置、文件和访问权限。设备再次同步后会重新出现。
- 之前选择 OneDrive 或 WebDAV 的设备升级后使用仅局域网模式。要继续跨网络同步，请用向导选择中继并配对。原网盘上的内容不会自动迁移或删除。

手动部署和原理见 [云中转说明](cloudflare/relay/README.md)。

## 常见问题

<details>
<summary>雾凇词库和万象词库选哪个？</summary>

默认的雾凇够日常使用。万象收录的人名、地名更多，需另外下载约 26 MB。两者可以随时切换，学过的词会保留。
</details>

<details>
<summary>要不要下载语法模型？</summary>

它能提高整句的准确率。有两个可以选：万象模型最准，约 366 MB；Qwen 小模型省空间，约 20 MB，准确率接近。不下载也能正常使用。
</details>

<details>
<summary>配对信息能发给别人吗？</summary>

不能。拿到它的人可以看到同步的内容。如果已经泄露，请在「同步与传输」里生成新的配对码。
</details>

<details>
<summary>更新后要重新设置吗？</summary>

不用。直接覆盖安装，设置、词库和模型都会保留。
</details>

<details>
<summary>玩带反作弊的游戏时打字异常怎么办？</summary>

有些游戏（例如 Apex 英雄）的反作弊会拦截第三方输入法。进游戏前先按 Win + 空格，切到系统自带的英文键盘或微软拼音，退出游戏后再切回来。
</details>

问题反馈：[Issues](https://github.com/Lewsol/Ifboard/issues)，请写明设备型号和 Ifboard 版本。

## 编译

见 [编译说明](docs/BUILD.md)。

## 许可与致谢

安卓版基于 [Fcitx5 for Android（小企鹅输入法）](https://github.com/fcitx5-android/fcitx5-android) 0.1.3 开发，Windows 版的输入引擎由 [小狼毫](https://github.com/rime/weasel) 修改而来（GPL-3.0，源码在 [`windows-engine` 分支](https://github.com/Lewsol/Ifboard/tree/windows-engine)），iPhone 版使用 Rime 引擎。感谢这些开源项目。

- 自建中继服务器由 [@Lewsol](https://github.com/Lewsol) 贡献。
- Qwen 小语法模型和「参考刚打的字」开关由 [@LIPiston](https://github.com/LIPiston) 推荐，并分享了测试结果。
- 源代码使用 [LGPL-2.1-or-later](LICENSE) 协议（与原项目相同）。
- [fcitx5-android](https://github.com/fcitx5-android/fcitx5-android)、[librime-xcframework](https://github.com/ghostflyby/librime-xcframework)（iOS 版使用）、[fcitx5-rime](https://github.com/fcitx/fcitx5-rime)、[librime](https://github.com/rime/librime)、[librime-octagram](https://github.com/lotem/librime-octagram)
- [雾凇拼音 rime-ice](https://github.com/iDvel/rime-ice)（GPL-3.0，含 `ifboard/data/rime_ice.schema.yaml`）
- [万象词库 rime-wanxiang](https://github.com/amzxyz/rime-wanxiang)、[万象语法模型 rime-wanxiang-data](https://github.com/amzxyz/rime-wanxiang-data)、[LufsX/rime](https://github.com/LufsX/rime) 的 Qwen 语法模型（不随安装包分发，由应用下载）
- [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0，离线语音识别引擎）
- [PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR) 的 PP-OCRv6 小号识别模型（Apache-2.0，手写认字用，不随安装包分发，由应用下载；字表 `handwriting_chars.txt` 取自它的配置）、[ONNX Runtime](https://github.com/microsoft/onnxruntime)（MIT）
- [browsermt/bergamot-translator](https://github.com/browsermt/bergamot-translator)（MPL-2.0，离线翻译引擎，用 `ifboard/offline-translate/build.sh` 从官方源码编译）、[Mozilla 翻译模型](https://github.com/mozilla/translations)（MPL-2.0，不随安装包分发，由应用从 Mozilla 服务器下载）
- 联想词表 `ifboard/predict/predict.dat` 用 [librime-predict](https://github.com/rime/librime-predict) 的统计数据（BSD-3-Clause）、雾凇词库和 [OpenCC](https://github.com/BYVoid/OpenCC)（Apache-2.0）生成
- 英文词频 `ifboard/data/ifb_en_freq.tsv` 取自 [AOSP LatinIME](https://android.googlesource.com/platform/packages/inputmethods/LatinIME/) `en_US_wordlist`（Apache-2.0，见 `ifboard/data/NOTICE.LatinIME`）
- [Google Sans](https://github.com/googlefonts/googlesans)（SIL OFL 1.1）、[Material Symbols](https://github.com/google/material-design-icons)（Apache-2.0）
- [ZXing](https://github.com/zxing/zxing)（Apache-2.0，安卓版生成和识别配对二维码）、[QRCoder](https://github.com/Shane32/QRCoder)（MIT，Windows 版生成配对二维码）
- 本项目与 Google、Gboard 无关联；文中提及仅用于描述交互与尺寸参照标准。
