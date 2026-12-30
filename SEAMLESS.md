# Seamless Server Transfers(無縫換伺服器)

本 fork 讓玩家在**同一份世界的分流後端**之間切換時,**看不到「正在載入地形」畫面**:
不回伺服器列表、不重連、不進 config 階段、視角直接維持。

## 原理

1. proxy 代替客戶端回答目標伺服器的 **config 階段**(客戶端全程留在 PLAY,繼續在來源伺服器遊玩)。
2. 緩衝目標伺服器的初始封包。
3. 換手(commit)時:清掉來源伺服器的實體(避免殘留)、tab / boss bar / title,
   再把緩衝的封包一次送給客戶端。**不送 JoinGame / Respawn**,所以客戶端保留現有的世界畫面。
4. 目標伺服器的「開始等待區塊」事件(game event 13)在**同世界切換**時被攔下——
   ≤1.21.1 的客戶端收到它會無條件開啟「正在載入地形」(哪怕世界早已載入,
   造成間歇性的一幀閃屏;新版客戶端已修掉這行為)。攔截涵蓋緩衝期與 commit 後
   10 秒的 live 窗口。
5. **真實世界切換自動讓路**:若 join 過程中後端送出 Respawn(例如同步插件把玩家
   跨世界傳送),代表客戶端必須真實重載——此時事件照常放行、不做任何攔截,
   客戶端走正常載入流程。Respawn 以封包 id 偵測(Velocity 將其註冊為 encode-only,
   後端送來的一律是未解碼封包)。
6. commit 後 proxy 代客戶端向目標伺服器送出 **Player Loaded**(1.21.4+):客戶端沒有真的
   重載世界,不會自己送這個封包;不補的話伺服器會凍結玩家移動直到約 3 秒的逾時。
   若 join 過程有真實 Respawn 則不代送,由客戶端重載後自行回報。
7. **玩家 entity id 對調**:客戶端沒收到 JoinGame,會一直沿用第一台伺服器給的 id。
   之後 proxy 在「後端給玩家的 id」與「客戶端認得的 id」之間雙向對調
   (`SeamlessEntityIdRemapper`):OP 權限等級、擊退、屬性、藥水效果、死亡畫面、騎乘、
   跟著玩家播放的音效等都正確作用在玩家身上;若後端剛好有實體用到客戶端的 id,
   也會被移開,不會把玩家本人換掉。
8. **聊天已讀確認橋接**:客戶端的「已讀訊息」視窗還停在來源伺服器,目標伺服器卻是空的,
   原樣轉發會被判定聊天驗證失敗而踢出。橋接後 proxy 對目標只確認「目標自己送過的簽名訊息」
   (`ChatQueue.ChatState`)。
9. **遊戲模式**:客戶端的旁觀者穿牆與 F3+N 看的是「自己在 tab 清單的那一筆」,而且只認最初
   拿到的那筆。所以清 tab 時保留玩家自己,讓目標的資料更新進去;另外補送目標的遊戲模式
   (game event 3),因為它原本寫在沒送出的 JoinGame 裡。
10. **定位條(1.21.6+)**:經驗條上其他玩家的定位點跟著連線走、不跟世界走,只有收到移除封包
    才會消失。proxy 記住來源伺服器加過哪些(`SeamlessWaypoints`),換手時逐一移除。
11. **來源留在客戶端的其他東西**(`SeamlessLeftovers`):計分板 objective(目標若建立同名的,
    客戶端會直接斷線)、開著的箱子 / 選單、對話框、旁觀視角的鏡頭、聊天補完。換手時逐一收掉。
    Team 不動:重複建立無害,而且 proxy 端的計分板外掛自己管理。
12. **玩家自己的狀態**:伺服器只在「有變動」時才把玩家自己的 entity data 送給他本人,所以來源
    設過、目標沒設的(著火、發光、床、吸收愛心、身上的箭、鞘翅滑翔)會永遠留著。換手時先送
    一份「新玩家」的預設值,目標的實際值隨後覆蓋。沒送出的 JoinGame 裡還帶了幾個遊戲規則
    (立即重生、限制合成、簡化除錯資訊),另外用一般封包補送。
