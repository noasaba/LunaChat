# 翻訳デバッグ監査・残課題（2026-10-06）

## 対象と証拠の範囲

- 対象: `c/velocity-translation-migration`、監査基準コミット `30b6322`、LunaChat `4.0.37-SNAPSHOT`、wire `17`。
- Paper / Velocity / core / API の実装と既存テストを、担当を分けて静的監査した。ここに記載する課題の修正は、この文書作成では実施していない。
- 前回の検証記録: Maven テスト312件、失敗0、エラー0、skip1、package成功。本監査で実機の翻訳成功を再確認したわけではない。
- Gemini実サービス、LunaBridgeを含む実機往復、MySQL/MariaDB障害試験は未検証。画像の過去の `API_KEY_INVALID` は当時の診断であり、現在のキーの状態を断定しない。
- **コード確認**は分岐・構造を確認した意味。**実機未再現**は、その発生頻度や現在の本番症状との一致を確定していない意味。
- 旧監査の完了項目は [production-audit-tasks-2026-10-05.md](production-audit-tasks-2026-10-05.md) を参照。旧文書のwire・構成と現構成を混同しない。

## 優先順位

P1は配信・設定取得・費用制御に影響するため先行調査、P2は診断・互換性・回帰試験の強化。原文フォールバックを一律に「翻訳バグ」と数えない。

| ID | 優先度 | 修正・確認対象 | 判定 |
| --- | --- | --- | --- |
| TR-01 | P1 | 同期前の設定GETがPaperで送信されない | コード確認、前回修正の取りこぼし |
| TR-02 | P1 | PaperとVelocityの未指定locale判定が分裂 | 分岐確認、競合発生は実機未再現 |
| TR-03 | P1 | 外部翻訳待機が通常のサーバー間配信も阻害 | 待機構造確認、負荷時実測が必要 |
| TR-04 | P1 | 非同期表示時のignore等の再評価不足 | 再確認範囲確認、適用時点の仕様決定が必要 |
| TR-05 | P1 | DB一時障害後の短文翻訳停止・遅いDB | 障害分岐確認、復旧試験が必要 |
| TR-06 | P2 | 原文になる理由をCLOSEDに集約、Paper側skip不可視 | 診断不足をコード確認 |
| TR-07 | P2 | `!言語`の対応範囲と許可言語設定の不一致 | パーサー契約確認 |
| TR-08 | P2 | Discord自動判定の適用範囲が狭い | 意図的な保守的判定、説明・試験不足 |
| TR-09 | P2 | reload中の既存要求・メトリクス・制限の扱い | 世代切替の回帰試験が必要 |
| TR-10 | P1 | 修正済み経路の実配送E2E不足 | テスト範囲の不足を確認 |
| TR-11 | P1 | 同一STATEのheartbeatでもPaper readiness低下 | コード確認、周期的CLOSEDの有力候補 |
| TR-12 | P2 | join内インライン発言が言語prefix未解析 | コード確認 |
| TR-13 | P2 | 有限TTLでも未再参照DB行が残り続ける | 保存構造確認、容量運用の課題 |
| TR-14 | P2 | 非空だが不適切な訳文を成功扱いする余地 | 品質リスク、誤訳の実機再現なし |
| TR-15 | P2 | Paper ACKと非同期表示完了の間の消失窓 | 配信契約の確認・障害試験が必要 |
| TR-16 | P1 | source未指定の外部投稿が自動判定RPCに届かない | 入口条件の欠陥をコード確認 |

## TR-01: 同期前のlocale / 翻訳設定GETがPaperで止まる

証拠: [PaperNetworkEdge](../src/main/java/com/github/ucchyocean/lc3/integration/PaperNetworkEdge.java) の `requestPlayerPreferences`（329付近）、`pumpPreferenceLoads`（405付近）、`isReady`（801付近）。GETも `isReady()` を必要とし、そこには `catalogSynchronized` が含まれる。300tickの待機後はTIMEOUTになる。

