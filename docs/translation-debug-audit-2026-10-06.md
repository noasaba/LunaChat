# 翻訳デバッグ監査・残課題（2026-10-06）

## 対象と証拠の範囲

- 初回監査基準: `c/velocity-translation-migration` / `30b6322` / LunaChat `4.0.37-SNAPSHOT`。継続修正の基点は `f321bfb`、現在のwireは `18`。
- 初回はPaper / Velocity / core / API の実装と既存テストを分担して静的監査し、課題を整理した。その後、この文書を元にコード修正を実施中。個別の反映状況は優先順位表と各項目に記載。
- 前回の検証記録: Maven テスト312件、失敗0、エラー0、skip1、package成功。本監査で実機の翻訳成功を再確認したわけではない。
- Gemini実サービス、LunaBridgeを含む実機往復、MySQL/MariaDB障害試験は未検証。画像の過去の `API_KEY_INVALID` は当時の診断であり、現在のキーの状態を断定しない。
- **コード確認**は分岐・構造を確認した意味。**実機未再現**は、その発生頻度や現在の本番症状との一致を確定していない意味。
- presence再同期ACKの意味を追加したためwireは18。Velocityと全Paperを同時更新すること（wire 17とは別channelになり、混在接続はできない）。
- 旧監査の完了項目は [production-audit-tasks-2026-10-05.md](production-audit-tasks-2026-10-05.md) を参照。旧文書のwire・構成と現構成を混同しない。
- 以下の「修正済み」はコード変更を反映した状態。今回、ビルド・テスト・実機検証は実施していないため、リリース可能の判定ではない。

## 優先順位

P1は配信・設定取得・費用制御に影響するため先行調査、P2は診断・互換性・回帰試験の強化。原文フォールバックを一律に「翻訳バグ」と数えない。

| ID | 優先度 | 修正・確認対象 | 判定 | 状態 |
| --- | --- | --- | --- | --- |
| TR-01 | P1 | 同期前の設定GETがPaperで送信されない | コード確認 | 修正済み、未検証 |
| TR-02 | P1 | PaperとVelocityの未指定locale判定が分裂 | 分岐確認 | 修正済み、未検証 |
| TR-03 | P1 | 外部翻訳待機が通常のサーバー間配信も阻害 | 待機構造とBridge beta.36を確認 | 別channelへの詰まりを緩和、同channelはBridge更新APIが必要 |
| TR-04 | P1 | 非同期表示時のignore等の再評価不足 | 配送時の再確認を実装 | 修正済み、未検証 |
| TR-05 | P1 | DB一時障害後の短文翻訳停止・遅いDB | 障害分岐確認 | 回復probe追加、未検証 |
| TR-06 | P2 | 原文になる理由をCLOSEDに集約、Paper側skip不可視 | 診断不足をコード確認 | 主なskip理由の集計を追加、未検証 |
| TR-07 | P2 | `!言語`の対応範囲と許可言語設定の不一致 | allow-list対応パーサー実装 | 修正済み、Paper/Velocity設定整合と未検証に注意 |
| TR-08 | P2 | Discord自動判定の適用範囲が狭い | 意図的な保守的判定 | 外部経路修正、検出の制約は残る |
| TR-09 | P2 | reload中の既存要求・メトリクス・制限の扱い | 世代切替の回帰試験が必要 | drainingとRPM継承を追加、未検証 |
| TR-10 | P1 | 修正済み経路の実配送E2E不足 | テスト範囲の不足を確認 | 実配送/E2Eのリリースゲートとして残存 |
| TR-11 | P1 | 同一STATEのheartbeatでもPaper readiness低下 | コード確認 | 修正済み、未検証 |
| TR-12 | P2 | join内インライン発言が言語prefix未解析 | コード確認 | 修正済み、未検証 |
| TR-13 | P2 | 有限TTLでも未再参照DB行が残り続ける | 保存構造確認 | bounded purge追加、未検証 |
| TR-14 | P2 | 非空だが不適切な訳文を成功扱いする余地 | provider拒否応答の構造検査を強化 | 一部修正、意味品質は検出保証なし |
| TR-15 | P2 | Paper ACKと非同期表示完了の間の消失窓 | ACK契約をコード経路から再確認 | client表示保証ではないと明文化。永続配信保証は未対応 |
| TR-16 | P1 | source未指定の外部投稿が自動判定RPCに届かない | 入口条件の欠陥をコード確認 | 修正済み、未検証 |

