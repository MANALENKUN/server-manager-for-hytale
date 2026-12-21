# Server Manager for Hytale

> Unofficial lightweight multi-server fleet manager for Hytale dedicated servers.
> Recommended GitHub repository slug: `server-manager-for-hytale`
>
> *Unofficial community tool. Not affiliated with, endorsed, or sponsored by Hypixel Studios. Hytale is a trademark of Hypixel Studios.*

外部ライブラリ不要（Zero-Dependency）の Java 25 製 Hytale 専用サーバー管理ツールです。フラットなダーク UI を備え、コンパクトなフローティングドックと展開可能なマルチタブ／同時マルチペインの SSE ログコンソールを切り替えながら複数サーバーを一括管理できます。

> **English Summary:** A zero-dependency Java 25 multi-server fleet manager for Hytale dedicated servers with a flat dark UI. Switch between a compact floating dock and an expanded multi-tab / multi-pane live SSE log console, monitor RAM and CPU% telemetry in real time, complete OAuth device authentication with an in-app assistant, and provision new server instances in one click using hardlinks.

## 主な機能

- **コンパクトドック & 展開パネル**: 常駐しやすいフローティングドックと、複数サーバーを同時に見渡せる管理パネルを切り替え可能。
- **リアルタイム SSE ログコンソール**: タブ切り替え・同時マルチペイン表示に対応し、コマンド送信やログ追跡をブラウザ UI 上で完結。
- **ライブテレメトリ**: 各サーバーの稼働状態、RAM 使用量、CPU 使用率（%）を継続的に監視。
- **OAuth デバイス認証アシスタント**: Hytale サーバーのデバイス認証フローを UI からスムーズに補助。
- **ワンクリック新規サーバー作成**: ハードリンクを活用した高速なプロビジョニングでディスク容量を節約しながらインスタンスを増設。
- **サーバー設定・起動引数の UI 編集**: 「サーバー設定」タブおよび編集モーダルから、サーバーごとの Java 実行ファイルパス（インストール済み JDK の自動検出対応）・RAM・JVM 引数・サーバー追加引数・`--allow-op` トグル、および各サーバーフォルダ内の `config.json`（フォーム編集／JSON 直接編集）を編集可能。
- **クラッシュ時自動再起動 ＆ 一括・スケジュール再起動**: 異常終了時の自動復旧（待機秒数・連続クラッシュ停止上限つき）、稼働中／更新待ちサーバーの一括再起動（同時または順次ディレイ）、毎日定時・一定間隔のスケジュール再起動（事前通知コマンド・カウントダウン中のスキップ対応）を搭載。
- **カスタムウィンドウ / アプリタイトル**: サイドバー右上の歯車ボタン（管理ツール設定）からアプリ・ウィンドウタイトルを自由に変更でき、`manager_settings.json` へ永続化。ブラウザ／Edge タイトルバー・サイドバー上部・タスクトレイツールチップに即時反映。
- **別パソコンからのリモートアクセス（パスキー認証 ＆ 現地承認登録）**: 現地専用管理ポート（`127.0.0.1:18760`）とは分離された内蔵 HTTPS リモートポート（既定 `18761`・無効）を有効化すると、LAN 内などの別パソコンからブラウザでサーバー監視・操作が可能。未認証時は全 API／UI を遮断し、新規端末の登録には現地パソコン UI で発行したワンタイムコード（3〜10分有効・1回使い切り）が必須。WebAuthn パスキー（ES256/RS256）および非対応環境向けの代替パスコード（PBKDF2）認証に対応。
- **システムトレイ & シングルインスタンス制御**: 多重起動時は既存プロセスを検出して UI を再表示し、`127.0.0.1` にのみバインドしてローカル完結で動作。

## 動作要件

- **JDK 25**（`java`、`javac`、`jar` が `PATH` に通っていること）
- **Microsoft Edge**（アプリモード起動用。任意のモダンブラウザから `http://127.0.0.1:18760` にアクセスしても利用可能）
- Windows 環境での利用を想定（サーバー実行・トレイアイコン・Edge アプリウィンドウ連携）