前回VelocityのGET受理側からカタログ同期条件を除去したが、Paper側が要求を送信しない状況は残る。ネットワーク用 [PlayerTranslationPreferences](../src/main/java/com/github/ucchyocean/lc3/integration/PlayerTranslationPreferences.java) は未読込時に翻訳OFF側へ倒れるため、設定ロード失敗が無翻訳にもつながる。設定が消えたと断定してはいけない。

- [ ] 認証済みセッション・leaseが有効な状態と、チャット用カタログ同期済み状態を区別し、GETを安全に前者で実行できるか設計する。SETの安全条件は緩めない。
- [ ] 未読込 / 読込中 / TIMEOUT / 読込済みを管理者と本人に区別して表示する。
- [ ] cold join、カタログ不一致、同期復旧、再接続、reloadで「GET送信→状態適用→翻訳復旧」まで試験する。キャリアなしなら原文・明確な理由とする。

## TR-02: クライアントlocaleの二重判定

証拠: [PaperTranslationDispatcher](../src/main/java/com/github/ucchyocean/lc3/integration/PaperTranslationDispatcher.java) の `dispatch` / `dispatchNormal`（613 / 652付近）はPaperの `recipient.getLocale()` と設定キャッシュから翻訳要否を決める。[VelocityNetworkAuthority](../lunachat-velocity/src/main/java/com/github/ucchyocean/lunachat/velocity/VelocityNetworkAuthority.java) の `handleTranslationRequest`（496付近）はVelocityの `getEffectiveLocale()` と永続設定から再判定する。

Paperが同言語と判断するとRPC自体が出ない。RPCが出てもVelocityの選択言語とtargetが違えばCLOSEDとなる。入場直後のclient settings、転送、設定push待ち、言語タグの正規化差が影響する可能性がある。「この構成でlocaleを取得できるAPIがある」と「この要求で正しいlocaleが使われた」は別。

- [ ] 発言・受信言語の権威と正規化、未取得時の扱いを統一する。指定localeが両方に効く契約は維持する。
- [ ] クライアントlocale / 指定locale / 実効locale / 観測元 / 設定世代を安全な診断に出す。
- [ ] `ja_jp` / `en_us`、locale指定 / reset、ログイン直後、別Paperへ転送、設定変更中の翻訳を往復試験する。

## TR-03: 外部翻訳によるサーバー間配信の先頭詰まり

証拠: [PaperIntegrationService](../src/main/java/com/github/ucchyocean/lc3/integration/PaperIntegrationService.java) の `publishLocalMessage`（251付近）は外部翻訳完了後に `OrderedMessagePublisher` の予約を完了する。`deliverOutboundMessage`（283付近）の `networkEdge.offer` はその後。[OrderedMessagePublisher](../src/main/java/com/github/ucchyocean/lc3/integration/OrderedMessagePublisher.java) はPaper単位の順序を保つ。

待機上限は **メッセージ残存有効期限と35秒の小さい方**。これは旧5秒による翻訳取りこぼしを防ぐ変更だが、遅いDiscord向け翻訳が後続の通常・同言語・別チャンネル投稿まで止め得る。ローカル表示との差が開く。満杯時の原文即時配信は、待機中の投稿を追い越す可能性もある。

- [ ] 通常サーバー間配信と外部翻訳待ちの分離、または順序保証単位の限定を設計する。翻訳前後の二重投稿は避ける。
- [ ] provider設定timeoutに応じた待機と、原文配送の遅延予算を定義する。
- [ ] Aの翻訳を10.7秒 / 30秒遅延させ、B同言語、C別チャンネル、キュー飽和時の遅延・順序・期限切れを測る。

## TR-04: 待機中のignore・受信権限変更

証拠: [BukkitChannel](../src/main/java/com/github/ucchyocean/lc3/channel/BukkitChannel.java) は先にrecipient / ignoreを判定する。Dispatcherの非同期完了時 `sendIfConnected`（867付近）は接続中の同じPlayerであることを確認するが、投稿者へのignore・チャンネル退室等は再確認しない。Velocityの完了時再検査も翻訳設定・接続先中心。

