# Velocity翻訳集約 移行プラン

作成日: 2026-10-05  
対象: LunaChat network mode (Paper edge + Velocity authority)、LunaBridge API連携  
目的: 翻訳プロバイダー呼び出し・翻訳判断・レート制限・翻訳結果キャッシュをVelocityに集約し、Paper間とDiscord/API経由で共通化する。

## 結論

ネットワーク構成では、翻訳実行をVelocityへ集約する。PaperはBukkitのチャットイベントで確定するローカル受信者・フィルター結果を保ち、翻訳要求をVelocityへ送る。Velocityは受信者のUUID・言語設定・オンラインlocale・翻訳ON/OFF、許可言語、外部翻訳需要を検証したうえで翻訳結果を返す。Paperは既存のチャット表示・クリックイベント・色付けと受信順序の責務を維持する。

したがって「翻訳機能をVelocityへ移す」は、プロバイダー/API・cache read/write・翻訳上限/レート制限・自動言語判定・translation phrase参照をVelocityに一本化する意味とする。Paperは翻訳候補を作るために必要なローカル受信者集合を提示し、返却された翻訳を画面へ表示するだけにする。LunaBridgeは翻訳APIや翻訳キャッシュを持たず、従来どおりIntegration APIを通じてメッセージと翻訳需要を受け渡す。

## 現状と設計上の制約

- `TranslationService`、`TranslationCache`など中核は`lunachat-core`にあるが、provider実装とSQLite/MySQLキャッシュ実装はPaper成果物側に置かれている。Velocity成果物には現在それらの依存がない。
- 通常チャットはPaperでフィルターと受信者選択を行い、Paperが各ローカル受信者向け翻訳・描画をする。クロスサーバー表示でも、受信側Paperが個々の受信者を知っている。
- Velocityにはネットワーク共通の翻訳ON/OFFと言語overrideが永続化されている。未指定のオンラインプレイヤーlocaleはVelocity APIから参照可能。ただし、Paperイベントでプラグインが変更したrecipient集合やhide/ignore/channel/range等の最終対象者判定をVelocityだけで完全再現できるとは限らない。
- 着手時wireは16だったため、このブランチでは翻訳RPCを加えてwire 17に更新する。Paper/Velocityを同時更新し、wire 16以下のpeerは拒否する。
- 現行のSQLite/MySQL cacheはキャッシュ全件をJava heapに載せず、DBを直接参照する。DB初期化失敗時は無制限になり得るin-memory fallbackがある。`expire-after-days: -1`はDBの容量evictionも止めるため、永続DBは無制限に増える。

## 目標アーキテクチャ

```text
Paper edge
  Bukkit filtering / eligible local recipients / formatting / rendering
       │ authenticated, bounded translation RPC (wire 17)
       ▼
Velocity LunaChat
  target language + preference validation → TranslationService
  provider → DB cache (SQLite on proxy or MariaDB/MySQL)
       │ translation result/status
       └──────────────────────────────────────────► Paper renders once

LunaBridge ── Integration API / external-demand signal ──► Velocity LunaChat
                         (no provider calls or cache ownership)
```

Paperは対象UUID、またはそのUUIDから導出した許可言語ごとの要求を送る。どちらの形式にするかは実装前の契約タスクで確定する。UUID形式ならVelocity側でオンライン状態・接続先Paper・翻訳opt-out・locale override/effective localeを検証できる。言語集約形式ならpayloadが小さい一方、Velocityは対象者単位のopt-out/移動競合を再検証できないため、各言語の需要元を安全に証明する設計が必要。

翻訳結果を含む画面表示はPaperで一度だけ行う。原文だけの早期表示と翻訳済みの二重表示はしない。既存のPaper `DeliverySlot`順序保証を維持し、翻訳失敗・timeout・未対応言語・DB障害では原文だけを表示する。独立したstandalone Paper modeでは既存のPaper内翻訳を維持し、Velocityを必要条件にしない。

### DBとメモリ