## ビルドと起動

```powershell
# 1. コンパイル & ServerManager.jar の生成（--release 25 / -Werror）
.\build_manager.ps1

# 2. 起動（未ビルドの場合は自動で build_manager.ps1 を実行）
.\launch_manager.bat
```

直接 JAR を起動する場合:

```powershell
javaw -jar ServerManager.jar
```

バックグラウンドやヘッドレス環境で起動する場合は CLI オプションを使用してください。

## CLI オプション

| オプション | デフォルト | 説明 |
| --- | --- | --- |
| `--port <number>` | `18760` | ローカル HTTP / SSE サーバーの待受ポート（`127.0.0.1`） |
| `--no-browser` | `false` | 起動時に Edge アプリウィンドウを自動で開かない（トレイ常駐も無効化） |
| `--no-tray` | `false` | システムトレイアイコンを作成しない |
| `--home <path>` | 自動検出 | `web/` および `servers.json` が置かれたホームディレクトリを指定 |

## 設定（`servers.json`）

`servers.json.example` をコピーして `servers.json` を作成し、管理対象サーバーを定義します。各サーバーフォルダは、`--home` の親ディレクトリ直下の相対フォルダ名で参照されます。

```json
{
  "servers": [
    {
      "id": "default-world",
      "name": "DefaultWorld",
      "category": "Default",
      "groupKey": "default",
      "folder": "DefaultWorld",
      "port": 5520,
      "minRamMb": 4096,
      "maxRamMb": 4096,
      "profile": "default",
      "accent": "#38BDF8"
    },
    {
      "id": "sub-world",
      "name": "SubWorld",
      "category": "SubWorld",
      "groupKey": "sub",
      "folder": "SubWorld",
      "port": 5521,
      "minRamMb": 3072,
      "maxRamMb": 3072,
      "profile": "custom",
      "accent": "#22C55E"
    }
  ]
}
```

### フィールド一覧

| キー | 型 | デフォルト | 説明 |
| --- | --- | --- | --- |
| `id` | string | `""` | サーバーの一意識別子 |
| `name` | string | `""` | UI 上の表示名 |
| `category` | string | `"その他"` | グループ表示用カテゴリ名 |
| `groupKey` | string | カテゴリから自動生成 | 同一カテゴリをまとめる内部キー（`default`, `sub`, `lobby` など） |
| `folder` | string | `""` | 親ディレクトリ直下のサーバーフォルダ名 |
| `port` | number | `5520` | Hytale サーバーが使用するポート番号 |
| `minRamMb` | number | `maxRamMb` | JVM 最小ヒープサイズ（MB） |
| `maxRamMb` | number | `3072` | JVM 最大ヒープサイズ（MB） |
| `profile` | string | `"custom"` | サーバープロファイル（`default` / `lobby` / `survival` / `arena` / `custom` など任意の英小文字スラッグ） |
| `accent` | string | プロファイルに応じた色 | UI アクセントカラー（16 進カラーコード） |
| `javaPath` | string | `""`（既定 JDK） | サーバー別に指定する `java.exe`（または JDK ホーム）パス |
| `jvmArgs` | string | `""` | `-jar` より前に渡す追加 JVM 引数 |
| `serverArgs` | string | `""` | `HytaleServer.jar` に渡す追加サーバー引数 |
| `allowOp` | boolean | `true` | `--allow-op` フラグを自動付与するかどうか |
| `autoRestart` | boolean | `false` | 異常終了（クラッシュ）時に自動再起動するかどうか |
| `autoRestartDelaySec` | number | `5` | クラッシュ検出から自動再起動までの待機秒数（`1`〜`300`） |
| `autoRestartMaxRetries` | number | `3` | 10 分以内の連続クラッシュ時に自動再起動を停止する上限回数（`0` で無制限） |