翻訳待ちの間にignoreを追加した場合など、予約済み投稿が後から表示される余地がある。受理時点の権限で表示する仕様なら必ずしも欠陥ではないが、強制ignoreの期待とは衝突し得る。

- [ ] ignore / 強制ignore / チャンネル退室 / 非表示について、適用時点を仕様化する。
- [ ] 必要なら配信時に受信ポリシーを再評価できる文脈を保持する。
- [ ] 遅延provider中にignore・強制ignore・退室を行い、原文と訳文の両方が抑止されるか確認する。

## TR-05: DB障害・遅延が翻訳に与える影響

証拠: [TranslationService](../lunachat-core/src/main/java/com/github/ucchyocean/lunachat/core/translation/TranslationService.java) の `translateOnWorker`（212–290付近）。必須キャッシュの読込例外で `cacheUnavailable=true` が保持され、以後cache対象短文はproviderへ進まず `FALLBACK_CACHE_UNAVAILABLE`。成功結果の保存例外でもこのフラグが立つ。保存が詰まれば有効なprovider結果があっても独立deadlineが原文TIMEOUTを確定できる。

API無駄遣いを防ぐfail-closed自体は意図的。問題は一時DB障害後の自動回復がなく、短文と非cache対象長文で挙動が異なる点。DB保存前にprovider成功として扱うのでprovider指標だけでは見抜けない。

- [ ] 復旧probe / backoff / 管理者の明示的再試行など回復契約を設け、無制限APIフォールバックは避ける。
- [ ] DB健全性とprovider健全性、読込 / 保存失敗を分離表示する。
- [ ] SQLite lock、DB切断→復旧、pool枯渇、遅延get / put、TTL / 永久保存、長短文差を試験する。

## TR-06: 原文になった原因を特定しづらい

証拠: Paperの `requestTranslation` は同期・キャリア・送信失敗等をCLOSEDへまとめる。Dispatcher `reportFallback`（744付近）はCLOSEDを抑制する。Velocity `handleTranslationRequest` は同期・設定OFF・locale不一致・需要なし・長さ・原文言語不明等をCLOSEDにまとめ、[VelocityTranslationRuntime](../lunachat-velocity/src/main/java/com/github/ucchyocean/lunachat/velocity/VelocityTranslationRuntime.java) の `recordOutcome` もCLOSEDの警告を省略する。

PaperでRPC前にskipした投稿や即時失敗はVelocity outcomesに出ない。`READY`はサービスの準備状態であり、provider実呼出しの成功証明ではない。`ACCEPTED`も翻訳成功・クライアント表示確認ではない。

- [ ] SKIP_SAME_LANGUAGE、PREFERENCES_NOT_LOADED、CATALOG_NOT_SYNCED、LOCALE_MISMATCH、SOURCE_UNKNOWN、NO_DEMAND、NO_CARRIER等の理由別・有界counterを追加する。
- [ ] PaperとVelocityの段階をrequest IDで結べる診断を設ける。本文・キー・認証ヘッダーは出さない。
- [ ] 意図的skipと運用障害をstatusに分離し、reload前後のcounter世代を明示する。

## TR-07: `!言語`パーサーの範囲

証拠: [SourceLanguageOverride](../lunachat-core/src/main/java/com/github/ucchyocean/lunachat/core/translation/SourceLanguageOverride.java) は `LanguageTag.fromMinecraftLocale` を使う。[LanguageTag](../lunachat-core/src/main/java/com/github/ucchyocean/lunachat/core/translation/LanguageTag.java) の対応はja/en/koと一部zh表記中心。例えば許可言語にfrを入れても `!fr bonjour` は現在literalとして残る。既存テストもその挙動を固定している。

- [ ] localeコマンド・許可言語・一時指定prefixの対応範囲を揃えるか、未対応を明示する。
- [ ] BCP47を許可設定と照合して解釈する場合、通常の `!コマンド` を誤って消さない。
- [ ] チャット / クリック形式 / tell / reply / 複数Paperでprefix除去とsource伝播を試験する。

