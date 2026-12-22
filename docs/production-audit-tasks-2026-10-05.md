# 本番移行前監査・修正タスク（2026-10-05）

監査起点: LunaChat `7e96f8b` / `4.0.36-SNAPSHOT` / API `1.3.0` / wire `14`。
関連起点: LunaBridge `415264c` / `0.3.0-beta.36`。
2026-10-05更新: LunaChat `4.0.37-SNAPSHOT` / API `1.4.0` / wire `16`、LunaBridge `0.3.0-beta.38`。
自動検証: LunaChat `mvn -o verify` は281件中280件成功・失敗0・Gemini実API 1件skip。LunaBridgeは71件成功・失敗0で `./gradlew clean test assemble --rerun-tasks` 成功。

この文書は修正計画と進捗記録を兼ねる。状態欄はローカル実装と自動テストの結果を示し、
本番・実機・実MySQL/MariaDBでの動作を保証するものではない。
キー、トークン、実際のチャット本文は記録しない。
「根拠」節は監査起点で観測した欠陥の説明を残しており、現在状態は各FIXの完了条件・テスト結果を参照する。

## 優先順位・依存関係

| ID | 優先度 | 種別 | 作業 | 状態 |
| --- | --- | --- | --- | --- |
| FIX-01 | P1 | 配信不具合 | 不正・過大な翻訳結果でも原文を配信する | 実装済み・回帰テスト通過 |
| FIX-02 | P1 | 順序不具合 | 外部翻訳の待ち時間でネットワーク発言順序が逆転しないようにする | 実装済み・回帰テスト通過 |
| FIX-03 | P2 | 費用制御 | 外部配信先のない投稿の翻訳を省略する | 実装済み・API / Bridgeテスト通過 |
| FIX-04 | P2 | 費用制御 | OpenAI互換アダプターの生成出力を制限する | 実装済み・回帰テスト通過 |
| FIX-05 | P1 | 過負荷 | 受信待ちキュー全体をboundedにする | 実装済み・回帰テスト通過 |
| FIX-06 | P1 | 障害時配信 | キュー・DB待ちにも処理期限を適用する | 実装済み・モック回帰テスト通過 |
| FIX-07 | P2 | 共有キャッシュ | 期限切れ削除で新しい行を消さないようにする | 実装済み・SQLite / メモリテスト通過 |
| FIX-08 | P2 | DB移行 | 複数Paperの同時スキーマ更新を安全にする | 実装済み・競合モックテスト通過 |
| FIX-09 | P2 | キャッシュ整合性 | endpoint変更・混在時のキャッシュを分離する | 実装済み・回帰テスト通過 |
| FIX-10 | P2 | 出力検証 | 切り詰められたOpenAI互換応答を拒否する | 実装済み・回帰テスト通過 |
| FIX-11 | P2 | 秘密情報保護 | JDBC URL authority内の資格情報を拒否する | 実装済み・設定検証テスト通過 |
| FIX-12 | P2 | コマンド互換 | network-edgeで `/tell <remote-player>` を維持する | 実装済み・回帰テスト通過 |
| FIX-13 | P2 | セッション整合性 | logout時にUUIDベースのtell/reply状態を消す | 実装済み・回帰テスト通過 |
| FIX-14 | P2 | Provider互換性 | OpenAI推論モデルと互換endpointの出力上限項目を整合させる | 実装済み・回帰テスト通過 |
| FIX-15 | P2 | 費用制御 | Bridge需要更新失敗時に旧チャンネル需要を残さない | 実装済み・失敗時解除テスト通過 |
| VERIFY-01 | 出荷条件 | 移行・互換性 | 旧設定からの移行とコマンドを検証する | 自動テスト一部通過・実機確認は未了 |
| VERIFY-02 | 出荷条件 | 実機 | 正常な検証環境でLunaChat / Bridgeを統合検証する | 未着手 |
| RELEASE-01 | 出荷条件 | Git・成果物 | 修正のコミット・remote反映・配布成果物を確認する | 両repoローカルcommit済み・push/配布確認は未了 |

当初の優先方針はFIX-01/02、次いでFIX-03とFIX-05/06だった。FIX-15は独立レビューで追加された。
FIX-01〜15を実装済み。出荷条件はVERIFY-01/02とRELEASE-01。
P1は通常チャット配信への影響、P2は主に不要なAPI消費の防止を表す。

## FIX-01: 翻訳結果の異常を通常配信へ波及させない

根拠:

