# Ifboard 电脑版（Windows）

一个安装包装好输入法和控制中心，和手机上的 Ifboard 互通剪贴板、词库、设置和文件。输入引擎由 [小狼毫](https://github.com/rime/weasel) 修改而来（Rime），源码在 [`windows-engine` 分支](https://github.com/Lewsol/Ifboard/tree/windows-engine)。

## 安装

1. 到 [Releases](https://github.com/Lewsol/Ifboard/releases/latest) 下载 `Ifboard-Windows-Setup-<版本>.exe`。
2. 双击安装。只装这一个就够了，输入引擎已经在里面，也只有它一个要更新和卸载。
3. 装好后按 `Win+Space` 切换输入法就能用。控制中心：右键任务栏的「中 / 英」选「打开 Ifboard」，或者从开始菜单打开。

升级直接装新版本，设置、词库和下载过的模型都会保留。1.6.x 及以前会另外装一个「小狼毫输入法」，升级时会自动移除。

如果你自己另外装过小狼毫：Ifboard 和它共用 `%APPDATA%\Rime` 里的词库，不能同时用，安装时会先问你要不要换成 Ifboard。

批量部署时可以静默安装（务必带上 `/NORESTART`，否则可能直接重启电脑）：

```powershell
.\Ifboard-Windows-Setup-<版本>.exe /VERYSILENT /SUPPRESSMSGBOXES /NORESTART
```

## 能做什么

- **打字**：全拼、7 种双拼、墨奇音形，可开模糊音。词库可选雾凇或万象；语法模型（约 400 MB）可以在控制中心按需下载，不装也能正常打字。
- **候选栏按习惯来**：方向键可以左右选词或上下选词；左右选词时按 `↓` 展开更多候选词，用上下左右或数字键选，`Esc` 收起，可以关掉；翻页键 `Tab`、`- =`、`, .`、`[ ]` 各自能开关；`;` `'` 选第二、三个词；按 `Ctrl+Delete` 可以屏蔽高亮的候选。学过的中文词会先清除学习记录，单字不屏蔽。
- **个人词库**　多次输入 `Ifboard` 后，打 `ifbo` 即可补全，词库同步后手机也能沿用这个写法。在「词库与联想 → 学到的词」里点「清除学习记录」可以从头学。点「不再推荐」会保留词频，日后可在「已屏蔽」页恢复。
- **所有设备的剪贴板**：按 `Alt+V` 打开，手机上复制的内容在这里直接粘贴。
- **快捷键自己定**：打开传输文件窗口、粘贴为纯文本、粘贴固定条目、重启输入法、切换简繁等 18 项都能在「快捷键」页改成顺手的组合键。
- **和手机互传文件**：右键文件选「发送到 → Ifboard 手机」，或者拖进「传输文件」窗口。
- **同步**：和手机用同一个同步向导，通过 Cloudflare 或自建中继合并词库、个人短语和设置。在「同步与传输 → 同步设备」中查看和管理设备。只在同一个 Wi-Fi 里使用时，可以同步剪贴板和传输文件。
- **外观**：几套候选窗皮肤，可以导入小狼毫皮肤，也可以自己选候选字体，也能跟随 Windows 的主题色和深浅色。
- **一键检查更新**：软件、词库和语法模型一起查。

## 自己编译安装包

需要 `.NET 8 SDK`、`Inno Setup 6` 和[共享码表的 Rust 与 MSVC 构建环境](../docs/BUILD.md)。请使用 x64 主机。

1. 准备输入引擎：下载 `windows-engine` 分支 GitHub Actions 的产物 `ifboard-engine`，解压到 `windows/engine/`（里面直接就是 `IfboardEngine.exe`）。
2. 准备雾凇拼音数据目录，用 `-RimeIceSource` 或环境变量 `RIME_ICE_DIR` 指定（默认读 `%APPDATA%\Rime`）。想换成更新的雾凇词典，把官方仓库的 `cn_dicts` 放在 `RIME_ICE_DICTS` 指定的目录里（默认是仓库旁边的 `rime-ice-dicts`），打包时会覆盖进去。
3. 在 `windows/` 目录依次执行：

```powershell
.\scripts\stage-public-data.ps1 -RimeIceSource "C:\path\to\rime-ice-data"
dotnet publish .\IfboardWin\IfboardWin.csproj -c Release -r win-x64 --self-contained true -p:DebugType=none -p:DebugSymbols=false -o .\dist\IfboardWin-win-x64
& "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe" .\installer\IfboardSetup.iss
```

安装包在 `windows\dist\Ifboard-Windows-Setup-<版本>.exe`。打包脚本会检查安装包里没有个人词频、短语或账号信息。

```text
windows/
├─ engine/              输入引擎（从 windows-engine 分支编译，不进仓库）
├─ IfboardWin/          控制中心（.NET 8 WPF）
├─ IfboardWin.Tests/    单元测试
├─ scripts/             整理词库、隐私检查、安装后部署
└─ installer/           Inno Setup 安装脚本
```