## TR-08: Discord自動言語判定は万能ではない

証拠: [SourceLanguageDetector](../lunachat-api/src/main/java/com/github/ucchyocean/lunachat/api/SourceLanguageDetector.java)。保守的なja/en判定で、かな・漢字比率、英単語signal・whitelistを使い、URLを除外する。漢字だけ、未知の短い英単語、混在言語、他言語、URLだけ等ではunknownになり得る。

unknownの原文配送は誤翻訳・余計なAPI呼出しを防ぐ仕様であり、Geminiが失敗した証拠ではない。ただし利用者には「翻訳したりしなかったり」に見える。

- [ ] 判定結果とunknown理由を個人情報なしで診断可能にする。
- [ ] 言語明示付き外部API投稿を優先し、自動判定拡張は誤検出・費用との比較で決める。
- [ ] 短文 / 漢字のみ / 日英混在 / URL / emoji / コード / source明示の表形式テストを増やす。

## TR-09: reload中の要求と制限の世代

証拠: `VelocityNetworkAuthority.reloadConfiguration`（279付近）はruntimeを置換して旧runtimeをcloseする。要求処理・完了処理はruntimeを参照し、[TranslationService](../lunachat-core/src/main/java/com/github/ucchyocean/lunachat/core/translation/TranslationService.java) にはruntimeごとの制限・breakerがある。

- [ ] reload時の既存要求は原文にするのか、旧設定で完了するのか決める。旧結果が新設定へ混ざらないことを保証する。
- [ ] 設定reloadを連続実行してrate limitやprovider障害breakerが不用意にリセットされる影響を確認する。
- [ ] token bucketは初期値がRPM分満杯のため、30/minなら起動・reload直後に30件の瞬間burstを許す。滑らかな30/min上限とは違うことを明記し、burst設定やreload間の状態引継ぎを検討する（`TranslationService` 118–120付近）。
- [ ] 進行中要求、DB切替、許可言語変更、キー変更、invalid config rollbackを試験する。

## TR-10: 既存の成功テストだけでは今回の症状を保証しない

[PaperNetworkEdgeTranslationTimeoutTest](../src/test/java/com/github/ucchyocean/lc3/integration/PaperNetworkEdgeTranslationTimeoutTest.java) の10.7秒ケースは**時刻の算術検査**。実際に10.7秒待ったHTTP応答・Bukkit scheduler・frame往復・client表示は検査していない。prefix関連のhelperテストも実コマンド・イベント経路の代替ではない。

- [ ] mock providerによる決定的なPaper→Velocity→Paper E2Eを追加する。
- [ ] [network-translation-e2e.js](../integration-tests/network-translation-e2e.js) に `!en`、tell / reply、設定未取得、転送、reload、遅延応答を追加する。
- [ ] LunaBridge込みでDiscord→Minecraft / Minecraft→Discordを確認し、provider実呼出し回数・原文1回・訳文1回・URLクリック先を照合する。
- [ ] キャッシュは同じ結果の成功2回後だけ再利用、空 / 失敗結果は保存しないことをDB内容と呼出し回数で確認する。

## TR-11: heartbeat STATEで正常な同期状態を一時解除

証拠: `PaperNetworkEdge` 546–562付近はSTATE受信のたび `catalogSynchronized=false` にし、Bukkitメインスレッドで適用後trueへ戻す。`tick`（473付近）は10秒周期のHELLO、Velocity `handle`（341付近）は同一セッションheartbeatにもSTATEを返す。

同一revisionの正常heartbeatでもscheduler handoff中に `isReady=false` となり、そこで要求された翻訳は即CLOSEDになり得る。頻度は実機未計測だが、一時的・周期的な無翻訳の有力候補。STATE処理ではnetwork player一覧もresetするため、presence再同期完了前のtell候補・宛先検索への影響も併せて確認する。