- `PaperIntegrationService.publishLocalMessage()` の `whenComplete()` 内で送信する。
- `PaperNetworkEdge.offer()` は `RoutedMessage` の生成・エンコード後にoutboxへ登録する。
- `AcceptedMessageContext` は翻訳内容を検証し、8192文字 / UTF-8 32767バイトの上限を適用する。
- 過大な翻訳結果などで送信準備が例外になった場合、原文のみへ戻す処理がない。
- 監査起点での指摘は静的な経路確認だった。今回、異常出力を返すモックと回帰テストを追加した。

タスク:

- [x] モックで異常な翻訳結果を検証し、配信準備失敗時に原文経路へ戻す回帰テストを追加する。
- [x] 翻訳結果を配信前に検証し、不正なvariantだけを除外する。
- [x] 原文のみでの配信を保証し、成功済み配信への再送による二重表示を防ぐ。
- [x] 非同期処理の例外を取りこぼさず、本文・キーなしの診断ログを残す。
- [x] 正常翻訳、異常出力、provider例外等の回帰テストを追加する。

完了条件: 翻訳結果が不正でも、正常な原文は一度だけ通常配信される。
outbox満杯やTTL切れなど通常の配信失敗とは診断を区別できる。
自動テストで検証済み。実ゲーム上の表示はVERIFY-02で確認する。

## FIX-02: ネットワーク送信順序を維持する

根拠: `publishLocalMessage()` は個別の翻訳futureが完了した順に送信する。
先の投稿がAPI待ち、次の投稿がキャッシュ利用・翻訳不要の場合、順序が逆転し得る。
Paper受信者向けの既存DeliveryQueueだけではこの送信経路を保護できない。

タスク:

- [x] Aの翻訳を保留しBを即完了させる決定的なテストで、逆転を防ぐことを確認する。
- [x] 順序保証の単位を定義し、既存配信の期待と整合させる。
- [x] boundedな送信順序制御を実装する。無制限キューやメインスレッド待機は導入しない。
- [x] 翻訳遅延・タイムアウト・キュー満杯・停止時の方針を実装する。
- [x] 未完了futureや順序待ちが残り続けない回帰テストを追加する。

完了条件: 定義した順序単位でA→Bが守られ、遅い翻訳や停止で後続が永久に詰まらない。
ローカル表示、別Paper表示、Bridge観測で順序を確認する。
最後の3経路は実機未確認で、VERIFY-02に残す。

## FIX-03: 外部配信需要のない翻訳を省く

根拠: `externalTranslation()` は外部翻訳の有効設定で動くが、Bridgeの存在や
Discordチャンネル対応を確認しない。Bridgeは `DiscordConnector.relayMinecraft()` で
後から対応表を確認するため、利用されない翻訳が発生し得る。

タスク:

- [x] Bridge担当と、外部配信対象チャンネル・必要言語をAPIで伝える契約を実装上確認する。
- [x] LunaChatがBridgeの設定ファイルや内部クラスを直接参照しない設計にする。
- [x] Bridge未接続・未対応チャンネルでは外部向けprovider呼び出しを省く。
- [x] 登録解除、設定reload、再接続、旧API利用者の互換動作を実装する。
- [x] プレイヤー向け翻訳の需要は独立して扱い、外部需要なしでも必要な受信翻訳を維持する。
- [x] モック呼び出し回数で、需要なし・同一需要の共有をテストする。
- [x] API/wire変更を互換性規約に従い記録する（API 1.4.0 / wire 16）。

完了条件: 不要な外部翻訳は呼ばれず、必要なDiscord投稿・受信者向け翻訳は維持される。

## FIX-04: OpenAI互換の出力上限を設ける

根拠: `OpenAiCompatibleTranslationProvider.translate()` はmodel / messages /
temperatureを指定するが、明示的な生成出力トークン上限を設定していない。
Gemini経路には入力長に応じた `maxOutputTokens` がある。

タスク:

- [x] OpenAI、DeepSeek、Ollama、汎用互換endpointの上限パラメーターを確認する。
- [x] provider/modelとの互換性を保って出力上限を指定する。
- [x] 必要なconfig項目、既定値、検証範囲を定義する。
- [x] 切断・長さ制限終了・空出力を成功キャッシュへ保存しない。
- [x] 出力上限、異常出力、正常翻訳のHTTPモックテストを追加する。

完了条件: 上限がリクエストに反映され、不完全な翻訳は原文へ戻る。
リクエスト数制限とは別の防御であり、金額上限の保証ではないことを文書化する。

