<p align="center">
  <a href="README.md">English</a> · <a href="README.zh-CN.md">简体中文</a> · <b>繁體中文</b>
</p>

# RexPocket

終端機多工器 [Rex](https://rex.app) 的 Android 用戶端。它會把你自己的 Rex 伺服器上的所有工作階段一路列到
分頁，點開任何窗格就是全螢幕終端機，可以直接輸入。它只跟你的 Rex 通訊，不經過任何第三方——可以走區域網路，
也可以透過 App 內建的 Tailscale 節點走你的 tailnet，或走電腦自己的 SSH 服務。

| 主頁 | 終端機 | 夜間終端機 |
| --- | --- | --- |
| ![主頁](docs/screenshots/home-zh.png) | ![終端機](docs/screenshots/terminal-zh.png) | ![夜間終端機](docs/screenshots/terminal-dark-zh.png) |

在平板或桌面視窗裡，清單常駐在開啟的窗格旁邊——切換工作階段或分頁不必離開正在看的終端機，底部的按鍵列也只是一手可及的寬度。

| 平板：清單與窗格並排 | 平板：設定面板 |
| --- | --- |
| ![平板](docs/screenshots/tablet-panes.png) | ![平板上的設定面板](docs/screenshots/tablet-sheet.png) |

| 設定 | 配色主題 | 分頁 |
| --- | --- | --- |
| ![設定](docs/screenshots/settings-zh.png) | ![配色主題](docs/screenshots/themes-zh.png) | ![分頁](docs/screenshots/tabs-zh.png) |

設定依主題分成一頁頁，清單底下是搜尋框；配色主題是六套終端機調色盤，每一列用它帶來的顏色顯示；
一個工作階段的分頁以預覽卡片組成的格狀開啟。

| 切換窗格：這個窗格在分頁的哪裡 |
| --- |
| ![窗格位置](docs/screenshots/pane-hint-zh.png) |

手機上一次只顯示一個窗格，兩種分割看起來一樣。切換後的一瞬間，角落會按比例畫出這個分頁的版面，
正在看的窗格填色——形狀取自 Rex 隨視窗回報的版面樹，橫跨兩列的窗格就畫成橫跨兩列。

## 功能

- **所有主機、工作階段、分頁都在同一頁。** 每個分頁顯示裡面跑的是什麼——pi、Claude、Codex、編輯器
  還是 shell——配上各自的圖示和程式設定的標題；有程式在執行或在等你時，圖示上會有一個藍點。
- **真正的終端機。** 窗格由 Ghostty 的終端機模擬器繪製，資料來自 Rex 自己的串流：先是整個終端機的快照，
  之後是即時輸出。顏色、回捲歷史、全螢幕程式都和桌面上完全相同。
- **為手機而設計。** 輸入直接進窗格。底部浮動的 dock 裡有鍵盤、Enter 和一排快速鍵：`esc`、`C-c`、按住
  會連發的方向鍵、Tab、對下一個鍵生效的 `ctrl`（Shift / Alt 需在設定中開啟）（快速鍵列和手機鍵盤都適用）、貼上、迴紋針、
  `/` 和複製。設定中可讓 `C-c` 在程式閒置時需長按才傳送，誤觸不會清掉寫到一半的輸入，也可從快速鍵列上拿掉（先按 `ctrl` 再按 `c` 仍可傳送）。`Fn` 會釘選出 Home、End、PgUp、PgDn、Ins、Del、F1-F12 和 `` | ~ ` \ / - _ `` 符號面板，快速鍵列上按住的修飾鍵對它們同樣生效。按住 `ctrl` 可選 `C-c` `C-d` `C-z` `C-r` `C-l` `C-a` `C-e` `C-w` `C-j`。長按 Tab 並滑到 `S-Tab`、`C-Tab`
  或 `C-S-Tab`，送出 Shift+Tab、Ctrl+Tab 或 Ctrl+Shift+Tab。分割畫面一次顯示一個窗格，用下方的切換列在窗格之間切換，切換後窗格角落會短暫顯示這個小圖，告訴你它在分頁裡的哪個位置。**叫出鍵盤不會改變終端機尺寸**——窗格只往上移到讓最底一列內容留在
  鍵盤之上，頂部提示字元不會被頂出螢幕，裡面的程式也不會因為鍵盤進出而重繪；**接上實體鍵盤時 dock 會收起**，因為那些鍵它本來
  就有，貼上與傳檔案仍在選單裡。
- **連結。** 長按程式輸出的連結（包括程式設定的超連結），可以開啟、複製或分享。
- **檔案和圖片。** 從手機選擇任意檔案，傳送到正在看的窗格。Rex 會把檔案存在電腦上，並自己輸入它的路徑，
  所以截圖可以直接送進 Agent 的提示詞。
- **配色主題。** 八套終端機調色盤——跟隨外觀、Merino 淺色、Slate 深色、純黑（AMOLED）、Solarized 淺色、Tokyo Night、Catppuccin Mocha、Alabaster Bright（適合電子紙螢幕）——
  在「設定 → 配色主題」裡選，每一列用它自己的背景和游標顏色顯示；跟隨外觀時窗格跟著 App 一起變。
- **分頁格狀檢視。** 一個工作階段的分頁以卡片格狀開啟：最前面的程式、工作目錄、每個窗格一列（程式與狀態），
  以及這個分頁在等什麼。最後一張卡片新增分頁，長按卡片是這個分頁的操作，長按切換列上的窗格膠囊是那個窗格的操作。
- **背景提醒。** 選用：App 在背景時保持連線，程式在等你核准、回答、登入或出錯時發出通知，點通知直接
  開啟那個窗格。
- **和桌面同時使用。** 手機只佔它正在顯示的那個窗格，並以手機尺寸顯示；桌面停在自己的分頁上。
  **交還** 會把窗格還給桌面，直到你再次 **接管**。
- **不裝 Tailscale 也能上 tailnet。** App 內建一個 Tailscale 節點，用 MagicDNS 名稱或 `100.x` 位址
  就能連到主機，也不必佔用手機唯一的 VPN 位置。
- **透過 SSH 新增主機。** 填 `ssh://host`，再填帳號和密碼（或私鑰），就能透過機器本來就在跑的 SSH 服務
  連到 Rex，不必對外開放 Rex 連接埠。第一次連線會顯示並記住主機金鑰；金鑰變了會停下來，等你確認。
  tailnet 位址仍然走 App 內建的節點。
- **知道自己舊了。** 每天啟動時（以及點設定 › 關於時）向 GitHub releases 查有沒有新版本，有就提示；
  你不點就不下載，安裝前 Android 只會問一次權限。更新通道決定什麼算新版本：**穩定**只收正式版，**嘗鮮**收
  最新發布的建置，alpha 與 beta 也算；沒選過的安裝跟著自己來源的那條通道走。
- **淺色與深色** 預設跟隨手機，也可在「設定 → 外觀」中選擇淺色或深色。介面提供英文、簡體中文與繁體中文。

## 電腦端設定

Rex 要能從手機連到：區域網路、tailnet，或 SSH 都可以。

**區域網路。** 用明文連接埠啟動 Rex：

```sh
rex server start --extra-listen :7297 --allow-anonymous
```

能連上這個連接埠的人就能完全控制這個 Rex，所以只在你信任的網路上開啟它。

**tailnet。** 在電腦上開啟 Rex 內建的 Tailscale，它會用自己的 MagicDNS 名稱透過 HTTPS 提供 Rex，
路由器上什麼都不用開。

**SSH。** 在電腦上裝好 Rex（`rex server install` 就會裝好），讓非互動登入也能執行 `rex`
（App 也會到 `~/.local/bin`、`/usr/local/bin` 和 `/usr/bin` 找）。非互動的 SSH 登入不會讀取互動式 shell 的 PATH。在 macOS 上，Rex App 把伺服器放在 `~/Library/Application Support/com.superlogical.rex/RexServer/` 下，所以要透過 `Versions/Current` 把它連結到上面某個目錄，這樣更新後仍然有效：

```sh
mkdir -p ~/.local/bin
ln -s "$HOME/Library/Application Support/com.superlogical.rex/RexServer/Versions/Current/Rex Server.app/Contents/MacOS/rex" ~/.local/bin/rex
```

在 Windows 上，使用 Rex 的 Windows 安裝程式安裝即可將 `rex` 加入系統 `PATH`；App 會直接執行 `rex __internal dial-stdio`，不依賴 `/bin/sh`。

路由器上什麼都不用開：App 透過機器自己的 SSH 服務連進去。傳輸層的完整設計見
[docs/design/ssh-hosts.md](docs/design/ssh-hosts.md)。

## 使用方式

1. **新增主機。** 清單底下的 **新增主機**，或設定 › 遠端主機，填名稱和位址就好：
   - `192.0.2.10`——明文，7297 連接埠
   - `192.0.2.10:7300`——換個連接埠
   - `my-mac.tail1234.ts.net` 或 `100.x` 位址——透過 Tailscale，443 連接埠，TLS
   - `ssh://192.0.2.10` 或 `ssh://my-mac.tail1234.ts.net`——透過那台機器的 SSH 服務，
     填帳號和密碼（或私鑰）；第一次連線會請你確認主機金鑰

   輸入框下面那行會顯示 App 打算怎麼連。

   **或者掃描電腦上的 QR Code。** 在對話框裡點 **掃描 QR Code 配對** 開啟相機。電腦上的 Rex 會在
   設定 › 伺服器 › 從其他裝置配對（或 `rex server tailscale pair`）裡顯示這個 QR Code，裡面只有電腦的
   tailnet 位址，沒有任何憑證；App 會把它填進位址欄，由你確認後儲存。手機必須使用同一個 Tailscale 網路。
2. **tailnet 主機要先登入 Tailscale。** 設定 › 一般 › Tailscale，給手機一個節點名稱並點 **登入**。App 會開啟一次
   登入頁，之後節點隨 App 啟動。如果 Rex 僅允許同一個 Tailscale 帳號存取，請使用電腦所用的帳號登入。
   也可以填寫自訂控制伺服器位址，例如自架的 Headscale 服務。
3. **開啟分頁。** 在主頁點一個分頁。工作階段旁邊的加號會新增分頁，主機的選單可以新增工作階段。
4. **終端機裡：**
   - 點窗格開始輸入。拖曳可回捲，雙指縮放可改字級，長按可選取；長按連結可以開啟它。
   - 橫滑快速鍵列查看其餘按鍵。設定 → 終端機可開啟 Shift / Alt，預設隱藏。點一次修飾鍵用於下一鍵，快速點兩次鎖定，再點解除。長按 Enter 換行；
     按住 Ctrl 滑選組合鍵，或長按 Tab 滑選 Shift+Tab、Ctrl+Tab、Ctrl+Shift+Tab。
   - 標題左側的分頁按鈕開啟這個工作階段的分頁格狀檢視，工作階段名稱開啟工作階段清單。
   - 左右滑動，或用窗格下方的切換列，在分割畫面的窗格之間切換。
   - 在分頁格狀檢視的選單中可以重新命名或結束工作階段。窗格列上的 `+` 在你正在看的窗格
     右側分割；長按窗格膠囊可以重新命名或關閉那個窗格。
   - 在主頁上長按工作階段，選擇 **重新命名工作階段**。如果工作階段沒有窗格，也可以選擇 **結束工作階段** 並確認。
5. **主頁上，** 眼睛按鈕只保留有程式在執行或在等你的分頁；搜尋可以過濾主機、工作階段和分頁。
6. 在 **設定 › 一般 › 保持連線** 中選擇離開應用程式後保持連線和保留目前窗格的時間，預設 15 分鐘。
   選擇 **已關閉** 可立即釋放窗格。開啟背景提醒後，計時結束時主機仍會保持連線。
7. **背景提醒：** 設定 › 一般 › 背景提醒，並允許通知。監聽期間會有一則靜音通知，點其中的 **停止** 可關閉提醒。
   重新開機後 App 不會自己啟動；Android 的省電策略可能讓提醒延遲。

## 回報問題

App 會把最近幾小時的日誌留在手機上，所以問題發生之後再回報也沒問題。（介面目前提供英文與簡體中文，
下面的按鈕名稱以英文介面為準。）

1. **設定 › 開發者與診斷。** 行尾顯示 `Off` 時，App 只保留最近幾小時的日誌；顯示 `Recording` 表示
   正在錄製。
2. 問題已經發生過，就點 **Share report**，把檔案附到 issue 裡。只有在操作時才出現的問題，點
   **Start recording**，重現一次，再回來點 **Stop and share**。
3. **Review report** 會顯示報告的末尾部分，與送出的一致，送出前可以先讀一遍。
4. **Open an issue** 會把同一份報告複製到剪貼簿並開啟 issue 頁面：貼進去，寫一下當時在做什麼，
   如果分享了檔案就一起附上。

報告裡有 App 版本、手機、你的主機、連線做了什麼，以及 App 自己的日誌——最近幾小時的，加上你錄製的那一段。
位址和主機名會替換成 `<hidden>`；分頁標題、窗格裡印出的內容、你輸入的內容都不會出現。它是純文字，
送出前可以先看一眼。

## 運作方式

- **控制連線。** 一條 WebSocket 連 `/api/control`（`rex.control.v1`）。App 訂閱 Rex 的事件，工作階段的
  分頁、每個程式的狀態、標題和 shell 目前目錄都會在變化時推送過來，完全不做輪詢。請求會並行送出；
  鍵盤輸入另外排一個佇列，按下的鍵會照順序送達程式。
- **窗格。** 第二條 WebSocket 連 `/api/data`（`rex.data.terminal.v1`），先傳終端機的 `GHOSTSNP` 快照，
  再傳輸出。串流中斷後會從最後一個位元組續傳；閒置的窗格不產生流量。
- **窗格歸屬。** 手機只用 `session.own_block` 佔住螢幕上的那個窗格，於是 Rex 以手機的尺寸顯示它。
  在分頁和窗格之間切換只發生在手機上，Rex 的目前分頁仍屬於桌面。桌面搶走正在顯示的窗格時，
  手機會再搶回來，桌面堅持得越久，手機就等得越久。交還的窗格一直屬於桌面，直到你接管。
- **SSH。** 每條 HTTP 或 WebSocket 連線都是一條 SSH exec 通道，裡面執行
  `rex __internal dial-stdio`，把標準輸入輸出接到那台機器上 Rex 自己的 Unix socket（Windows 上為 named pipe）。App 記住第一次
  看到的主機金鑰，之後每次連線都比對；金鑰變了就不再重試，等你確認新的。主機直連，位址在 tailnet 上時
  走內建的 Tailscale 節點。
- **Tailscale。** 節點是官方的 `tailscale.com/tsnet` 程式庫，跑在使用者空間，前面是回環位址上的 SOCKS5
  代理，只有 App 自己的連線會走它。節點的 UDP 綁在手機的 Wi-Fi 或行動網路上，在 VPN 允許 App 繞過時會繞開 Clash
  這類代理 VPN，這樣才打得通直連。主頁會顯示到每台 tailnet 主機的路徑——直連、peer relay 還是
  DERP——以及往返延遲，點一下可以重新測量。

### 讓 tailnet 更快

從行動網路連到家中路由器後面的電腦時，Tailscale 常常退回國外的 DERP 中轉，每次往返要幾百毫秒。
要嘛讓電腦能被直接連到（在路由器開 UPnP 或 NAT-PMP，或給它的 Tailscale UDP 連接埠做連接埠轉送），
要嘛在離你近的地方自建 DERP 伺服器或 peer relay 並加進 tailnet。App 不需要任何改動。

## 建置

需要 JDK 17 和 Android SDK（platform 36）。

```sh
./gradlew :core:test :app:assembleDebug
```

每次推送到 `master` 與每個 pull request 都會執行
[.github/workflows/ci.yml](.github/workflows/ci.yml)：單元測試、lint、debug 建置、16 KB 對齊檢查與 `tailnet/` 的 Go 測試。

APK 在 `app/build/outputs/apk/debug/`；`:app:assembleRelease` 會建置一個以發布金鑰簽署的版本（見下文「發布」）。只建置
arm64-v8a。`app/libs/tailnet.aar` 不在儲存庫裡，它由 `tailnet/` 這個 Go 模組建置，`tailscale.com` 的
版本由其 `go.mod` 鎖定；Gradle 會執行 [tools/build-tailnet.sh](tools/build-tailnet.sh) 來建置它，所以建置需要 Go。`core` 裡的整合測試會連到 `127.0.0.1:7297` 上的 Rex
（可用 `REX_TEST_HOST` / `REX_TEST_PORT` 修改），沒有 Rex 時會略過。 SSH 測試需要 `REX_SSH_HOST`、`REX_SSH_USER` 指向一台機器，並用 `REX_SSH_KEY` 或 `REX_SSH_PASSWORD` 提供憑證才會執行；`REX_SSH_PORT`、`REX_SSH_HOST_KEY`、`REX_SSH_KEY_PASSPHRASE`、`REX_SSH_SOCKS` 可選。

### 發布

應用程式從自己的 GitHub release 自動更新，而 Android 只允許用和已安裝應用程式同一把金鑰簽署的更新覆蓋安裝。所以**無論在哪台電腦建置，每個版本都用同一把金鑰簽署**（換過金鑰之後，從那把金鑰派生下來的一把也算，見下文「更換簽署金鑰」）；用其他金鑰簽的版本不能覆蓋安裝，只能先解除安裝，而解除安裝會清除應用程式裡的主機和 tailnet 登入。

1. 在未追蹤的 `local.properties`（或 Gradle 屬性、環境變數）裡告訴 Gradle 金鑰在哪，相對路徑從專案根目錄算：
   ```properties
   REXPOCKET_KEYSTORE=release.keystore
   REXPOCKET_KEYSTORE_PASSWORD=...
   REXPOCKET_KEY_ALIAS=...
   REXPOCKET_KEY_PASSWORD=...
   ```
2. 在 `app/build.gradle.kts` 裡提高 `versionCode` 和 `versionName`，以 `build: release <version>` 提交。
3. 推送標籤：`git tag v<version> && git push origin v<version>`。`Release` 工作流在 GitHub 上建置並簽署 APK，然後發布帶 `RexPocket-<version>.apk` 的 GitHub release；release 內容取自發布提交的提交說明。帶預發布後綴的版本（`-alpha1`、`-beta2`、`-rc1`）會標為 pre-release：已安裝的正式版只接受正式版。不要取代已發布 release 的 APK，修正就發新版本；標籤上已經有 release 時工作流會中止，只有手動執行並勾選 `replace` 才能越過。
4. 工作流從儲存庫 secrets 取得金鑰，在 Settings → Secrets and variables → Actions 裡設定一次：`REXPOCKET_KEYSTORE_BASE64`（金鑰庫檔案的 base64）、`REXPOCKET_KEYSTORE_PASSWORD`、`REXPOCKET_KEY_ALIAS` 與 `REXPOCKET_KEY_PASSWORD`，再加一個 `REXPOCKET_CERT_SHA256` 變數存放憑證的 SHA-256。標籤與 `versionName` 不一致會中止；Android 9 以上驗證的憑證不是該摘要（同一把，或換過金鑰後從它開始那條譜系的末端），也不會發布。所以不可能用一把無法覆蓋安裝的金鑰發版。在自己電腦上建置發布版仍按第 1 步。

### 更換簽署金鑰

已發布的版本用的是除錯身分的憑證（`CN=Android Debug`），這正是 Play Protect 警告的來源。藉由 APK Signature Scheme v3 的簽署譜系（signing lineage），新金鑰可以接手，而不需要任何人重新安裝：`minSdk` 是 28，所有裝置都只驗證 v3 方案，由新金鑰簽署，v3 裡的譜系證明它來自舊金鑰，已安裝的應用程式讀到它就能更新。

1. 產生新金鑰並妥善保存：
   ```sh
   keytool -genkeypair -keystore release-new.keystore -alias rexpocket -keyalg RSA -keysize 4096 \
     -validity 10000 -dname "CN=RexPocket, O=RexPocket, C=JP"
   ```
2. 記錄從已發布版本所用金鑰到新金鑰的譜系：
   ```sh
   apksigner rotate --out lineage.bin \
     --old-signer --ks release.keystore --ks-key-alias ... \
     --new-signer --ks release-new.keystore --ks-key-alias ...
   ```
3. 在 Settings → Secrets and variables → Actions 裡：把 `REXPOCKET_KEYSTORE_BASE64`、`REXPOCKET_KEYSTORE_PASSWORD`、`REXPOCKET_KEY_ALIAS` 與 `REXPOCKET_KEY_PASSWORD` 換成新金鑰的；把譜系放進 `REXPOCKET_SIGNING_LINEAGE_BASE64`（`base64 < lineage.bin`）；再加一個 `REXPOCKET_ROTATED_CERT_SHA256` 變數存放新憑證的 SHA-256（`keytool -list -v` 會印出）。`REXPOCKET_CERT_SHA256` 保持為舊憑證不變：換過之後它是譜系的起點。
4. 照常發布。工作流用新金鑰加譜系簽 v3 方案；譜系的起點不是 `REXPOCKET_CERT_SHA256`、終點不是 `REXPOCKET_ROTATED_CERT_SHA256`，或 Android 9 以上驗證的不是新憑證時，拒絕發布。[tools/check-signing-lineage.sh](tools/check-signing-lineage.sh) 會用一次性金鑰把整條鏈路跑一遍，不用發版。

此後每個版本都要帶著譜系。去掉它的話，收下這一版的裝置用新金鑰、沒收下的用舊金鑰，之後沒有任何 APK 能同時裝上兩者；只要 `REXPOCKET_ROTATED_CERT_SHA256` 還在，工作流就會拒絕這樣的發布，所以這個變數也要留著。也不要透過工作流的 `replace` 把這次輪換塞進已經發布的 release：同一個標籤會發出兩種不同的簽章。

Android 9 以上只驗證 v3 方案，所以簽署不需要舊金鑰庫，CI 也不留它：工作流用新金鑰加譜系簽署，v1/v2 關掉（`apksigner` 本來也只允許用譜系裡最舊的那把簽它們）。下一次輪換是用目前活躍金鑰配合 `--in lineage.bin` 延續譜系，舊金鑰庫不再用於 CI 簽署，僅建議離線歸檔備份。

在自己電腦上建置的發布版（上面的第 1 步，`./gradlew :app:assembleRelease`）只用 `REXPOCKET_KEYSTORE` 簽署，所以從這個版本起要發布的是工作流簽的那個；需要手動簽時，用同樣的 `apksigner sign` 命令。

## 致謝

- [Rex](https://rex.app)，由 [Superlogical](https://superlogical.com) 開發——多工器本身、它的 API
  和工作階段模型。
- [Ghostty](https://ghostty.org)，由 Mitchell Hashimoto 及貢獻者開發，MIT——終端機模擬器：App 建置的是它
  官方的 libghostty-vt，授權見 `app/src/main/assets/licenses/Ghostty-MIT.txt`。
- [Tailscale](https://github.com/tailscale/tailscale)，Tailscale Inc. 及貢獻者，BSD-3-Clause——App 內的
  Tailscale 節點就是它的 tsnet 程式庫。
- [JSch](https://github.com/mwiede/jsch)，JCraft, Inc. 與貢獻者，Revised BSD——SSH 客戶端。
  [eddsa](https://github.com/str4d/ed25519-java)，Str4d 與貢獻者，CC0——Android 自帶的安全提供者
  沒有給 JSch 的 Ed25519 實作。
- [Material Symbols](https://github.com/google/material-design-icons)（Rounded），Google，Apache
  License 2.0——介面圖示。程式圖示是 App 自己畫的，不是各產品的標誌。