## 任意設定（`manager_settings.json` / `manager_config.json`）

UI の「管理ツール設定」モーダル（`GET/POST /api/settings`）から変更したタイトル、および「一括・スケジュール再起動」モーダル（`/api/schedules`）で登録した定期再起動スケジュールは `manager_settings.json` に自動保存されます。

カスタム Mod のビルドボタン連携、共有アセット JAR／パック配置、クイックコマンドのカスタマイズを行いたい場合は、`servers.json` と同じディレクトリに `manager_config.json` を配置できます（未配置でも標準の Hytale サーバー管理機能はすべて動作します）。

| キー | 型 | デフォルト | 説明 |
| --- | --- | --- | --- |
| `appTitle` | string | `"Server Manager for Hytale"` | ウィンドウ・サイドバー・タスクトレイ表示タイトル（`manager_settings.json` 優先） |
| `sourceFolder` | string | `""`（自動検出） | プロビジョニング時のコピー元サーバーフォルダ名 |
| `modDir` | string | `""`（無効） | Mod プロジェクトディレクトリ（`build.ps1` 等を配置） |
| `buildScript` | string | `"build.ps1"` | `modDir` 内のビルドスクリプト名 |
| `buildLabel` | string | `"Mod ビルド"` | サイドバーのビルドボタン表示ラベル |
| `serverNamePrefix` | string | `""` | 新規作成時の `config.json` `ServerName` / `MOTD` 接頭辞 |
| `sharedAssetsJar` | string | `""` | 全サーバーへ共有配置するアセット JAR 名 |
| `sharedPacks` | string[] | `[]` | 全サーバーへ共有配置するパック（`.zip` 等）のファイル名一覧 |
| `profileJars` | object | `{}` | プロファイル名 → プラグイン JAR 名のマップ |
| `legacyRemoveJars` | string[] | `[]` | 起動・セットアップ時に `mods/` から自動削除する旧 JAR 名 |
| `quickCommands` | string[] | `["/auth login device", "/auth status", "/help", "/stop"]` | コンソール下部のクイックコマンドチップ一覧 |

## ディレクトリ構成

- `src/dev/hsm/manager/` — Java 25 バックエンド（HTTP/SSE サーバー、プロセス管理、プロビジョナー、設定読込、トレイ制御）
- `web/` — フロントエンド UI（`index.html`, `style.css`, `app.js`, `auth.html`, `auth.css`, `auth.js`）
- `servers.json.example` — 管理対象サーバー定義のテンプレート
- `servers.json` — ローカルの管理対象サーバー定義（`.gitignore` 対象）
- `manager_settings.json` — UI から変更した設定（`appTitle` など、`.gitignore` 対象）
- `manager_config.json` — 任意の Mod／ビルド連携設定（`.gitignore` 対象）
- `remote_auth.json` / `remote_tls.p12` / `remote_tls.cer` — リモート端末認証情報と自己署名 TLS 証明書（`.gitignore` 対象）
- `build_manager.ps1` — ビルドスクリプト
- `launch_manager.bat` — 起動スクリプト
- `LICENSE` — Apache License 2.0 ライセンス全文

## 注意事項

- `edge_profile/`（Edge アプリウィンドウのプロファイルキャッシュ・セッション情報）、`servers.json`、`manager_settings.json`、`manager_config.json`、`remote_auth.json`、`remote_tls.*`、およびビルド済み JAR ファイルは `.gitignore` で除外されています。
- リポジトリを公開する前に、`servers.json.example` を元に環境固有の設定が混入していないことを確認してください。

## ライセンス / License

Copyright 2026 MANALENKUN

Licensed under the **Apache License, Version 2.0**. See [LICENSE](LICENSE) for the full license text.

## 免責事項 / Disclaimer

*Unofficial community tool. Not affiliated with, endorsed, or sponsored by Hypixel Studios. Hytale is a trademark of Hypixel Studios.*