## TR-01: 同期前のlocale / 翻訳設定GETがPaperで止まる

Paper側にGET専用の `preferenceReadCarrier()` を追加し、認証済みready・有効lease・carrierで要求できるよう変更した。カタログ同期やSET / 翻訳RPCのgateは緩めていない。送信待ちが60秒を超えた場合にもTIMEOUTで終了する。

- [x] 認証済みセッション・leaseとカタログ同期をGETだけ分離した。SETの安全条件は維持。
- [ ] 未読込 / 読込中 / TIMEOUT / 読込済みを管理者と本人に区別して表示する。
- [ ] cold join、カタログ不一致、同期復旧、再接続、reloadで「GET送信→状態適用→翻訳復旧」まで試験する。キャリアなしなら原文・明確な理由とする。

## TR-02: クライアントlocaleの二重判定

Paperの接続クライアントlocaleを対象言語選択に使い、Velocityは有効設定・許可言語と明示localeの一致だけを再検査するよう変更した。Velocityのproxy fallback localeがPaper側の実localeと異なるときの誤CLOSEDを避ける。

- [x] 未指定時はPaper観測localeを採用し、明示された永続設定は両側で照合する。
- [ ] クライアントlocale / 指定locale / 実効locale / 観測元 / 設定世代を安全な診断に出す。
- [ ] `ja_jp` / `en_us`、locale指定 / reset、ログイン直後、別Paperへ転送、設定変更中の翻訳を往復試験する。

## TR-03: 外部翻訳によるサーバー間配信の先頭詰まり

待機上限は **メッセージ残存有効期限と35秒の小さい方**。`OrderedMessagePublisher` をchannel別の順序queueに変更し、遅いDiscord向け翻訳が別channelの配信を止めないようにした。同じglobal channel上の投稿は依然として待つため、主なチャットで全員が影響する可能性は残る。満杯時の原文即時配信は待機中の投稿を追い越し得る。

- [x] 別channelの順序queueを分離した。
- [ ] 同一channel内で外部翻訳待ちと通常のPaper間配信を分離するには、翻訳variantの後送信とBridge通知契約が必要。LunaBridge担当へ確認した結果、現行beta.36は同じmessageIdの再通知を重複として落とし、送信済みDiscord message IDも保持していないため、遅れて届いた訳文を既存投稿へ反映できない。安全な実装にはLunaChat APIのvariant-update observerと、Bridge側のbounded・期限付きDiscord message mapping/edit処理が必要。初回投稿が失敗・期限切れ・Bridge再起動済みなら再投稿せず更新を破棄する契約が妥当。
- [ ] provider設定timeoutに応じた待機と、原文配送の遅延予算を定義する。
- [ ] Aの翻訳を10.7秒 / 30秒遅延させ、B同言語、C別チャンネル、キュー飽和時の遅延・順序・期限切れを測る。

## TR-04: 待機中のignore・受信権限変更

- [x] Dispatcherの最終表示直前に投稿者へのignore / admin-ignoreを再確認する。通常chatとchannel chatの投稿者UUIDを渡す。
- [x] channel chatは配送直前に対象channelの存在、channel hide、投稿者をhideした受信者を再確認する。broadcast以外（personal channelを含む）では現在のメンバー資格または発言時点から保持しているlisten-all資格のどちらかが続いていれば配送する。通常配送・翻訳fallback・queue飽和時も同じguardを通す。`channel.isVisible()`は一覧表示設定であり発言配送権限ではないため判定に含めない。
- [ ] 遅延provider中にignore・強制ignore・退室を行い、原文と訳文の両方が抑止されるか確認する。

## TR-05: DB障害・遅延が翻訳に与える影響