13. **告訴目標玩家正在做什麼**(`SeamlessInput`):客戶端只在「改變時」回報衝刺與按鍵,而且
    換手後沿用同一個玩家物件,不會再講一次——目標會把衝刺中的玩家當成走路,回送走路速度。
    換手後(在 Player Loaded 之後)由 proxy 代送一次,一秒後再送一次(資料同步外掛可能還鎖著
    玩家、丟掉他送的封包)。**鞘翅滑翔不代送**:目標此刻手上是舊的玩家檔,幾乎都會拒絕,
    所以改成換手時收起鞘翅(和原生切換一樣),玩家再按一次跳躍即可。
14. **實體封包裡的別人 id**:釣竿浮標與煙火的主人(Add Entity)、煙火附著的對象(鞘翅加速靠它)、
    浮標勾到的對象、守衛者瞄準的對象(Set Entity Data)。這些不在封包開頭,要先從 Add Entity
    記住實體類型,才看得懂它的 entity data。實體類型 id 與序列化器 id 幾乎每版都變,
    手工維護在 `SeamlessPacketIds` 的 `entities(...)`。
15. **目標把玩家放在另一個世界**:proxy 記住客戶端現在載入的世界(最後一個 JoinGame / Respawn)。
    換手當下若目標的 JoinGame 是另一個世界(各分流沒同步位置、或外掛在 join 前就決定落點):
    - 預設(`reload-on-world-change = false`)照樣不送 Respawn,畫面上什麼都不出現。客戶端仍以為
      自己在原本的世界,天空、霧等外觀沿用原本的,直到伺服器把玩家送到別的世界才更新。
    - 兩個世界的最低高度、總高度或天空光不同時,客戶端的世界裝不下新地形(會直接斷線),
      這時一定補送原生切換會送的 Respawn:客戶端重建世界、顯示載入畫面。各 dimension type 的
      這三項由 `RegistryFingerprint` 從同步的 registry 讀出;讀不到就當作不同。
    - `reload-on-world-change = true` 時,只要世界不同就補送 Respawn,外觀一定正確。
    玩家在來源已死亡(死亡畫面)時一律補送 Respawn。
    同名世界但 dimension type 不同則改走原生切換。
16. **join 時送的東西照常經過 proxy**:目標在加入當下送的材質包要求、plugin message、cookie、
    transfer,不直接丟給客戶端,而是在換手後交給正常的處理流程(事件、已套用材質包的紀錄、
    BungeeCord 頻道)。plugin 頻道在目標的 JoinGame 到達時就先登記,不等到換手。
17. **天氣歸零**:換手前送雨量 / 雷電等級 0,目標若在下雨會在 join 時重送自己的天氣。

## 前提條件(缺一不可)

1. 同一組(group)內的伺服器**共用同一份世界模板**(維度、世界名稱一致)。
2. **玩家資料同步,且包含精確座標**(例如 Paper 的 playerdata 同步插件)。
   這是無縫的核心——**位置只要有落差,客戶端就得真的載入新地形,畫面就無法消除**。
3. 客戶端為 vanilla **1.20.2+**(不符合的玩家自動走原生切換,不會壞)。
4. Velocity modern forwarding 照常設定。
5. 後端 **`enforce-secure-profile=false`**。客戶端只在收到 JoinGame 後才會把聊天 session
   送給伺服器,熱切換不送 JoinGame,所以強制簽名聊天的伺服器無法在熱切換後聊天。
   偵測到這種伺服器(1.20.5+ 從 JoinGame 得知)時,proxy 會自動改用原生切換重連,
   log 會出現警告,直到 proxy 重啟前都不再對它走無縫。