- [ ] revisionだけでなく契約上の内容一致も検査し、同一snapshotならreadinessを落とさず必要なACK / lease更新を行う。
- [ ] 真のカタログ変更・セッション変更では適用完了までfail-closedを維持する。
- [ ] 同一STATE受信中の翻訳・GET・tell宛先検索が正常、変更STATE中は安全に抑止されるテストを追加する。

## TR-12: joinコマンドからのインライン発言

証拠: [JoinCommand](../src/main/java/com/github/ucchyocean/lc3/command/JoinCommand.java) 220 / 236付近は組み立てた本文を `channel.chat` へ直接渡す。`/lc join <channel> !en test` は共通prefix解析・source localeスコープを通らず、prefixが本文として残る経路がある。

- [ ] この発言経路も共通の本文準備処理を使う。他の直接 `channel.chat` 呼出しにも同種の抜けがないか検索する。
- [ ] 既存メンバー、未参加globalへのinline発言、無効prefix、許可外言語、Console送信を試験する。

## TR-13: cache TTLは再利用期限であり、DB全体の削除期限ではない

証拠: `VelocityTranslationRuntime` 171–179付近はDB cacheのmaximumSizeへ0（evictionなし）を渡す。[SqliteTranslationCache](../lunachat-translation/src/main/java/com/github/ucchyocean/lc3/integration/SqliteTranslationCache.java) と [MySqlTranslationCache](../lunachat-translation/src/main/java/com/github/ucchyocean/lc3/integration/MySqlTranslationCache.java) に期限付き一括削除はなく、`TranslationService` 234–243付近で同じkeyを再参照した際だけ期限を確認・削除する。

期限を過ぎた値は再利用されないが、二度と参照しない短文の行は残る。有限日数でもDB容量が際限なく増え得る。`-1`の永久保存は意図的に保持すべきであり、この問題と区別する。

- [ ] 有限TTL時の起動・定期purge、または独立した容量上限を設ける。削除は有界batchで実施する。
- [ ] 一度だけ翻訳したkeyを期限後に再検索せず、purgeで消えることを試験する。`-1`では消えないことも確認する。

## TR-14: provider成功と翻訳品質は同義ではない

非空・長さ・保護marker等の構造検査はあるが、source echo、拒否文、誤言語などを全面的に検出する仕組みではない。`TranslationService` 272–282付近は非空normalized resultを成功保存するため、不適切な結果も2回一致すればcache対象となる余地がある。2回一致は品質の保証ではない。

- [ ] 各providerの既知の拒否 / malformed応答をfixtureで検査し、明確な非翻訳を成功保存しない。
- [ ] 固有名詞・借用語・翻訳不要な短語の原文一致は正常な場合があるため、一律のecho拒否はしない。
- [ ] cache候補と確定値の診断・管理者削除方法、誤訳訂正時のphrasebook優先を確認する。

## TR-15: 受付ACK後、翻訳表示前に停止するケース

証拠: `PaperNetworkEdge` 771–791付近の受理処理から `BukkitChannel` / Dispatcherへ渡す翻訳表示は非同期。PaperのACKはclient表示完了を待つ保証ではない。ACK後に停止・切断・queue abandonが起こると、Velocity側のoutboxには残らず表示に届かない窓がある。`clientDeliveryConfirmed=false` と整合し、直ちにACK設計のバグとは断定しない。

- [ ] 「Paper受理」と「表示完了」の保証範囲を利用者向けに明文化する。
- [ ] 翻訳をpendingにしてACK直後に停止 / 切断し、原文を含む許容される配信意味論を試験する。
- [ ] 保証を強めるならACK遅延だけでなく、再試行の重複排除・有界待機・停止時原文flushをまとめて設計する。

## TR-16: Discordのsource未指定投稿を入口でスキップ

証拠: `BukkitChannel` 200–207付近は `sourceLocale != null && !sourceLocale.isBlank()` を翻訳dispatchの必須条件としている。`PaperIntegrationService.renderAccepted`（148–162付近）はsourceが非空の時だけ文脈に設定する。外部投稿のChannelMemberOtherにはプレイヤーlocaleのfallbackがないため、sourceが空ならDispatcherを呼ばず原文を表示する。