### FIX-10: `finish_reason=length`等の不完全応答を成功扱いしない

根拠: Gemini adapterはfinishReasonを検査するが、OpenAI互換adapterはchoices内の
contentだけを確認し、長さ上限で終わった部分訳を返し得る。FIX-04の生成上限を
設定した場合にも、この応答を正常結果やキャッシュ候補にしない。

- [x] `finish_reason=length`等の不完全応答を拒否しfail-openする。
- [x] 正常応答だけを翻訳成功として扱う。
- [x] finish_reasonなし応答を返す互換サーバーとの後方互換性をテストする。

完了条件: 不完全応答は表示・キャッシュされず、原文に戻る。

### FIX-11: JDBC URL authority内の資格情報を拒否する

根拠: MySQL cache URL検証は `user` / `password` query parameterを拒否するが、
`jdbc:mariadb://user:password@host/database` 形式のauthority userinfoは明示拒否していない。
これにより資格情報をconfig・共有物へ書く運用が可能になる。MariaDB driverの受理可否を含む
実driverでの受理確認はまだ行っていない。

- [x] URL authorityを検査し、userinfoを拒否する。
- [x] user/password query、正常URLと併せて検証テストする。
- [x] 失敗診断に入力URLや資格情報を含めない。

完了条件: DB資格情報は指定環境変数経由のみ受け入れ、拒否ログに秘密を出さない。
driver依存のURL受理挙動と実MySQL/MariaDBは未検証。

## 追加監査で見つかった問題（2026-10-05）

以下は最初の4件とは独立した追加指摘。FIX-06は実APIを使わないモックで確認。
それ以外はコード経路の確認で、負荷試験・実MySQLでの競合再現はまだ行っていない。

### FIX-05: 「128件制限」がキュー全体を制限していない

根拠: `PaperTranslationDispatcher.reserve()` は128件超過時に翻訳だけを禁止し、
原文用DeliverySlotを発行する。`complete()` はそれも上限のない `ready` / `pending`
へ格納する。先頭の翻訳が遅い間、原文fallbackの後続が増え続け得る。

- [x] 先頭の翻訳を止め、容量超過を決定的な回帰テストで確認する。
- [x] 翻訳待ちだけでなく、原文fallbackを含む全待ち件数・容量へ上限を適用する。
- [x] 上限時の順序・原文表示・破棄方針を定め、診断可能にする。
- [x] 切断・停止・scheduler停止時に待ち処理とカウンターを回収する。

完了条件: 先頭が停止してもメモリが投稿数に比例して無制限に増えない。
「原文fallbackなら上限対象外」という抜け道をなくす。

### FIX-06: タイムアウトがDB操作・executor待ちを覆っていない

根拠: `TranslationService.translateOnWorker()` はキャッシュread後にproviderの
futureへtimeoutを適用し、結果確定前のcache writeも同期実行する。
MySQLのSQLにはこの処理期限に対応するquery timeoutがない。
100ms設定・cache getをLatchで保留するローカルモックで、400ms後もfutureが未完了、
cache解放後に初めてTRANSLATEDになることを確認した。外部API呼び出しは0回。
JShellは終了時に環境のPreferences保存エラーを出したが、この観測値は取得済み。

- [x] executor待ち・cache get/put/remove・providerを含むend-to-end期限を定義する。
- [x] 期限切れで原文fallbackを確定し、遅い結果で二重配信しないようにする。
- [x] DB・provider待ちを含め呼び出し側に有限の期限を適用する。
- [x] 成功翻訳のcache write待ちで配信を止めない。
- [x] DB read/write停止、executor滞留のモックテストを追加する。

完了条件: DB障害でも設定した処理期限内に原文が返り、後続処理・shutdownが詰まらない。
制約: JDBC driverがinterrupt/cancelを無視する場合、呼び出し側の期限後も基底workerの停止は保証できない。
実MySQL/MariaDBのsocket切断・停止動作はVERIFY-02で別途確認が必要。

### FIX-07: 期限切れの無条件DELETEが新しいキャッシュ行を消す

根拠: TTL判定は `cache.get()` の後に行い、古い場合はキーだけで `remove()` する。
共有MySQLではAが古い行を読んだ後、Bが再翻訳して行を更新し、その後Aが削除すると
Bの新しい結果・一致確認回数も消える。MySQLのupsert自体がatomicでもこの競合は残る。

- [x] 2クライアントのread / refresh / remove順序を固定して競合を再現する。
- [x] 観測した世代・時刻等に一致する行だけ削除する条件付き削除へ変更する。
- [x] キャッシュ契約・SQLite・メモリ実装を変更に合わせて確認する。