6. 玩家資料同步外掛要能容忍「**目標的 join 比來源的 quit 早**」。熱切換時客戶端還在來源
   遊玩,目標就已經完成登入,來源要到換手才斷線。HuskSync 請用 **LOCKSTEP**(DELAY 不安全):
   目標會等來源存檔完才套用資料,所以換手後約半秒內背包 / 血量可能先顯示舊的、操作被鎖住,
   屬正常現象。其他「join 讀、quit 存」的外掛也要照這個規則檢查。

## 設定(velocity.toml)

```toml
[seamless-transfers]
enabled = true
server-groups = [ ["TW-0", "TW-1", "TW-2"] ]   # 填 [servers] 裡的名稱;只有同組互切才無縫
verbose = false                                 # 需要調參 / 觀察時間軸時設 true
```

就這樣——**不需要設定任何封包 id**。需要的封包 id 會依每條連線的協定版本自動選擇
(內建對照表,涵蓋 1.20.2 ~ 26.4.1;表裡沒有的版本自動走原生切換)。

換手時機:原版伺服器在送完第一批區塊(Chunk Batch Finished)時換手;Paper / Purpur
在 join 時不送這個標記,改由區塊大小啟發式判斷(收到 `commit-chunk-packets` 個大封包,
或大封包停了 `commit-grace-ms`)。進階選項(通常不用動):`commit-chunk-packets = 25`、
`chunk-packet-min-bytes = 4096`、`commit-grace-ms = 150`、`commit-timeout-ms = 2000`、
`prepare-timeout-ms = 5000`。

## 支援新的 Minecraft 版本

封包 id 表由 `scripts/seamless-packet-ids.py` 從 ViaVersion 的封包 enum 產生(用法寫在
腳本開頭)。上游加入新版本後:把版本加進腳本的 `VERSIONS`、重新產生並貼進
`SeamlessPacketIds.java` 的 GENERATED 區塊。`SeamlessPacketIdsTest` 會在表缺少任何
Velocity 支援的版本時讓建置失敗,不會悄悄退化。Respawn 的 id 直接向 Velocity 的
`StateRegistry` 查詢,不需要維護。

## 建置與安裝

```bash
./gradlew build
# 產物:proxy/build/libs/velocity-proxy-*-all.jar(要用 -all 那顆)
```

取代原本的 Velocity jar 即可;`enabled = false`(預設)時行為與官方版完全相同。

## verbose log 範例

```
Seamless transfer for <player> -> TW-1 committed (grace): prepare=26ms,
buffer=196ms, commit=36ms, bufferedTargetPackets=184, chunkSizedPackets=3,
suppressedLoadScreenEvents=1, worldChange=false, droppedSourcePackets=0
```

## 安全設計(fallback)

寧可有畫面、絕不斷線:

| 情況 | 行為 |
|---|---|
| 不在同一 group / 版本不符 / 客戶端 <1.20.2 / 版本不在對照表 | 直接走原生切換 |
| 目標強制簽名聊天(`enforce-secure-profile=true`) | 自動以原生切換重連目標 |
| B 要求未安裝的資源包 / cookie / code of conduct | 透明降級成原生 config 切換 |
| B 斷線 / 逾時 / kick | 中止,玩家原地留在 A |
| A 在切換中要求 reconfiguration | 中止 seamless,跟隨 A |
| 協定版本不在實體 id 對照表 | 實體清理停用(不 crash,殘留實體由 B 覆蓋) |

## 相容性

- **third-party 封包外掛**(如 velocity-scoreboard-api + TAB):緩衝期間目標封包只當資料收集、
  不執行任何封包的 `handle()`,所以外掛的封包 hook 不會在換手途中誤觸(避免反射假設
  `BackendPlaySessionHandler` 而 crash)。
- **跨版本(ViaVersion)**:後端維持單一版本、在 Velocity 裝 ViaVersion/ViaBackwards 即可。
  封包 id 只跟後端版本綁定,不受客戶端版本影響。

## 已知限制