Dispatcherはネットワークモードでsource不明のRPCを許し、Velocityにはその場合の `SourceLanguageDetector` がある。しかし入口でskipするとその判定に届かない。**TR-08の検出精度以前の経路欠落**であり、source明示の投稿だけ翻訳される症状と整合する。Bridgeログの `unspecified` が実際に空値を表すかはBridge側契約も確認する。

- [ ] NETWORK_EDGEの外部投稿はsource不明でもauthority判定へ渡せるよう入口を揃える。ローカルproviderモードの既存source要件は無条件に緩めない。
- [ ] source空の外部author→Dispatcher→RPC→Velocity detector→ja/en翻訳の経路テストを作る。
- [ ] 不明言語なら理由付き原文、source明示なら優先、ignore・二重表示防止を維持する。

## 優先実行順と再現テスト

1. TR-06の最低限の理由診断、TR-16の外部投稿入口、TR-11のheartbeat、TR-01の設定取得を先行し、無翻訳の段階を特定する。
2. TR-02をjoin / transferの決定的テストで確認、修正する。
3. TR-03 / TR-04 / TR-05を遅延・障害注入テストで確認する。
4. TR-07 / TR-08の仕様を揃え、TR-09 / TR-10で移行・reloadの回帰を塞ぐ。

| 入力・障害 | 確認すべき結果 |
| --- | --- |
| ja→ja、翻訳OFF、許可外言語 | 意図した原文配送、不要なprovider呼出し0 |
| `!en test` 通常 / tell / reply | prefix非表示、source=en、受信者言語へ翻訳、二重配送なし |
| Discord source=en / unspecified | 明示優先、unknownは理由付き原文、ignore維持 |
| Gemini HTTP 400 / 401 / 429 / 5xx / timeout | 原文配送、秘密なし診断、breaker / 上限制御、無制限再試行なし |
| 多人数同文同言語 | in-flight集約、成功確認が足りるまでcache不使用 |
| DB停止 / 復旧 / lock / pool満杯 | 有界待機・費用保護・復旧手順、短長文差を確認 |
| provider遅延 / reload / shutdown | 原文か訳文を一度だけ配送、古い応答混入なし、順序仕様一致 |
| URL / コード / `{}` / malformed provider出力 | リンク維持、不正結果を成功cacheにしない、原文安全配送 |
| ignore / 強制ignore / 非表示変更中 | 定義した適用時点で原文・訳文とも抑止 |

## 再発時に取得する情報

- Velocity `/lcv status` の発生前・直後・reload後の出力（カウンタ差分も）、Velocityと該当Paperの同時刻前後2分のログ。
- 各jarの版・SHA256・起動時API / wire / runtime role、バックエンド名、オンライン人数、同期状態、発生時の転送有無。
- 本人・受信者のlocale指定、翻訳ON/OFF、Paper観測client localeとVelocity実効locale、設定読込の成否。コマンド表記は導入jarのhelpに合わせる。
- 設定のprovider / model / timeout / allowed-languages / request limit / queue / DB方式 / cache保持期間。APIキー・DBパスワード・sharePassは伏せる。
- sourceLanguage、request / logicalMessage ID、HTTP status・安全なエラー分類、Paper受信・ACKと表示の対応。本文が不要な診断では収集しない。
- `READY`、`ACCEPTED`、cache件数だけでは成功と判定せず、実受信とprovider outcomeを照合する。

## 前回修正済みだが実機確認が残る項目

`30b6322`で通常チャットのsource override伝播、tell / replyのprefix処理、NETWORK_EDGEでの旧pass-through競合、RPC待機期限、locale失敗表示、Velocity GETの同期gateを変更した。**それらの全面的な実機成功は未確認**であり、TR-01のような経路全体の取りこぼしもある。新旧jar混在を避けたうえで上のE2Eを実施する。