完了条件: 古い観測による削除が他Paperの新しい翻訳結果を失わせない。

### FIX-08: 共有DBの同時マイグレーション競合

根拠: `MySqlTranslationCache.ensureMatchingSuccessesColumn()` は列存在をSELECTし、
なければALTERする。2台が同時に「なし」を観測すると片方のALTERが重複列で失敗する。
初期化失敗はメモリキャッシュへのfallbackとなり、そのPaperが共有DBを使わなくなる。
新規テーブルには列が最初からあるため、対象は旧スキーマからの移行時。

- [x] 旧列なしschemaへの複数クライアント同時移行を競合モックでテストする。
- [x] 重複列競合を期待schemaの再検証で安全に扱う。
- [x] 実DB不良と移行競合を区別できるよう診断する。

完了条件: 同時更新でも全Paperが共有キャッシュへ接続し、単なる移行競合でメモリへ退避しない。

### FIX-09: provider/model名が同じ別endpointの結果が混ざる

根拠: `TranslationProfile` とcache keyはprovider / model / promptを含むがendpointを含まない。
OpenAI互換やOllamaのbase-urlだけを切り替えても旧結果を再利用する。
異なるendpointで同じmodel名を使うPaperがDBを共有する場合も分離できない。

- [x] 同じprovider/modelでendpointだけが異なる2設定の衝突をテストする。
- [x] 秘密情報を含まないendpoint cache namespaceを導入する。
- [x] namespace変更により旧結果と分離し、同一設定の共有再利用を維持する。
- [x] URL内の資格情報・query tokenをDBキーや診断ログへ露出させない。

完了条件: 異なる翻訳サービスの結果を誤って再利用せず、同一設定の共有は維持する。

### FIX-12: network-edgeで本文なし `/tell <remote-player>` を維持する

根拠: standalone版では相手を設定して `/reply` に続けられる一方、network-edgeは空本文要求を拒否していた。
APIのprivate-message requestとVelocity側処理を揃え、プロトコルwireを16へ更新した。

- [x] 本文なし要求を受理してreply相手だけを設定する。
- [x] Paper/Velocityのcodec、authority経路、権限検査を回帰テストする。
- [x] wire不一致の混在を防ぐバージョンと更新順を文書化する。

### FIX-13: logoutでtell/replyのセッション状態を消す

根拠: UUIDベースのprivate reply mapがlogout後も残り、再接続後の別セッションに古い返信先が残る可能性があった。

- [x] logoutしたユーザーのreply状態と、他者側に残る逆参照を削除する。
- [x] PaperローカルlogoutとネットワークQUITの両方でクリーンアップする。
- [x] 双方のセッション状態を検証する回帰テストを追加する。

### FIX-14: OpenAI推論モデルと互換endpointのrequest形式を揃える

根拠: OpenAIの現行推論モデルでは従来の`max_tokens`やsystem roleが利用できない場合がある。
OpenAIと汎用OpenAI-compatible endpointで出力上限フィールドを選択できるようにした。

- [x] OpenAI標準経路で`max_completion_tokens`と対応roleを用いる。
- [x] 互換endpoint用に`max_tokens` / `max_completion_tokens`を設定可能にする。
- [x] HTTPモックでJSON requestとモデル互換設定を検証する。

注意: 実APIでのモデル・アカウント別対応は実APIキーを用いたVERIFY-02で確認する。

### FIX-15: 失敗したBridge需要更新で古いsnapshotを残さない

根拠: BridgeがDiscord mappingを再設定した後、新しいLunaChat channel IDが未登録だと
LunaChatが需要更新全体を拒否する。Bridge設定自体は新値になっている一方、外部翻訳需要は
以前のsnapshotのまま残り、古いDiscord mappingに対する不要翻訳が続く可能性がある。

- [x] 需要更新失敗時、同じintegration IDの空snapshotをbest-effortで登録して旧需要を解除する。
- [x] LunaChat APIの登録拒否をモックし、古い需要を解除する回帰テストを追加する。
- [x] Bridge製品バージョンを`0.3.0-beta.38`へ上げ、生成JAR名とmetadataを確認する。

完了条件: 再設定に失敗したとき旧チャンネル向け外部翻訳需要が残らず、元投稿の通常Bridge配信は維持される。

## VERIFY-01: 移行・制限・コマンドの回帰検証