- **後端 join 時的跨世界傳送無法隱藏**:若後端讓玩家先出生在預設世界、再由插件傳送到
  目標世界(log 會出現 `live Respawn ... genuine world change`),客戶端必須真實重載,
  ≤1.21.1 會短暫看到「正在載入地形」(新版客戶端不顯示)。**根治方法在伺服器端**:
  讓後端直接出生在正確世界(`level-name` 設為目標世界,或讓同步插件在 spawn 前套用
  位置),Respawn 消失後即為零畫面。
- **entity id 對調只涵蓋常用封包**:玩家本人相關的封包都已涵蓋(含動畫 / 揮手)。
  方塊破壞進度、凋零的目標、青蛙舌頭等冷門封包裡的 id 不對調,只在 id 剛好相撞時影響外觀。
- **來源伺服器的藥水效果**:目標伺服器只會補送它自己有的效果;來源給、目標沒有的效果會
  一直留在客戶端(客戶端自己不會讓效果過期),直到重生或重連。玩家資料有同步效果時兩邊
  一致,不會發生。
- **Scoreboard team 殘留**:objective 會清,team 不清(見上面第 11 點)。proxy 端外掛若用
  proxy 的封包類別自己送 objective,後端同名的那一個不會被記到。
- **床上被換手**:客戶端會起床(睡眠位置被重設),但目標不知道玩家睡過。
- **換手時正在滑翔**:鞘翅會收起,要再按一次跳躍(見第 13 點)。
- **來源正在播放的長音效**(唱片機、外掛音樂)不會被切斷。
- **來源最後一刻的傳送確認**:若來源在換手前一瞬間傳送過玩家,客戶端的確認可能送到目標;
  編號剛好相同時目標會踢人。極少見,尚未處理。
- **commit 時機用封包大小判斷**(見下方設定):目標若在送出任何區塊前就先送了大封包
  (配方、成就),可能在區塊到齊前換手;位置相同時看不出來。
- **位置必須逐幀一致**:見前提條件 2。這是整個技術的硬性邊界。

## 改動檔案

| 檔案 | 內容 |
|---|---|
| `connection/backend/SeamlessSwitchController.java` | 狀態機、緩衝、commit 觸發、abort |
| `connection/backend/SeamlessConfigSessionHandler.java` | 代答 config + 透明降級 |
| `connection/backend/SeamlessTransitionSessionHandler.java` | 緩衝目標 play 封包 |
| `connection/backend/SeamlessPacketIds.java` | 依協定版本查表選封包 id(產生的表) |
| `connection/backend/SeamlessEntityIdRemapper.java` | 玩家 entity id 雙向對調 |
| `connection/backend/SeamlessWaypoints.java` | 記錄並清除來源伺服器的定位點 |
| `connection/backend/SeamlessLeftovers.java` | 來源留在客戶端的 objective、選單、鏡頭等,以及「新玩家」預設值 |
| `connection/backend/SeamlessInput.java` | 衝刺 / 按鍵狀態的記錄與代送 |
| `connection/backend/SeamlessWorld.java` | 客戶端目前載入的世界，以及換到另一個世界時要不要重新載入（`reload-on-world-change`） |
| `protocol/packet/chat/ChatQueue.java` | 聊天已讀確認橋接 |
| `scripts/seamless-packet-ids.py` | 從 ViaVersion 產生封包 id 表 |
| `connection/client/ClientPlaySessionHandler.java` | `doSeamlessSwitch()`(清理 + 快照 flush) |
| `connection/MinecraftConnection.java` + `MinecraftSessionHandler.java` | 緩衝期間的封包攔截點 |
| `connection/backend/BackendPlaySessionHandler.java` | join 窗口過濾、reconfig 防護 |
| `connection/backend/VelocityServerConnection.java` | 實體追蹤、id 對調、簽名聊天計數 |
| `config/VelocityConfiguration.java` + `default-velocity.toml` | `[seamless-transfers]` 設定 |