- DBを翻訳結果の唯一のcache sourceとし、最初の移行ではL1メモリ結果cacheを無効にする（上限0）。同一要求のin-flight集約mapは一時的重複排除であり、結果cacheとは区別し、request deadlineとexecutor queueで有界にする。
- デフォルトはVelocity data directory内のSQLite。単一proxyが全Paperから共有できる。MariaDB/MySQLは複数proxy/運用DBを使う場合に選択可能にする。
- 将来L1を足す場合は`memory-cache.maximum-size`をDBの保存日数・保存件数から独立させる。`0`で無効、正値でLRU上限。`expire-after-days: -1`でもメモリ上限は残す。
- `-1`は永続DBの期限・容量evictionを無効にする指定とし、ディスク無制限増加の注意をconfig/docsに明記する。DB障害時に無制限メモリへfallbackしない。
- キャッシュDBが利用不能なときにproviderへ素通しすると、同じ文章が繰り返し課金され得る。既定は翻訳を一時停止して原文を返す（DB障害中はproviderを呼ばない）。管理者statusにはDB可用性、fallback状態、最後のエラー分類を秘密情報なしで示す。
- DB操作はVelocity event/main thread上で行わず、bounded translation workerだけで行う。DB lookup/writeにも有限timeoutを設ける。SQLite接続直列化、MySQL pool上限・競合upsert・evictionコストを負荷試験する。

## 10の作業パッケージ

同じファイルを複数担当が同時編集しないよう、WP-0で契約を凍結してから担当を分ける。WP-1〜WP-3とWP-4は並行可能。Paper adapter、外部連携、管理設定はその契約後に着手する。

| WP | 内容 / 成果物 | 主な依存 | 完了条件 |
| --- | --- | --- | --- |
| 0. 配信・RPC契約 | 受信者UUID/許可言語のどちらをRPCに載せるか、requestId/messageId、timeout、重複・stale response、target localeの権威、wire更新方針をADRにする | なし | source/local/remote/Discordのsequence diagramとpayload上限がレビュー済み |
| 1. 共通翻訳runtime | provider factory、Gemini/DeepL/Google/OpenAI互換providerをPaper専用sourceから共通runtime moduleへ移す | WP-0 | Paper standaloneとVelocityで同じprovider契約・モデル設定・URL保護テストが通る |
| 2. DB cache module | SQLite/MySQL/MariaDB adapterとschemaを再利用可能なmoduleへ分離。DB-only、有限query timeout、schema version、optional bounded L1を実装 | WP-0 | Paper単体テストが維持され、Velocityからcacheを直接注入できる。DB初期化失敗で無制限heapに落ちない |
| 3. Velocity translation lifecycle | Velocity専用translation config、環境変数secret、provider/runtime起動・shutdown、bounded executor、共通RPM/日次制限、statusを実装 | WP-1, WP-2 | APIキーがVelocity環境にのみ必要。起動/停止・reload失敗が安全でoriginal deliveryは維持 |
| 4. wire 17 RPC | size-bounded/authenticated `TRANSLATION_REQUEST/RESULT` (必要ならCANCEL) codec、request correlation、deadline、source node/online player検証を追加 | WP-0 | malformed/oversize/replay/unknown response/old wireをfail-closedで拒否。全codec/version metadata test更新 |
| 5. Paper RPC client | `PaperTranslationDispatcher`からprovider/DBを外し、Velocity client RPCへ置換。recipient scope・language demandだけを集約して投げる | WP-4 | PaperはAPI key/provider不要。RPC timeout/queue full時は1回だけ原文描画し、DeliverySlot順序を維持 |
| 6. chat rendering integration | 通常/global/channel chat、クロスPaper、Japanize、color/token/URL保護、翻訳(original)のグレー表示をRPC結果と接続 | WP-5 | 1投稿1表示、target languageごとに翻訳1回、URL/クリック先保持、送信者echo/ignore/非表示が回帰しない |
| 7. Discord/API integration | LunaBridge external demandとAPI source-language overloadをVelocity translation serviceへ接続。空/曖昧sourceは再利用可能なlocal detectorで保守判定 | WP-3, WP-4 | Bridge API/binary contractを壊さず、需要なしでは呼ばず、accepted contextに翻訳variantを一度だけ載せる |
| 8. config・設定移行 | Paper翻訳設定からVelocity configへのmigration guide/validator、secret移動手順、phrasebook移行、既存SQLite cache import/skip判断、admin status/permissionsを追加 | WP-1〜WP-3 | 旧Paper設定で誤って各PaperがAPIを呼ばない。DB/credential未設定の原因がsecretなしで可視。既存ユーザー設定は維持 |
| 9. test・運用・rollout | unit/contract/network E2E、DB障害/負荷/再起動、metrics・logs・runbook、mc_server_test実機手順を完成 | WP-1〜WP-8 | 2+ Paper・2言語・Discord/APIを含むE2E、API call count、duplicate count、DB latency/errorが確認可能 |