必須cacheのDB例外後、短文のAPI課金を避けるfail-closedを維持しつつ、5秒後から単一回復probeを行う。probe失敗時は最大5分までbackoffし、読込成功でcache経路を復旧する。SQLite/MariaDB双方のread/write障害が想定通り同じ動きをするかは未検証。

- [x] 回復probe/backoffを追加し、無制限APIフォールバックを避けた。
- [ ] DB健全性とprovider健全性、読込 / 保存失敗を分離表示する。
- [ ] SQLite lock、DB切断→復旧、pool枯渇、遅延get / put、TTL / 永久保存、長短文差を試験する。

## TR-06: 原文になった原因を特定しづらい

証拠: Paperの `requestTranslation` は同期・キャリア・送信失敗等をCLOSEDへまとめる。Dispatcher `reportFallback`（744付近）はCLOSEDを抑制する。Velocity `handleTranslationRequest` は同期・設定OFF・locale不一致・需要なし・長さ・原文言語不明等をCLOSEDにまとめ、[VelocityTranslationRuntime](../lunachat-velocity/src/main/java/com/github/ucchyocean/lunachat/velocity/VelocityTranslationRuntime.java) の `recordOutcome` もCLOSEDの警告を省略する。

Paper dispatcherはローカルの `SAME_LANGUAGE` / `TRANSLATION_DISABLED` / `TARGET_LANGUAGE_UNAVAILABLE` 等と各RPC結果を数え、`/lc admin translate status` に表示する。Velocity側も `CATALOG_NOT_SYNCHRONIZED` / `SOURCE_LANGUAGE_UNDETECTED` / `NO_EXTERNAL_TRANSLATION_DEMAND` 等を `/lcv status` に追加した。Paper transportのCLOSEDが来る直前の細かな送信失敗理由はまだ分けていない。`READY`はprovider成功証明ではなく、`ACCEPTED`も翻訳成功・クライアント表示確認ではない。

- [x] Paperの主なskipとVelocityのCLOSED理由別counterを追加。理由keyは内部定数のみ。
- [ ] PaperとVelocityの段階をrequest IDで結ぶ診断は未実装。本文・キー・認証ヘッダーは出さない設計が必要。
- [ ] 意図的skipと運用障害をstatusに分離し、reload前後のcounter世代を明示する。

## TR-07: `!言語`パーサーの範囲

監査基準時の証拠: [SourceLanguageOverride](../lunachat-core/src/main/java/com/github/ucchyocean/lunachat/core/translation/SourceLanguageOverride.java) は `LanguageTag.fromMinecraftLocale` を使い、ja/en/koと一部zh表記に限定されていた。許可言語にfrを入れても `!fr bonjour` がliteralとして残る状態だった。以下の変更で設定allow-listに沿うBCP-47解析へ置き換えた。

- [x] 通常チャット・tell/reply/joinでPaperの許可言語リストと照合し、valid BCP-47 prefixのみを消費する。separatorと非空本文が必要で、本文を再解析しないため `!tp` 等の未許可コマンドは変更しない。基本言語の許可 (`en`) は地域variantを許可するが、script/regionを明記した許可項目は厳密照合し、`zh-TW` / `zh-CN`等の既知localeはHant/Hansへ正規化する。Paper/Velocityは候補解決でも完全一致を優先し、許可リストの順序で`en-US`が`en`へ縮約される不安定さを避ける。
- [x] network modeではVelocityでもsource言語を再検証する。したがってPaperとVelocityの`allowed-languages`を同じ値に保つ必要がある。Paperにだけ未許可の言語をVelocityで許可しても、Paper側ではprefixが消費されない。
- [ ] チャット / クリック形式 / tell / reply / 複数Paperでprefix除去とsource伝播を試験する。

## TR-08: Discord自動言語判定は万能ではない

証拠: [SourceLanguageDetector](../lunachat-api/src/main/java/com/github/ucchyocean/lunachat/api/SourceLanguageDetector.java)。保守的なja/en判定で、かな・漢字比率、英単語signal・whitelistを使い、URLを除外する。漢字だけ、未知の短い英単語、混在言語、他言語、URLだけ等ではunknownになり得る。

