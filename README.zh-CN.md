<p align="center">
  <a href="README.md">English</a> · <b>简体中文</b> · <a href="README.zh-TW.md">繁體中文</a>
</p>

# RexPocket

终端多路复用器 [Rex](https://rex.app) 的 Android 客户端。它把你自己的 Rex 服务器上的所有会话一直列到标签页，
点开任意窗格就是一个全屏终端，直接输入。它只和你的 Rex 通信，不经过任何第三方——可以走局域网、
通过 App 内置的 Tailscale 节点走你的 tailnet，或者走电脑自己的 SSH 服务。

| 主页 | 终端 | 夜间终端 |
| --- | --- | --- |
| ![主页](docs/screenshots/home-zh.png) | ![终端](docs/screenshots/terminal-zh.png) | ![夜间终端](docs/screenshots/terminal-dark-zh.png) |

在平板或桌面窗口里，列表常驻在打开的窗格旁边——切换会话或标签页不必离开正在看的终端，底部的按键栏也只是一手可及的宽度。

| 平板：列表与窗格并排 | 平板：设置面板 |
| --- | --- |
| ![平板](docs/screenshots/tablet-panes.png) | ![平板上的设置面板](docs/screenshots/tablet-sheet.png) |

| 设置 | 配色主题 | 标签页 |
| --- | --- | --- |
| ![设置](docs/screenshots/settings-zh.png) | ![配色主题](docs/screenshots/themes-zh.png) | ![标签页](docs/screenshots/tabs-zh.png) |

设置按主题分成一页页，列表下面是搜索框；配色主题是六套终端调色板，每条用它带来的颜色显示；
一个会话的标签页以预览卡片组成的网格打开。

| 切换窗格：这个窗格在标签页的哪儿 |
| --- |
| ![窗格位置](docs/screenshots/pane-hint-zh.png) |

手机上一次只显示一个窗格，两种分屏看起来一样。切换后的一瞬间，角落会按比例画出这个标签页的布局，
正在看的窗格填色——形状取自 Rex 随窗口上报的布局树，跨两行的窗格就画成跨两行。

## 功能

- **所有主机、会话、标签页都在一个页面。** 每个标签页显示里面跑的是什么——pi、Claude、Codex、编辑器
  还是 shell——配上各自的图标和程序设置的标题；有程序在运行或在等你时，图标上会有一个蓝点。
- **真正的终端。** 窗格由 Ghostty 的终端模拟器绘制，数据来自 Rex 自己的流：先是整个终端的快照，
  之后是实时输出。颜色、回滚历史、全屏程序都和桌面上一模一样。
- **为手机设计。** 输入直接进窗格。底部浮动的 dock 里有键盘、回车和一排快捷键：`esc`、`C-c`、按住会连发的
  方向键、Tab、对下一个键生效的 `ctrl`（Shift / Alt 需在设置中开启）（快捷键和手机键盘都适用）、粘贴、回形针和 `/`。设置中可让 `C-c` 在程序空闲时需长按才发送，误触不会清掉写到一半的输入，也可从快捷键栏上去掉（先按 `ctrl` 再按 `c` 仍可发送）。`Fn` 会固定出 Home、End、PgUp、PgDn、Ins、Del、F1-F12 和 `` | ~ ` \ / - _ `` 符号面板，
  快捷键栏上按住的修饰键对它们同样生效。
  按住 `ctrl` 可选 `C-c` `C-d` `C-z` `C-r` `C-l` `C-a` `C-e` `C-w` `C-j`。长按 Tab 并滑到 `S-Tab`、`C-Tab`
  或 `C-S-Tab`，发送 Shift+Tab、Ctrl+Tab 或 Ctrl+Shift+Tab。分屏一次显示一个窗格，用下方的切换条在窗格之间切换，切换后窗格角落会短暂显示这个小图，告诉你它在标签页的哪个位置。**弹出键盘不会改变终端尺寸**——窗格只往上挪到让最底一行内容留在键盘之上，
  顶部提示符不会被顶出屏幕，里面的程序也不会因为键盘进出而重画；**接上实体键盘时 dock 会收起**，因为那些键它本来就有，粘贴和
  发文件仍在菜单里。
- **链接。** 长按程序输出的链接（包括程序设置的超链接），可以打开、复制或分享。
- **文件和图片。** 从手机选择任意文件，发送到正在看的窗格。Rex 把文件存在电脑上，并自己输入它的路径，所以截图可以直接送进 Agent 的提示词。
- **配色主题。** 八套终端调色板——跟随外观、Merino 浅色、Slate 深色、纯黑（AMOLED）、Solarized 浅色、Tokyo Night、Catppuccin Mocha、Alabaster Bright（适合墨水屏）——
  在「设置 → 配色主题」里选，每条用它自己的背景和光标颜色显示；跟随外观时窗格跟着 App 一起变。
- **标签页网格。** 一个会话的标签页以卡片网格打开：最前面的程序、工作目录、每个窗格一行（程序和状态），
  以及这个标签页在等什么。末尾的卡片新建标签页，长按卡片是这个标签页的操作，长按切换条上的窗格胶囊是那个窗格的操作。
- **后台提醒。** 可选：App 在后台时保持连接，程序等你批准、回答、登录或出错时发通知，点通知直接打开那个窗格。
- **和桌面同时用。** 手机只占它正在显示的那个窗格，并按手机尺寸显示；桌面停在它自己的标签页上。
  **交还** 把窗格还给桌面，直到你再 **接管**。
- **不装 Tailscale 也能上 tailnet。** App 自带一个 Tailscale 节点，用 MagicDNS 名字或 `100.x` 地址
  就能连到主机，也不占手机唯一的 VPN 位置。
- **通过 SSH 添加主机。** 填 `ssh://host`，再填账号和密码（或私钥），就能通过机器本来就在跑的 SSH 服务
  连到 Rex，不用对外开放 Rex 端口。第一次连接会显示并记住主机密钥；密钥变了会停下，等你确认。
  tailnet 地址仍然走 App 内置的节点。
- **知道自己旧了。** 每天启动时（以及点设置 › 关于时）去 GitHub releases 查有没有新版本，有就提示；
  你不点就不下载，安装前 Android 只会问一次权限。更新通道决定什么算新版本：**稳定**只收正式版，**尝鲜**收
  最新发布的构建，alpha 和 beta 也算；没选过的安装跟着自己来源那条通道走。
- **浅色与深色**默认跟随手机，也可在「设置 → 外观」中选择浅色或深色。界面支持英文、简体中文和繁体中文。

## 电脑端设置

Rex 要能从手机访问到：局域网、tailnet，或者 SSH 都可以。

**局域网。** 用明文端口启动 Rex：

```sh
rex server start --extra-listen :7297 --allow-anonymous
```

能访问这个端口的人就能完全控制这个 Rex，所以只在你信任的网络里打开它。

**tailnet。** 在电脑上打开 Rex 内置的 Tailscale，它会用自己的 MagicDNS 名字通过 HTTPS 提供 Rex，
路由器上什么都不用开。

**SSH。** 在电脑上装好 Rex（`rex server install` 就会装好），让非交互登录也能运行 `rex`
（App 也会去 `~/.local/bin`、`/usr/local/bin` 和 `/usr/bin` 找）。非交互的 SSH 登录不会读交互式 shell 的 PATH。在 macOS 上，Rex App 把服务端放在 `~/Library/Application Support/com.superlogical.rex/RexServer/` 下，所以要通过 `Versions/Current` 把它链接到上面某个目录，这样更新后仍然有效：

```sh
mkdir -p ~/.local/bin
ln -s "$HOME/Library/Application Support/com.superlogical.rex/RexServer/Versions/Current/Rex Server.app/Contents/MacOS/rex" ~/.local/bin/rex
```

在 Windows 上，使用 Rex 的 Windows 安装程序安装即可将 `rex` 加入系统 `PATH`；App 会直接执行 `rex __internal dial-stdio`，不依赖 `/bin/sh`。

路由器上什么都不用开：App 通过机器自己的 SSH 服务连进去。传输层的完整设计见
[docs/design/ssh-hosts.md](docs/design/ssh-hosts.md)。

## 使用

1. **添加主机。** 列表下面的 **添加主机**，或者设置 › 远程主机，填名字和地址就行：
   - `192.0.2.10`——明文，7297 端口
   - `192.0.2.10:7300`——换个端口
   - `my-mac.tail1234.ts.net` 或 `100.x` 地址——走 Tailscale，443 端口，TLS
   - `ssh://192.0.2.10` 或 `ssh://my-mac.tail1234.ts.net`——走那台机器的 SSH 服务，
     填账号和密码（或私钥）；第一次连接会让你确认主机密钥

   输入框下面那行会显示 App 打算怎么连。

   **或者扫描电脑上的二维码。** 在对话框里点 **扫描二维码配对** 打开相机。电脑上的 Rex 会在
   设置 › 服务器 › 从其他设备配对（或 `rex server tailscale pair`）里显示这个二维码，里面只有电脑的
   tailnet 地址，没有任何凭据；App 会把它填进地址栏，由你确认后保存。手机必须使用同一个 Tailscale 网络。
2. **tailnet 主机要先登录 Tailscale。** 设置 › 通用 › Tailscale，给手机起一个节点名并点 **登录**。App 会打开一次
   登录页，之后节点随 App 启动。如果 Rex 只允许同一个 Tailscale 账号访问，请用电脑所用的账号登录。
   也可以填写自定义控制服务器地址，例如自建的 Headscale 服务。
3. **打开标签页。** 在主页点一个标签页。会话旁边的加号新建标签页，主机的菜单里可以新建会话。
4. **终端里：**
   - 点窗格开始输入。拖动查看回滚，双指缩放改字号，长按选中；长按链接可以打开它。
   - 横滑快捷键栏查看其余按键。设置 → 终端可开启 Shift / Alt，默认隐藏。点一次修饰键用于下一键，快速点两次锁定，再点解除。长按回车换行；
     按住 Ctrl 滑选组合键，或长按 Tab 滑选 Shift+Tab、Ctrl+Tab、Ctrl+Shift+Tab。
   - 标题左侧的分页按钮打开这个会话的标签页网格，会话名打开会话列表。
   - 左右滑动，或用窗格下方的切换条，在分屏的窗格之间切换。
   - 在标签页网格的菜单里可以重命名或结束会话。窗格条上的 `+` 在你正在看的窗格右侧分屏；
     长按窗格胶囊可以重命名或关闭那个窗格。
   - 在主页上长按会话，选择 **重命名会话**。如果会话没有窗格，也可以选择 **结束会话** 并确认。
5. **主页上，** 眼睛按钮只保留有程序在运行或在等你的标签页；搜索可以过滤主机、会话和标签页。
6. 在 **设置 › 通用 › 保持连接** 中选择离开应用后保持连接和保留当前窗格的时长，默认 15 分钟。
   选择 **已关闭** 可立即释放窗格。开启后台提醒后，计时结束时主机仍会保持连接。
7. **后台提醒：** 设置 › 通用 › 后台提醒，并允许通知。监听期间会有一条静默通知，点其中的 **停止** 可关闭提醒。
   重启手机后 App 不会自己启动；Android 的省电策略可能让提醒延迟。

## 反馈问题

App 会把最近几小时的日志留在手机上，所以问题发生之后再报也没问题。

1. **设置 › 开发者与诊断。** 行尾显示 `关闭` 时，App 只保留最近几小时的日志；显示 `记录中` 说明正在录制。
2. 问题已经出现过，就点 **分享报告**，把文件附到 issue 里。只有在操作时才出现的问题，点 **开始记录**，
   复现一次，再回来点 **停止并分享**。
3. **查看报告** 会显示报告的末尾部分，与发送出去的一致，发之前可以先读一遍。
4. **提交 issue** 会把同一份报告复制到剪贴板并打开 issue 页面：粘贴进去，写一下当时在做什么，
   如果分享了文件就一起附上。

报告里有 App 版本、手机、你的主机、连接做了什么，以及 App 自己的日志——最近几小时的，加上你录制的那一段。
地址和主机名会替换成 `<hidden>`；标签页标题、窗格里打印的内容、你输入的内容都不会出现。它是纯文本，
发之前可以先看一眼。

## 工作原理

- **控制连接。** 一条 WebSocket 连 `/api/control`（`rex.control.v1`）。App 订阅 Rex 的事件，会话的
  标签页、每个程序的状态、标题和 shell 所在目录都在变化时推送过来，不做任何轮询。请求并行发送；
  键盘输入单独排一个队，按下的键会按顺序到达程序。
- **窗格。** 第二条 WebSocket 连 `/api/data`（`rex.data.terminal.v1`），先传终端的 `GHOSTSNP` 快照，
  再传输出。流断开后从最后一个字节续传；空闲的窗格不产生流量。
- **窗格归属。** 手机只用 `session.own_block` 占住屏幕上的那个窗格，于是 Rex 按手机的尺寸显示它。
  在标签页和窗格之间切换只发生在手机上，Rex 的当前标签页仍然归桌面。桌面抢走正在显示的窗格时，
  手机会再抢回来，桌面坚持得越久，手机等得越久。交还的窗格一直归桌面，直到你接管。
- **SSH。** 每条 HTTP 或 WebSocket 连接都是一条 SSH exec 通道，在里面运行
  `rex __internal dial-stdio`，把标准输入输出接到那台机器上 Rex 自己的 Unix socket（Windows 上为 named pipe）。App 记住第一次
  看到的主机密钥，之后每次连接都比对；密钥变了就不再重试，等你确认新的。主机直连，地址在 tailnet 上时
  走内置的 Tailscale 节点。
- **Tailscale。** 节点是官方的 `tailscale.com/tsnet` 库，跑在用户态，前面是回环地址上的 SOCKS5 代理，
  只有 App 自己的连接走它。节点的 UDP 绑定在手机的 Wi-Fi 或移动网络上，在 VPN 允许 App 绕过时会绕开 Clash
  这类代理 VPN，这样才能打通直连。主页会显示到每台 tailnet 主机的路径——直连、peer relay 还是
  DERP——以及往返延迟，点一下可以重新测量。

### 让 tailnet 更快

从移动网络连到家里路由器后面的电脑时，Tailscale 常常退回到国外的 DERP 中转，每次往返要几百毫秒。
要么让电脑能被直接访问（路由器开 UPnP 或 NAT-PMP，或者给它的 Tailscale UDP 端口做端口映射），
要么在离你近的地方自建一个 DERP 服务器或 peer relay 并加进 tailnet。App 不需要任何改动。

## 构建

需要 JDK 17 和 Android SDK（platform 36）。

```sh
./gradlew :core:test :app:assembleDebug
```

每次推送到 `master` 和每个 pull request 都会跑
[.github/workflows/ci.yml](.github/workflows/ci.yml)：单元测试、lint、debug 构建、16 KB 对齐检查和 `tailnet/` 的 Go 测试。

APK 在 `app/build/outputs/apk/debug/`；`:app:assembleRelease` 会构建一个用发布密钥签名的版本（见下文「发布」）。只构建
arm64-v8a。`app/libs/tailnet.aar` 不在仓库里，它由 `tailnet/` 这个 Go 模块构建，`tailscale.com` 的版本
由其 `go.mod` 锁定；Gradle 会运行 [tools/build-tailnet.sh](tools/build-tailnet.sh) 来构建它，所以构建需要 Go。`core` 里的集成测试连接 `127.0.0.1:7297` 上的 Rex
（可用 `REX_TEST_HOST` / `REX_TEST_PORT` 修改），没有 Rex 时会跳过。 SSH 测试需要 `REX_SSH_HOST`、`REX_SSH_USER` 指向一台机器，并用 `REX_SSH_KEY` 或 `REX_SSH_PASSWORD` 给出凭据才会运行；`REX_SSH_PORT`、`REX_SSH_HOST_KEY`、`REX_SSH_KEY_PASSPHRASE`、`REX_SSH_SOCKS` 可选。

### 发布

应用从自己的 GitHub release 自更新，而 Android 只允许用和已安装应用同一把密钥签名的更新覆盖安装。所以**无论在哪台电脑构建，每个版本都用同一把密钥签名**（换过密钥之后，从那把密钥派生下来的一把也算，见下文「更换签名密钥」）；用其他密钥签的版本不能覆盖安装，只能先卸载，而卸载会清除应用里的主机和 tailnet 登录。

1. 在未跟踪的 `local.properties`（或 Gradle 属性、环境变量）里告诉 Gradle 密钥在哪，相对路径从项目根目录算：
   ```properties
   REXPOCKET_KEYSTORE=release.keystore
   REXPOCKET_KEYSTORE_PASSWORD=...
   REXPOCKET_KEY_ALIAS=...
   REXPOCKET_KEY_PASSWORD=...
   ```
2. 在 `app/build.gradle.kts` 里提高 `versionCode` 和 `versionName`，以 `build: release <version>` 提交。
3. 推送标签：`git tag v<version> && git push origin v<version>`。`Release` 工作流在 GitHub 上构建并签名 APK，然后发布带 `RexPocket-<version>.apk` 的 GitHub release；release 正文取自发布提交的提交说明。带预发布后缀的版本（`-alpha1`、`-beta2`、`-rc1`）会标为 pre-release：已安装的正式版只接受正式版。不要替换已发布 release 的 APK，修复就发新版本；标签上已经有 release 时工作流会中止，只有手动运行并勾选 `replace` 才能越过。
4. 工作流从仓库 secrets 取密钥，在 Settings → Secrets and variables → Actions 里设置一次：`REXPOCKET_KEYSTORE_BASE64`（密钥库文件的 base64）、`REXPOCKET_KEYSTORE_PASSWORD`、`REXPOCKET_KEY_ALIAS` 和 `REXPOCKET_KEY_PASSWORD`，再加一个 `REXPOCKET_CERT_SHA256` 变量存放证书的 SHA-256。标签与 `versionName` 不一致会中止；Android 9 及以上校验的证书不是该摘要（同一把，或换过密钥后从它开始那条谱系的末尾），也不会发布。所以不可能用一把无法覆盖安装的密钥发版。在自己电脑上构建发布版仍按第 1 步。

### 更换签名密钥

已发布的版本用的是调试身份的证书（`CN=Android Debug`），这正是 Play Protect 警告的来源。借助 APK Signature Scheme v3 的签名谱系（signing lineage），新密钥可以接手，而不需要任何人重新安装：`minSdk` 是 28，所有设备都只校验 v3 方案，由新密钥签名，v3 里的谱系证明它来自旧密钥，已安装的应用读到它就能更新。

1. 生成新密钥并妥善保存：
   ```sh
   keytool -genkeypair -keystore release-new.keystore -alias rexpocket -keyalg RSA -keysize 4096 \
     -validity 10000 -dname "CN=RexPocket, O=RexPocket, C=JP"
   ```
2. 记录从已发布版本所用密钥到新密钥的谱系：
   ```sh
   apksigner rotate --out lineage.bin \
     --old-signer --ks release.keystore --ks-key-alias ... \
     --new-signer --ks release-new.keystore --ks-key-alias ...
   ```
3. 在 Settings → Secrets and variables → Actions 里：把 `REXPOCKET_KEYSTORE_BASE64`、`REXPOCKET_KEYSTORE_PASSWORD`、`REXPOCKET_KEY_ALIAS` 和 `REXPOCKET_KEY_PASSWORD` 换成新密钥的；把谱系放进 `REXPOCKET_SIGNING_LINEAGE_BASE64`（`base64 < lineage.bin`）；再加一个 `REXPOCKET_ROTATED_CERT_SHA256` 变量存放新证书的 SHA-256（`keytool -list -v` 会打印）。`REXPOCKET_CERT_SHA256` 保持为旧证书不变：换过之后它是谱系的起点。
4. 照常发布。工作流用新密钥加谱系签 v3 方案；谱系的起点不是 `REXPOCKET_CERT_SHA256`、终点不是 `REXPOCKET_ROTATED_CERT_SHA256`，或 Android 9 及以上校验的不是新证书时，拒绝发布。[tools/check-signing-lineage.sh](tools/check-signing-lineage.sh) 会用一次性密钥把整条链路跑一遍，不用发版。

此后每个版本都要带着谱系。去掉它的话，收下这一版的设备用新密钥、没收下的用旧密钥，之后没有任何 APK 能同时装上两者；只要 `REXPOCKET_ROTATED_CERT_SHA256` 还在，工作流就会拒绝这样的发布，所以这个变量也要留着。也不要通过工作流的 `replace` 把这次轮换塞进已经发布的 release：同一个标签会发出两种不同的签名。

Android 9 及以上只校验 v3 方案，所以签名不需要旧密钥库，CI 也不留它：工作流用新密钥加谱系签名，v1/v2 关掉（`apksigner` 本来也只允许用谱系里最旧的那把签它们）。下一次轮换是用当前活跃密钥配合 `--in lineage.bin` 延续谱系，旧密钥库不再用于 CI 签名，仅建议离线归档备份。

在自己电脑上构建的发布版（上面的第 1 步，`./gradlew :app:assembleRelease`）只用 `REXPOCKET_KEYSTORE` 签名，所以从这个版本起要发布的是工作流签的那个；需要手动签时，用同样的 `apksigner sign` 命令。

## 致谢

- [Rex](https://rex.app)，由 [Superlogical](https://superlogical.com) 开发——多路复用器本身、它的 API
  和会话模型。
- [Ghostty](https://ghostty.org)，由 Mitchell Hashimoto 及贡献者开发，MIT——终端模拟器：App 构建的是它
  官方的 libghostty-vt，许可证见 `app/src/main/assets/licenses/Ghostty-MIT.txt`。
- [Tailscale](https://github.com/tailscale/tailscale)，Tailscale Inc. 及贡献者，BSD-3-Clause——App 内的
  Tailscale 节点就是它的 tsnet 库。
- [JSch](https://github.com/mwiede/jsch)，JCraft, Inc. 及贡献者，Revised BSD——SSH 客户端。
  [eddsa](https://github.com/str4d/ed25519-java)，Str4d 及贡献者，CC0——Android 自带的安全提供者
  没有给 JSch 的 Ed25519 实现。
- [Material Symbols](https://github.com/google/material-design-icons)（Rounded），Google，Apache
  License 2.0——界面图标。程序图标是 App 自己画的，不是各产品的 logo。