## 実施順とリリースゲート

1. **設計ゲート (WP-0)**: local recipient scopeとVelocity側locale/preference lookupを決定。特に通常チャットではPaperがrecipient選択後に翻訳しているため、Velocity RPC待ちがBukkitの非同期chat eventや他プラグインevent順序に与える影響を確認する。同期waitは禁止。
2. **基盤 (WP-1〜WP-4)**: service/provider/storeをモジュール境界に配置し、DB-onlyとRPCを別テスト可能にする。wireは現行16から17へ変更し、`NetworkProtocol`, channel metadata, previous channel reject list, version docs/testsを一括更新する。混在wireはサポートしない。
3. **Paper接続 (WP-5〜WP-6)**: 通常チャット、チャンネルチャット、network remote deliveryを一度に切り替える。Paperは外部HTTP/DB secretを要求しない。翻訳不能時は原文deliveryへ戻るが、原文/訳文を二重で送らない。
4. **外部経路 (WP-7)**: LunaBridgeのAPI契約は原則変更せず、existing source-language overloadとtranslation-demand signalを利用する。Discord→Minecraftの自動source detectionはVelocity側のみ。Minecraft→Discordのtarget variantはdemandがあるチャンネルだけ事前計算する。
5. **移行・rollout (WP-8〜WP-9)**: configを先にVelocityへ用意し、secretをVelocity process envへ配置、DB schemaを初期化、全Paper/Velocityを同一ビルドで更新する。wire 16のPaperを残さない。canaryに2 Paper・テストアカウントを使い、provider呼出数/表示回数/DB hitとmissを確認してから全体適用する。

既存PaperごとのSQLite cache importは移行前に実装可否を判断する。複数DBで同じcache keyの訳文が異なる場合、確認回数を単純加算しない。最新版候補を`matching_successes=1`で再検証するなど、誤訳を即cache採用しない統合規則を決める。importをしない場合は「初回cache coldで一時的にAPI呼び出しが増える」ことを明示する。原DBファイルは検証後もbackupとして保持する。

## 互換性・安全性・コスト要件

- Paper/Velocityのwire 17は同時配布・同時導入。API `publishExternal`と`AcceptedMessageContext`の旧利用側は維持し、LunaBridgeにprovider SDK/DB driver/secretを要求しない。
- 言語ごとの既存表示設定（client locale default、`/lc locale` override、translation on/off、allowed-languages）を維持。翻訳ON/OFFや同一言語・recipientなし・phrase hit/cache hitではproviderを呼ばない。
- request payloadは文字数、target数、recipient数、期限を制限する。受信結果は同じrequestId/messageIdへ一度だけ適用し、ログに本文・API key・provider response本文を出さない。
- rate limitはPaperごとでなくVelocityのnetwork-wide bucketとし、provider別に設定可能にする。最低限RPM・同時実行・queue上限・最大入力/出力を制御し、API failure/circuit open/DB downで原文を保持する。
- DB-onlyでDB down時にproviderへ抜ける経路を禁止する。キャッシュのread/write failure、provider success後のDB write failure、timeout、restartでの再課金挙動を個別に検証する。
- Memory cacheは初期値0。オンにする場合も`maximum-size`はDB lifetimeから独立し、heap/eviction metricを表示する。永久DB保存は明示的なdisk容量・backup・purge運用を必要とする。

## 必須テスト