unknownの原文配送は誤翻訳・余計なAPI呼出しを防ぐ仕様であり、Geminiが失敗した証拠ではない。Paper/Velocity診断にunknownやskip理由を集計するようにした。ただし判定精度・対象言語は意図的に限定しているため、「翻訳したりしなかったり」に見える入力範囲は残る。

- [x] unknown / same-language等の結果を本文なしで集計する。
- [ ] 言語明示付き外部API投稿を優先し、自動判定拡張は誤検出・費用との比較で決める。
- [ ] 短文 / 漢字のみ / 日英混在 / URL / emoji / コード / source明示の表形式テストを増やす。

## TR-09: reload中の要求と制限の世代

reloadで旧runtimeを直ちにcloseしていた処理を、受付停止後に進行中要求の終了を待つretireへ変更した。新規要求の登録とretireを同じlockで直列化し、受付停止後のprovider admissionも拒否する。旧runtimeで待機中のqueue要求は原文fallback。停止後に残RPM予算をreload先へ引き継ぐ。RPMは1要求分だけのburst上限を持つtoken bucketであり、平均速度を平滑化するもの。任意のローリング60秒に厳密なN件以下を保証するsliding-window制限ではない。旧runtime outcomeのstatus世代統合は未実装。

- [x] reload時はactive translationをprovider timeoutまでdrainし、まだproviderに進んでいないqueued requestsを原文fallbackにする。結果は要求時runtimeへ帰属。
- [x] RPM token bucketのstartup burstを1件に限定し、有限RPMの残予算をreload間で引き継ぐ。
- [ ] 連続reload / provider切替 / breaker状態 / status outcome世代の扱いは未検証。
- [ ] 進行中要求、DB切替、許可言語変更、キー変更、invalid config rollbackを試験する。

## TR-10: 既存の成功テストだけでは今回の症状を保証しない

[PaperNetworkEdgeTranslationTimeoutTest](../src/test/java/com/github/ucchyocean/lc3/integration/PaperNetworkEdgeTranslationTimeoutTest.java) の10.7秒ケースは**時刻の算術検査**。実際に10.7秒待ったHTTP応答・Bukkit scheduler・frame往復・client表示は検査していない。prefix関連のhelperテストも実コマンド・イベント経路の代替ではない。

- [ ] mock providerによる決定的なPaper→Velocity→Paper E2Eを追加する。
- [ ] [network-translation-e2e.js](../integration-tests/network-translation-e2e.js) に `!en`、tell / reply、設定未取得、転送、reload、遅延応答を追加する。
- [ ] LunaBridge込みでDiscord→Minecraft / Minecraft→Discordを確認し、provider実呼出し回数・原文1回・訳文1回・URLクリック先を照合する。
- [ ] キャッシュは同じ結果の成功2回後だけ再利用、空 / 失敗結果は保存しないことをDB内容と呼出し回数で確認する。

## TR-11: heartbeat STATEで正常な同期状態を一時解除

- [x] 同一snapshotのheartbeatはreadinessとpresence一覧を維持し、STATE ackだけ返す。Velocityのpresence outbox満杯による明示resyncはwire 18 STATE markerで識別してdirectoryをresetし、markerをackにechoする。フル適用時もreset完了をackで知らせる。内容が違う時は従来通り適用完了までfail-closedにする。
- [ ] 真のカタログ変更・セッション変更では適用完了までfail-closedを維持する。
- [ ] 同一STATE/変更STATE中の翻訳・GET・tell宛先検索をテストする。

## TR-12: joinコマンドからのインライン発言

- [x] JoinCommandの全3 inline chat経路に共通 `SourceLanguageOverride` を通した。認識されたprefixは本文から外し、発言中だけsource localeに設定する。
- [ ] 他の直接 `channel.chat` 呼出しとprefix経路を試験する。
- [ ] 既存メンバー、未参加globalへのinline発言、無効prefix、許可外言語、Console送信を試験する。

## TR-13: cache TTLは再利用期限であり、DB全体の削除期限ではない