自動テストでは旧翻訳config移行、コマンド権限・ignore/tell、外部需要契約、翻訳キュー、provider応答を検証済み。
以下のチェックリストのうち、設定を実際のPaper/Velocityへ投入する項目や利用者クライアントでの表示確認は未実施。

追加確認では、network-edgeの `/tell <remote-player>` が本文なしの要求を
拒否する一方、standaloneの同じコマンドは会話相手を設定してreplyを使える。
コマンドヘルプにも本文は任意と記載されているため、FIX-12で挙動を揃える。

- [ ] 翻訳開発前のconfigをそのまま読み、翻訳OFFで従来チャットが動くことを確認する。
- [ ] 翻訳項目の追加、環境変数、許可言語en/ja、モデル指定の最小移行手順を検証する。
- [ ] Paper / Velocity同時更新が必要であることと、旧wire混在時の拒否を確認する。
- [ ] `/lc admin translate all on`、個別ON/OFF、locale、ignore、admin ignore/unignoreを確認する。
- [ ] 設定が全Paperへ共有され、Velocity再起動後も保持されることを確認する。
- [ ] tell/replyのオンライン候補、logout直後、可視性、無視設定、権限を確認する。
- [ ] AdvancedBanNeoのmuteユーザーが発言してもプロトコルエラーで切断されないことを確認する。
- [ ] rate limit、timeout、429、provider障害、過負荷時に原文が届き、失敗結果がキャッシュされないことを確認する。
- [ ] 短文の2回一致によるキャッシュ確認、期限切れ、永久保存、SQLite/MySQL/MariaDBを確認する。
- [ ] 主要providerの設定・HTTP形式を確認し、実接続未検証の組み合わせを明記する。
- [ ] URL・保護文字列・翻訳前の灰色表示・Japanizeとの二重表示を確認する。

注意: 30回/分はPaperごとのtoken bucketで、ネットワーク共通の金額・日次上限ではない。
再起動で枠が戻り、`expire-after-days: -1`では容量evictionも無効になる。
これらは仕様上の運用注意で、修正タスクと混同しない。

## VERIFY-02: 検証環境と統合テスト

現時点ではビルドとunit/mock testsのみ。ゲームクライアント接続を伴う実機統合試験は未実施。
読み取り確認では `mc_server_test/local-runs/2026-10-03/velocity` の検証セットが稼働中で、
Velocity `28577`・Paper側 `28565` / `28566` がlistenしていた。利用中の可能性を優先し、jar差替え・再起動はしていない。

- [ ] 検証用1セットの実行プロセス・作業ディレクトリ・listenポートを特定する。
- [ ] VelocityログのLuckPerms H2 DBロック原因を確認し、正常起動状態へ整える。
- [ ] LunaChat / Bridgeのjar、製品/API/wireの組み合わせを記録する。
- [ ] 英語→Discord日本語補足、日本語→Discord原文、Discord→各言語受信をテストする。
- [ ] 同言語のみ、Bridge未対応チャンネル、Paper無人、再接続・再起動も確認する。
- [ ] テストアカウントのみで実施し、API呼び出し回数と結果・投稿IDで追跡する。
- [ ] 試験キーと本番キーを分離し、共有済みキーの交換・旧キー失効を運用担当が確認する。

## RELEASE-01: Git・成果物・出荷判定

- [x] LunaChat / LunaBridgeをローカルコミットし、製品/API/wireの変更要否を確認する。
- [x] `mvn -o verify`とBridge Gradle buildを実施し、テスト結果を記録する。
- [x] 秘密情報パターンをソース・設定で検索し、ヒットがないことを確認する。
- [ ] push権限・対象branchを確認してremoteへ反映し、remote SHAとの一致を確認する。
- [ ] 配布jarのバージョン・チェックサム・対応するコミットを記録する。
- [ ] 本番のバックアップ、同時更新、APIキー設定、ロールバック手順を整える。
- [ ] FIX-01〜15とVERIFY-01/02の完了・残課題を確認して出荷判断する。

ローカルcommit: LunaChat `1e2d68d`、LunaBridge `f8e2b6e`（需要通知）、`b21349f`（FIX-15）。監査記録更新は別commit。pushしていない。
今回のLunaChat自動検証は281件中280件成功、失敗0、Gemini実APIテスト1件skip。
LunaBridgeの `./gradlew clean test assemble --rerun-tasks` は71件成功、BUILD SUCCESSFUL。
いずれも本番移行・実機統合・実MySQL/MariaDB・全provider実接続の成功を証明するものではない。