- Unit/contract: provider model/config、secret不在・ログredaction、DB-only、cache confirmation count=2、`-1`永続保存と独立したmemory limit、遅延/停止DB、DB down中はAPIを呼ばない、global RPM、in-flight dedup、queue overflow、timeout/cancel。
- Protocol: wire 17 request/result codec、上限超過/不正UUID/未知言語/他node対象UUID/stale response/重複結果/再接続後の遅延結果、旧wire拒否。
- Paper regression: local recipients変更、hide/ignore/admin-ignore、翻訳off、言語override/client locale、同一言語、Japanize、style、URL/link、1件だけ表示、順序保証。
- Cross-server E2E: 2 Paper以上、英語/日本語混在、同じ文章・同じtargetのprovider呼び出しがネットワーク全体で1回、別localeは各1回、再起動後DB hit、Paper client locale変更/移動時に誤targetへ出さない。
- Bridge/API E2E: Discord demandあり/なし、source languageあり/空/曖昧、accepted context variant、同一external publish retry、Discord loop防止、Paper側APIキーなし。
- Operations: Velocity停止/再起動中、Paper reconnect/cold backend、DB lock/credential失効、provider 429/5xx/timeout、executor飽和で原文だけが順序どおり一度表示されること。

既存の主要fixtureは`integration-tests/network-translation-e2e.js`と`integration-tests/network-bridge-api-e2e.js`。unit regression対象は`TranslationServiceTest`、`SqliteTranslationCacheTest`、`PaperTranslationDispatcherTest`、`VelocityNetworkAuthority`/codec/preferencesの各テスト。

## 未決事項

1. RPC requestに受信者UUID一覧を載せるか、Paperで許可言語に集約した需要を載せるか（推奨: UUID一覧。Velocityでlocale/preference/移動状態を検証できる。packet sizeを実測して必要なら言語集約とする）。
2. 翻訳を待つ期限と、timeout時の原文表示を通常チャット・Discord外部投稿で別々に何秒とするか。
3. cache DBをローカルSQLiteで開始するか、初回から既存MariaDB/MySQLに集約するか。単一Velocity前提ならSQLiteを既定とする。
4. 各Paperの既存SQLite cacheを統合するimporterを実装するか、空cacheで始めて旧DBをbackup保管するか。
5. standalone Paperの翻訳は互換維持として残すか、network-only移行後に共通サービスへも接続するか。

この文書を実装基準とし、WP-0は「PaperがBukkit確定受信者UUIDを送る」「Velocityがlocale/preference/allowlistを再検証」「チャットRPC待ちは5秒で原文へ戻る」と確定した。RPC payloadは本文4096 code pointまで、単一recipientまたはexternal-demand channel単位。実装はブランチ `c/velocity-translation-migration` で進行中。

## ブランチ実装の進捗

- [x] WP-0: UUID recipientを採用し、外部翻訳はstable channel ID + target languageで検証。Paper応答期限は5秒、request/resultはwire 17。
- [x] WP-1: Gemini / DeepL / Google / OpenAI / DeepSeek / Ollama / OpenAI-compatible providerをPaper依存から共有translation moduleへ移動。
- [x] WP-2: SQLiteとMariaDB/MySQL cache実装を共有moduleへ移動。network modeはDB-only、memory result cache=0、DBエラー後はproviderを閉塞。
- [x] WP-3: Velocity専用`translation.properties`、env secret、provider/service lifecycle、共通RPM・executor上限・statusを追加。
- [x] WP-4: 認証wire 17 translation request/resultとphrasebook management codecを実装。Paper/Velocityともwire 16以下を拒否。
- [x] WP-5/WP-6: Paper network edge RPC、Bukkit受信者・表示順維持、stale locale/backend結果の破棄、原文のみ一度表示を接続。
- [x] WP-7: LunaBridgeのexternal demandがあるchannel/targetだけを翻訳し、空sourceは再利用可能な英語/日本語detectorで判定。Bridge API契約は変更なし。
- [x] WP-8: 既存設定の対応表、phrasebook一括import、共有Velocity phrase store、運用移行ガイドを追加。既存Paper DB cacheはbackup保持・cold startとし自動mergeしない。
- [ ] WP-9: codec/cache/store unit回帰とPaper/Velocity compileは実施。2+ Paper実機、provider呼出数、Discord/API、DB障害下のnetwork E2Eは`mc_server_test`でリリース前に実施する。