- [x] 有限TTLでは10分ごとに最大500件のexpired rowsをSQLite / MariaDBで削除するmaintenanceを追加した。Paper cache wrapperもpurgeをdelegateする。
- [x] TTL=-1相当の永久保存設定ではpurgeを実行しない。
- [ ] 一度だけ翻訳したkeyを期限後に再検索せず、purgeで消えることを試験する。`-1`では消えないことも確認する。

## TR-14: provider成功と翻訳品質は同義ではない

非空・長さ・保護marker等の構造検査に加え、OpenAI互換応答の明示`message.refusal`フィールドをprovider errorとして拒否する。Geminiは`finishReason != STOP`を拒否する。source echo、本文中に自然文として出る拒否、誤言語などは全面検出できない。`TranslationService`は非空normalized resultを成功保存するため、不適切な結果も2回一致すればcache対象となる余地がある。2回一致は品質の保証ではない。

- [x] OpenAI互換APIの構造化拒否フィールドを拒否し、TranslationServiceの成功cacheへ進めない。
- [ ] 各providerの既知の拒否 / malformed応答をfixtureで検査し、明確な非翻訳を成功保存しない。
- [ ] 固有名詞・借用語・翻訳不要な短語の原文一致は正常な場合があるため、一律のecho拒否はしない。
- [ ] cache候補と確定値の診断・管理者削除方法、誤訳訂正時のphrasebook優先を確認する。

## TR-15: 受付ACK後、翻訳表示前に停止するケース

証拠: `PaperNetworkEdge` 771–791付近の受理処理から `BukkitChannel` / Dispatcherへ渡す翻訳表示は非同期。PaperのACKはclient表示完了を待つ保証ではない。ACK後に停止・切断・queue abandonが起こると、Velocity側のoutboxには残らず表示に届かない窓がある。`clientDeliveryConfirmed=false` と整合し、直ちにACK設計のバグとは断定しない。

- [x] ACKはPaperの受付・同期的な処理引き渡しであり、翻訳済み本文の全recipientへの送信完了やクライアント描画確認ではない。`ACCEPTED` / `clientDeliveryConfirmed=false`を配信完了と解釈しない。
- [ ] 翻訳をpendingにしてACK直後に停止 / 切断し、原文を含む許容される配信意味論を試験する。
- [ ] 保証を強めるならACK遅延だけでなく、再試行の重複排除・有界待機・停止時原文flushをまとめて設計する。Paper ACKを単純に遅らせるだけでは、部分送信後の再試行で重複し得るため採用しない。

## TR-16: Discordのsource未指定投稿を入口でスキップ

- [x] NETWORK_EDGEの外部投稿はsource不明でもVelocity detectorへdispatchする。Paper-local providerモードのsource要件は維持。
- [ ] source空の外部author→Dispatcher→RPC→Velocity detector→ja/en翻訳の経路テストを作る。
- [ ] 不明言語なら理由付き原文、source明示なら優先、ignore・二重表示防止を維持する。

## 優先実行順と再現テスト

1. 修正済みのTR-01 / 02 / 06 / 11 / 12 / 16を、mock providerと実機の両方で確認する。
2. TR-03 / 04 / 05 / 09 / 13を遅延・権限変更・DB障害・reloadの障害注入で確認する。
3. TR-07のprefix対応仕様を決め、TR-08の自動判定境界を表形式テストで固定する。
4. TR-10の決定的E2EとLunaBridge込みの実機往復を追加し、TR-14 / 15の品質・ACK契約も検証する。

今回の変更については、静的な差分確認のみ実施。ビルド、テスト、provider実呼出し、Paper/Velocity/LunaBridge実機検証はまだ行っていない。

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

`30b6322`で通常チャットのsource override伝播、tell / replyのprefix処理、NETWORK_EDGEでの旧pass-through競合、RPC待機期限、locale失敗表示、Velocity GETの同期gateを変更した。今回の作業では、設定GET、heartbeat、外部source未指定、join内prefix、配信直前ignore、reload時のdrain/RPM、cache回復・期限切れ掃除、診断counter、channel別配信queueを追加修正した。いずれも**ビルド・テスト・実機成功は未確認**。新旧jar混在を避けたうえで上のE2Eを実施する。
