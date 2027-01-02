# レビューの記録

## 2026-12-03 全体のレビューとデバッグ

- 観点: 技術的な正しさ（MyBatis 3.5.14 が組み立てる SQL との突き合わせ）、壊れた入力への強さ、日本語の表記、横展開
- 範囲: `src/main` の全体、`src/dist` の bat、`build.bat`、`README.md`、`src/test`。MyBatis 3.5.14 で実際に SQL を組み立てる比較用のプログラムを別に作り、mapper XML とアノテーションと Provider の 53 文で突き合わせた。画面は警告の一覧だけを確かめた（`app.js` と `app.css` の作りは対象外）。大きなプロジェクトでの速度と、JSqlParser の中の動きは対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 13 件。12 件を直した（76008c9）。1 件は直さない（理由: `<trim>` の取り除きで先頭のコメントを読み飛ばすのは、条件をコメントで残した SQL を正しく扱うためで、コメントの無い SQL の結果は MyBatis と同じ）
  - `<set>` が先頭のカンマを取り除かなかった
  - `<script>` の中の `<include>` は MyBatis では使えないのに、使えると書いていた。警告と注意を出すようにし、README を直した
  - 入れ子の include を参照元の `<sql>` の namespace でも探していた。MyBatis では見つからずエラーになるので、警告を出すようにした
  - 1 つの文やファイルで例外が起きると、読み込みの全体が止まった
  - Provider の `method` を省いたときに、MyBatis が探さない名前のメソッドを、利用者に知らせないまま使っていた。注意を出すようにした
  - Provider で `String.join` に `List.of` などで並べた値を渡すと、値が空になった
  - `new StringBuilder().append(...).append(...)` のように変数に入れずにつなげた append を読めなかった
  - `append(文字列, 開始, 終了)` で、文字列ではなく終了の位置を足していた
  - 構文解析に失敗した分岐の途中までのテーブルと列が、結果に混ざることがあった
  - `JAVA_HOME` が JDK 8 を指していると、`build.bat` のテストが失敗した
  - 警告の一覧の説明が新しい種類の警告を含んでいなかった
  - ファイルによって改行が LF と CRLF で混ざっていた（bat は CRLF、それ以外は LF にそろえた）

## 2026-12-04 前回の変更のセルフレビューとデバッグ

- 観点: 技術的な正しさ、大きなデータでの速度とメモリ、日本語の表記、横展開
- 範囲: コミット 84810d9 の変更（`CallerFinder`、CSV の出力、`SqlResolver`、`MapperScanner`、`app.js`、`README.md`、テスト）。Java のファイル 3,000 個（呼び出し 60,000 か所）を生成して、CLI と画面で読み込んだ。画面は呼び出し元、CRUD の表の注記、CSV の出力を確かめた。CSV を Excel で開いたときの動き、`called:` 以外の検索の書き方、前回のレビューで見た部分は対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 8 件。7 件を直した（この記録と同じコミット）。1 件は直さない（理由: `UserMapper.find()` のように型の名前で static のメソッドを呼ぶコードを、mapper の呼び出しとして数えることがある。数えるのは、mapper と同じ名前のクラスの、文の id と同じ名前のメソッドを呼んだときだけで、そうしたコードはまれと考えた。数えた文は `called:no` に出なくなる）
  - Java のファイルが多いと、呼び出し元を探すときにメモリが足りなくなった（3,000 ファイルで `-Xmx256m` が不足）。構文木と文字列を残さずに 1 ファイルずつ読むようにし、`-Xmx128m` で読み込めるようにした
  - mapper と同じ名前のほかのクラス（MapStruct の `UserMapper` など）を import したファイルの呼び出しを、mapper の呼び出しとして数えていた
  - `userMapper::findById` のようなメソッド参照を見つけられなかった
  - `var m = ctx.getBean(UserMapper.class)` のように `getBean` で受け取った変数の呼び出しを見つけられなかった
  - 画面に渡す検索結果のデータに、画面で使っていない呼び出し元の数が入っていた
  - 呼び出し元の説明（画面のツールチップと README）が、エディタを設定していなくても行を開くように読めた
  - CRUD の表の「構文解析できなかった文」の数に SQL が空の文が入らず、「その文を見る」で出る `parse:ng` の件数と合わなかった。数え方を `parse:ng` と同じにし、注記を直した

## 2026-12-04 MyBatis の書き方の組み合わせのチェック

- 観点: 技術的な正しさ（MyBatis 3.5.14 が組み立てる SQL との突き合わせ）、要素の組み合わせ、便利な要素を使わない書き方
- 範囲: `SqlResolver`、`XmlLoader`、`SqlBuilderRenderer`、`ExprEvaluator`、`CallerFinder`。テストの依存に入れた MyBatis 3.5.14 と、mapper XML の 57 文（where・set・trim・foreach・choose・include・bind の組み合わせ、`<where>` の代わりに `<trim>` や `WHERE 1=1` を使う書き方、CDATA、DTD の実体参照、mybatis-config.xml の値を使う属性）と、アノテーションと Provider の 20 文で突き合わせた。choose を使わずに、同時には真にならない if を並べた 8 文は、構文解析の結果を確かめた。Java のファイル 3,000 個で、読み込みの時間とメモリを確かめた。XML 以外の lang（Velocity、Thymeleaf など）、iBATIS 2 の sqlMap、MyBatis Dynamic SQL、MyBatis-Plus などのライブラリが組み立てる SQL は対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 11 件。10 件を直した（この記録と同じコミット）。1 件は直さない（理由: Provider の三項演算子は、実行時の条件が分からないので、条件が成り立つ側の値だけを使う。README の「Provider の SQL の推定」に書いた）
  - include の `<property>` の `${...}` を、参照先の中の要素の属性（`<trim prefix="${kw}">`、`<foreach open="${open}">` など）で置き換えていなかった
  - MyBatis は `<where>`、`<set>`、`<trim>` の中の部品を空白を入れずにつなげるので、`<if test="a">x = 1</if><if test="b">AND y = 2</if>` は `x = 1AND y = 2` になる。この SQL を、空白を入れた正しい SQL として表示していた。MyBatis と同じに展開して、警告するようにした
  - `AND(` のように後ろに空白の無い `AND` は `<where>` で取り除かれないのに、知らせていなかった。警告するようにした
  - CDATA と前後のテキストを 1 つにつないでいた。MyBatis と同じく別の部品にして、間に空白を入れるようにした
  - choose を使わずに、同時には真にならない if（`sort == 'asc'` と `sort == 'desc'` など）を並べた文で、構文解析に失敗したり、`FROM a_items b_items` の `b_items` を別名と読んでテーブルを見落としたりした。if を 1 つずつ選んで構文解析するようにした
  - Provider で、副問い合わせを別の `new SQL()` で組み立てると、その SELECT と FROM が外側の SQL に混ざった
  - Provider で、同じクラスのメソッドに渡した値（`build("t2")` の `"t2"`）を使わず、`${table}` と表示していた
  - Provider の `StringJoiner` を読めなかった
  - Provider で、SQL ビルダーを引数に渡したメソッドの中で足した条件が抜けた
  - mapper インターフェースを継承したインターフェース（`UserMapper extends BaseMapper<User>`）からの呼び出しを、継承元の文の呼び出し元に数えていなかった

## 2026-12-04 ファイルの一覧とツールチップのセルフレビューとデバッグ

- 観点: 技術的な正しさ、キーボードでの操作、日本語の表記、横展開
- 範囲: コミット 898a006 のうち、ファイルの一覧、ファイル全体の表示、ツールチップ、「条件を組み立てる」、`file:` の条件の変更（`WebServer`、`SearchQuery`、`app.js`、`index.html`、`app.css`、`README.md`）。画面はテスト用の mapper（31 文）で、キー操作、`file:` の条件、一覧の非表示、ダークモードの見た目を確かめた。同じコミットの MyBatis の書き方の組み合わせのチェックの変更（前の節で確かめた部分）と、大きなプロジェクトでの速度は対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 10 件。9 件を直した（この記録と同じコミット）。1 件は直さない（理由: 読み込んだあとにディスクのファイルを書き換えると、「ファイル全体」で文の行の位置がずれる。「読み込み」の説明に、ファイルを変えたら読み込み直すように書いてある）
  - `file:` の条件で、文を 1 つ調べるたびに `*` の正規表現を作り直していた。条件を読んだときに 1 回だけ作るようにした
  - `SearchQuery` で、テーブル名の正規化の説明のコメントが、`filePath` の上に移っていた
  - ファイルの一覧を隠していても、検索のたびにファイルごとの件数を取っていた。表示したときに取るようにした
  - ファイルの一覧の行がすべて Tab で止まり、矢印キーで移れなかった。Tab で止まるのを 1 行にし、↑ ↓ → ← と Enter で操作できるようにした
  - 行の「絞り込む」で Enter を押すと、ボタンではなく、行のほうの動作（フォルダの開け閉め、ファイルの表示）をしていた
  - ファイル名で絞り込んでいるあいだにフォルダを押すと、見た目は変わらないのに閉じた状態を記録し、絞り込みをやめるとそのフォルダが閉じていた
  - 「ファイル全体」でファイルを取れなかったときに、「ソースをコピー」が前に表示したほかのファイルの中身をコピーした
  - ツールチップで、描き直しのときに `title` を空にしても、前の説明が残った
  - ファイルの一覧の件数の説明に `title` を使っていて、ほかのツールチップと出し方がそろっていなかった

## 2026-12-04 影響範囲のセルフレビュー

- 観点: 技術的な正しさ、日本語の表記、横展開
- 範囲: 影響範囲の追加のうち、`CallGraph`、`Impact`、`Declarations`、`CallerFinder` の変更、`WebServer` の `/api/impact` と影響範囲の CSV とメソッドを開く処理、`app.js` の影響範囲、`README.md` の「影響範囲」。画面はテスト用の影響範囲のプロジェクトで、入口の一覧、文から呼び出し元へのツリー、Markdown、CSV を確かめた。`index.html` と `app.css` は前回の画面確認のままで読み直していない。大きなプロジェクトでの速度は測り直していない
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 8 件。8 件を直した（この記録と同じコミット）
  - `new` によるコンストラクターの呼び出しと `this(...)`、`super(...)` をたどらず、コンストラクターの中で文を呼ぶと「呼び出し元が見つからないメソッド」になった
  - ほかのメソッドから書いた `super.m()` を、子クラスで上書きした `m()` の呼び出しにも数えていた
  - 経路の数が上限（5,000 本）を超えたあとの文や、メソッドの外からだけ呼ばれる文を、「呼び出し元が見つからない文」に入れていた。呼び出し元が無い文だけを入れ、CSV では呼び出し元があって経路が無い文を「入口までたどれなかった文」として分けた
  - 経路の数の上限で打ち切った文に、打ち切ったことを記録していなかった
  - 深さの上限に来ても入口ならたどり続け、表示する経路の途中が切れることがあった
  - 打ち切ったときの案内が深さの上限だけを書き、メソッドの数と経路の数の上限を書いていなかった
  - Markdown に書く検索の条件を、結果が届いたときの検索欄から取っていた。待つあいだに書き換えると、調べた条件と違う条件を書いた
  - CSV の先頭の BOM を、見えない文字のまま書いていた。ほかの CSV と同じく `\uFEFF` と書いた

## 2026-12-04 継承とインターフェースの扱いのデバッグ

- 観点: 技術的な正しさ（継承とインターフェースをまたぐ呼び出し）、横展開（文の詳細の「呼び出し元」と影響範囲）
- 範囲: `CallGraph`、`CallerFinder`、`README.md` の「呼び出し元」と「影響範囲」。テスト用の影響範囲のプロジェクトに、親クラスで実装してインターフェースは子クラスで実装する形、共通のコントローラーを継承する形、親クラスのフィールドを型と違う名前で使う形を足して確かめた。総称型の型引数で宣言したフィールド（`M mapper`）と、DI の設定で差し替えた実装は対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）
  - 影響範囲: `class ItemService extends AbstractCrudService implements CrudService` のとき、`CrudService` の変数からの呼び出しを、`AbstractCrudService` のメソッドの呼び出しに数えていなかった
  - 影響範囲: 共通のコントローラーの抽象クラスに書いたマッピングを、継承したコントローラーの `@RequestMapping` のパスを付けずに表示していた（`GET /{id}`）
  - 呼び出し元: 親クラスで宣言した mapper のフィールドを、型と違う名前（`repo`）で使う呼び出しを見つけられなかった。子クラスのファイルに mapper の名前が出てこないと、そのファイルを調べていなかった

## 2026-12-04 OSS を参考にした呼び出しの追跡の変更のセルフレビュー

- 観点: 技術的な正しさ（Spring の注入の選び方、継承とインターフェースの default メソッド）、日本語の表記、横展開
- 範囲: OSS を参考にして変えた `CallGraph`（Spring の Bean の選び方、`new` で作ったクラス、Runnable などの `run()`、「実装 N 個」の印）、`Declarations`、`WebServer` の経路の文字列、`app.js` の印、`README.md` の「影響範囲」。画面はテスト用の影響範囲のプロジェクトで「実装 N 個」の印を確かめた。3,600 ファイルのプロジェクトで、呼び出しの木を作るのに 4.9 秒、1,000 文の影響範囲に 0.25 秒かかった。XML で登録した Bean、AOP、総称型の型引数で宣言したフィールドは対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）。直した処理を元に戻すとテストが失敗することを、指摘ごとに確かめた
  - Bean ではないクラスのフィールドや、static のフィールド、初期値を書いたフィールドにも Spring の Bean の選び方を当てていた。普通のクラスのフィールドから、Bean ではない実装（テスト用の偽物など）への呼び出しを数えなかった
  - 名前を書かない `@Resource` で、フィールドの名前の Bean が無いとき、型で選ばずに Bean ではない実装まで数えていた。フィールドに付けた `@Named` を読んでいなかった
  - `@Bean` のメソッドの中で `new` したクラスを、返さないもの（コンストラクターの引数に渡すものなど）まで Bean にしていた
  - 親クラスのメソッドとインターフェースの default メソッドが両方あるクラスで、default メソッドが動くものとして数えていた。「実装 N 個」の数が多くなり、default メソッドにも呼び出し元が付いた

## 2026-12-04 呼び出しの木の変数の型と Spring の Bean の選び方のデバッグ

- 観点: 技術的な正しさ（変数の型の決め方、Spring の Bean の選び方、default メソッド）、横展開（文の詳細の「呼び出し元」と影響範囲）
- 範囲: `CallGraph`、`Declarations`、`README.md` の「影響範囲」。テスト用のプロジェクト（`src/test/resources/callgraph`）に、代入し直す変数、型を書かないラムダの引数、コンストラクターで受け取るフィールド、`@Bean` のメソッドの `@Primary` と `@Qualifier`、default メソッドを持つインターフェースの継承を書いて確かめた。3,600 ファイルのプロジェクトで、呼び出しの木を作るのに 4.5 秒、1,000 文の影響範囲に 0.24 秒かかった。型引数の無い変数のラムダや、`map(...)` で要素の型が変わった式のラムダ、同じクラスを複数の `@Bean` のメソッドで作る形は対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 5 件。5 件を直した（この記録と同じコミット）
  - `new` で作ったあとに別のクラスを代入する変数（ローカル変数とフィールド）を、`new` のクラスだけとして扱っていた。代入したほうのクラスへの呼び出しが抜けた
  - 型を書かないラムダの引数（`notifiers.forEach(n -> n.send())`）からの呼び出しを、まったくたどっていなかった。文の詳細の「呼び出し元」でも、この形の mapper の呼び出しは見つからなかった
  - コンストラクターの引数を別の名前のフィールドに代入するとき、引数の `@Qualifier` と引数の名前を Bean を選ぶのに使っていなかった
  - `@Bean` のメソッドに付けた `@Primary` と `@Qualifier` を読んでいなかった
  - `A` と `B extends A` の両方を実装するクラスで、`B` の default メソッドではなく `A` の default メソッドが動くものとしていた

## 2026-12-04 resultMap のネストした select と戻り値からの呼び出しの変更のセルフレビュー

- 観点: 技術的な正しさ（MyBatis のネストした select の書き方、戻り値の型の決め方）、日本語の表記、横展開（文の詳細の「呼び出し元」と影響範囲）
- 範囲: 前の変更で足した `NestedSelects`、`CallerFinder` の戻り値の型、`CallGraph` の戻り値からの呼び出しと `TransactionCallback`、`README.md` の「呼び出し元」と「影響範囲」。`Impact`、`WebServer`、`app.js` の印の表示は読み直したが、画面は前の変更のときの確認だけで、今回は開いていない
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）。直した処理を元に戻すとテストが失敗することを、指摘ごとに確かめた
  - 文の詳細の「呼び出し元」で、同じクラスに `<T> T getMapper(Class<T> type)` を書いたときの `getMapper(UserMapper.class).findById(id)` を見つけられなくなっていた。メソッドの戻り値の型（`T`）を、引数の `UserMapper.class` より先に使っていた
  - `<constructor>` の `<arg select="...">` と `<idArg>`、Java の `@Arg(select = ...)` に書いた select を読んでいなかった
  - Java の `@Results(id = "...")` で名前を付けた resultMap を、ほかのメソッドの `@ResultMap` から使う文をたどっていなかった
  - README に、Markdown と CSV の経路の「最後に」resultMap の印を書くとあったが、実際は印のあとに文が続く

## 2026-12-04 resultMap のネストした select の修正のセルフレビュー

- 観点: 技術的な正しさ（MyBatis のアノテーションの書き方）、横展開（コマンドラインの出力）、使っていないコード
- 範囲: 直前のセルフレビューで直した `NestedSelects` と `CallerFinder`、`CallGraph` の戻り値からの呼び出し、`Cli` の呼び出し元の出力、`README.md` の「呼び出し元」。画面は表示を変えていないので開いていない
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）。1 件目と 2 件目は直した処理を元に戻すとテストが失敗することを確かめた。3 件目は `cli.bat` を実行して出力を確かめた
  - Java の `@One(resultMap = ...)`、`@Many(resultMap = ...)`、`@Arg(resultMap = ...)` で使う resultMap の中の select をたどっていなかった
  - `@Results(value = {...}, id = "...")` のように id を value のあとに書いた resultMap を、名前の付いた resultMap として読んでいなかった
  - コマンドライン（`cli.bat`）の「呼び出し元」に、ネストした select で実行する文の呼び出し元を、コードが直接呼んでいるように出していた。画面と同じく「→ コードが呼ぶ文の id（resultMap）」を添えるようにした
  - `NestedSelects` に、値を入れるだけで使っていない Map が残っていた

## 2026-12-04 ネストした select と影響範囲の経路のセルフレビュー

- 観点: 技術的な正しさ、横展開（文の詳細の「呼び出し元」、影響範囲、CSV、コマンドラインの出力）
- 範囲: `NestedSelects`、`Impact` の経路の起点、`SqlStatement`、`WebServer` の CSV と呼び出し元の JSON、`app.js` の呼び出し元の表示、`Cli`。resultMap が自分自身の文を select に書く形（木の構造を読む文）も読んだ。画面は表示を変えていないので開いていない
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 2 件。2 件を直した（この記録と同じコミット）。1 件目は直した処理を元に戻すとテストが失敗することを確かめた
  - 影響範囲で、ネストした select で実行される文の経路に、呼び出しの木だけが見つける呼び出し（親クラスのメソッドが返す mapper からの呼び出しなど）を入れていなかった。resultMap を使う文には経路が出るのに、select に書いた文には出なかった
  - ネストした select で足した呼び出し元の並び順が、文の id を入れた集合の順で決まっていた。直接の呼び出し元のあとに、ファイルと行の順に並べるようにした

## 2026-12-04 MyBatis の書き方の幅への対応の確認

- 観点: 技術的な正しさ（省略できる属性、属性の順、書き方の違いを、実際の MyBatis 3.5.14 と同じに読むか）、横展開（mapper XML、アノテーション、Provider）
- 範囲: mapper XML の 17 通りの書き方を実際の MyBatis で組み立てて比べた（属性を省いた `<trim>` と `<foreach>`、属性の順を変えた `<foreach>`、`#{ids[${i}]}`、`order` を省いた `<selectKey>` と `order="AFTER"`、namespace を付けた refid、単一引用符の test、`<where>` の中のコメント、`<foreach>` の中の `<include>`、小文字の `and` / `or`、`#{...}` の属性の書き方、`&#13;` の改行、databaseId ごとの `<sql>` など）。アノテーションは 15 のメソッド（databaseId で分かれる文を数えると 17 の文）で、`value =` の書き方、パッケージ付きの名前、繰り返しと `.List` の databaseId、文字列のエスケープ、テキストブロックの `\` と `\s`、static import、入れ子のインターフェースと親インターフェースの定数、数の定数、`ProviderMethodResolver`、`provideSql`、親クラスの Provider のメソッド）を確かめた。if の test の書き方は既存のテストで確かめてあるので、今回は読み直しだけにした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 2 件。2 件を直した（この記録と同じコミット）。直した処理を元に戻すとテストが失敗することを確かめた
  - Provider のメソッドを親クラスに書いたとき、メソッドが見つからず SQL が空になっていた。MyBatis は親クラスから受け継いだ public メソッドも探す
  - namespace の無い mapper XML を、警告せずに読み込んでいた。MyBatis では読み込みでエラーになる

## 2026-12-06 右クリックのメニュー、画面の案内、ファイルの一覧、並べ方と大きく表示のセルフレビュー

- 観点: 技術的な正しさ、日本語の表記、横展開
- 範囲: コミット f19767d の差分（`src/main/resources/web/` の app.js・app.css・index.html、`WebServer.java`・`MapperScanner.java`・`LoadResult.java`、`WebServerTest.java`、`README.md`）。画面は開発用に起動したアプリで、右クリックのメニュー、Shift+F10、大きく表示、上下の並べ方、CRUD 表と列の使われ方の表を操作して確かめた。同じコミットに入れた stop.bat、列の検索（`SELECT *`）、ソースのタブは、作ったときに確かめたので、今回は対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 7 件。7 件を直した（この記録と同じコミット）。あわせて、利用者の提案で一覧のタブの名前を「文の一覧」から「SQL の一覧」に変えた
  - 大きく表示しているあいだ、お知らせ（「ファイルを開きました」など）が手前のダイアログの裏に出て見えなかった
  - 大きく表示しているあいだに、右クリックのメニューで CRUD 表や列の使われ方の表に切り替えても、ダイアログが閉じず、切り替えた表が見えなかった
  - 大きく表示しているあいだに Ctrl+K を押しても、裏の検索欄に移れなかった
  - マウスが画面の外に出ても、画面の下の帯の操作の案内が消えなかった（pointerleave を document で受けていて、起きなかった）
  - CRUD 表と列の使われ方の表で、1 文字の見出しが数の札の右肩に乗り、ずれて見えた（利用者の指摘）。見出しと札を列の中央にそろえた
  - 表の行にマウスを乗せたときの色の指定が CSS に二重にあった
  - README のファイルの一覧の Enter の説明が、SQL の無いファイル（「ソース」のタブに表示する）と合っていなかった。「検索の書き方」の画面の「画面の案内を表示する」の説明文を、読点の続かない文に直した

## 2026-12-06 前回のレビューで対象外にした所のセルフレビュー

- 観点: 技術的な正しさ、日本語の表記、横展開
- 範囲: 前回（同じ日の 1 回目）に対象外にした stop.bat と `Launcher.stop`、`build.bat` のアプリの終了、ソースのタブ（`app.js` の表示・語の選び方・定義の候補、`WebServer` の `/api/source` と `/api/definition`、`CallGraph.definitionsOf`）、列の検索の `SELECT *`（`SearchQuery` の列の比べ方と色付け）と、コミット b3cc719 の差分。ソースのタブは開発用に起動したアプリで確かめた。`ColumnUsages` と `SqlAnalyzer` の副問い合わせをたどる処理は、テストを読むだけにした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）
  - 「ソース」のタブで、語の右の空いた所を押しても、その語を押したことになった（ブラウザが行の中で最も近い文字の位置を返すため）。押した位置が語の上にあるときだけ語とするようにした。右クリックのメニューも同じ
  - ファイルの一覧で、SQL の無いファイルをキーボードで開くと、フォーカスが「ソース」のタブに移り、一覧を続けてたどれなかった
  - `/api/source` のパスの説明とファイルの一覧を取る関数の説明が、ファイルの一覧にすべてのファイルを出す変更の前のままだった

## 2026-12-06 検索と呼び出し元の漏れと誤りのレビュー

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: SQL の検索（`SearchQuery`）、呼び出し元の検索（`CallerFinder`、`Declarations`）、呼び出しの木（`CallGraph`）、`${...}` の値（`VariableTracer`）、README の該当する節と `local-samples` の説明。書き方ごとに見つけるべき呼び出しと見つけてはいけない呼び出しを並べた試験用のソース（`src/test/resources/callers`、`graphpatterns`）と、Entity や Map を渡す会員のサンプル（`local-samples/src/main/java/sample/member`）を作り、開発用に起動したアプリでも確かめた。影響範囲の経路の組み立て（`Impact`）、SQL の解析（`SqlAnalyzer`、`ColumnUsages`）、Provider の SQL の組み立ては、既存のテストを読むだけにした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 19 件。19 件を直した（この記録と同じコミット）。`SearchQuery` には指摘なし
  - 呼び出し元の検索が見つけなかった書き方（8 件）: mapper の default メソッドから同じ mapper の文を呼ぶ、ほかのクラスのフィールド・getter・レコードの成分・static のメソッドが返す mapper、`List.get(0)` や `Optional.orElseThrow()` で取り出した mapper、関数型の変数に入れるラムダと `X.class` と一緒に渡すラムダの引数、MyBatis-Plus の `ServiceImpl<UserMapper, User>` の `baseMapper`、内側のクラスから外側のクラスの親クラスのフィールド、定数・ローカル変数・条件演算子で組み立てた文の id、namespace を省いた文の id
  - 呼び出しの木が経路をつながなかった書き方（4 件）: レコードの成分と static の定数、ほかのオブジェクトの getter とフィールド、入れ物から取り出した要素、親クラスの型引数で決まる型変数のフィールド
  - `${...}` の値（5 件）: Map や Entity に入れた値を読んでいなかった。初期値の無いフィールドを、コンストラクターで値を入れていても空の文字列としていた。ループの中で mapper を呼んだあとに入れた値（次の回に届く）を候補にしていなかった。getter や setter が値を変えるときも、入れた値をそのまま使っていた。`${address.city}` の説明が「2 段より深い値」となっていて、値と合わなかった
  - 説明（2 件）: README に「id を組み立てて渡す呼び出しは見つけられない」とあり、定数で組み立てた id を見つけるようになったあとの動作と合わなかった。`local-samples/README.md` の文の数と、`CustomerMapper.updateGrade` を入口まで届かない例としていた説明が古かった

## 2026-12-06 検索と呼び出し元の漏れと誤りのレビュー（2 回目）

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: 読み込むフォルダの選び方（`MapperScanner` のフォルダのたどり方）、`<selectKey>` の SQL（`SqlResolver`、`JavaMapperReader`）、文の操作の判定（`SqlAnalyzer` の INSERT と MERGE）、呼び出し元の検索の継承・型変数・共通の DAO（`CallerFinder`）、呼び出しの木のメソッドの外のコードと型変数（`CallGraph`）、README と条件を組み立てるダイアログの該当する説明。試験用のソース（`src/test/resources/generics`、`hidden`、`wrappers`、`typevars`）を作り、呼び出し元の検索で見つけた呼び出しがすべて呼び出しの木のメソッドに結び付くかを、試験用のソースのすべてで確かめた。Provider の SQL の組み立て、`ColumnUsages` の列の判定、画面の動作は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 10 件。10 件を直した（この記録と同じコミット）
  - ビルドの出力と同じ名前のフォルダ（`target`、`build`、`bin`、`out`）を、`src` の下のパッケージのフォルダ（`com/example/batch/out`）でも読んでいなかった
  - 開けないフォルダを、警告せずに読み飛ばしていた
  - `<selectKey>` と `@SelectKey` の SQL を検索の対象にせず、そのテーブルと列を文のテーブルと列に含めていなかった
  - `ON DUPLICATE KEY UPDATE` と `ON CONFLICT ... DO UPDATE` を書いた INSERT を、更新する文に数えていなかった。MERGE を、WHEN に書いた操作によらず作る文と更新する文に数え、`DELETE WHERE` や `WHEN MATCHED THEN DELETE` の削除を数えていなかった
  - 呼び出し元の検索が mapper XML の無い継承元のインターフェース（`BaseMapper<T>`）の型の変数と default メソッド、型変数で宣言した mapper の変数（`M extends BaseMapper<T>`）からの呼び出しを見つけていなかった
  - 呼び出し元の検索が引数の文字列をそのまま文の id として SqlSession に渡す共通の DAO のメソッドを通した呼び出しを見つけていなかった
  - 呼び出し元の検索が id の前に namespace を付けて SqlSession に渡す共通の DAO（`session.selectList(namespace + "." + id, p)`）を通した呼び出しを見つけていなかった。namespace が決まらない呼び出しは、同じ id の文をすべて「namespace 不明」の印を付けた呼び出し元にした（漏れを防ぐため、誤りを含みうる候補として出す）
  - 呼び出しの木が、フィールドの初期値、初期化ブロック、レコードのコンパクトコンストラクター、enum の定数ごとに書いたメソッドの中の呼び出しを持っていなかった。そのため、呼び出し元の検索が見つけた呼び出しが、影響範囲の経路から抜けていた
  - 呼び出しの木が型変数で宣言した変数からの呼び出しを、型変数を宣言した親クラス自身のメソッドの中（`BaseCtl<S>` の `service.run()`）と、メソッドの型変数（`<T extends Svc>`）でたどっていなかった
  - README に、フィールドの初期値と型変数のフィールドからの呼び出しを「たどらない」と書いてあり、MERGE の数え方の説明も古かった。条件を組み立てるダイアログの操作のツールチップも同じだった

## 2026-12-06 検索と呼び出し元の漏れと誤りのレビュー（3 回目）

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: アノテーションの読み込み（`JavaMapperReader`）、resultMap のネストした select（`NestedSelects`）、クラスの中に書いたインターフェースを呼ぶコードの検索（`CallerFinder`、`CallGraph`）、`${...}` で受け取るテーブルの検索と CRUD 表（`SearchQuery`、`WebServer`）、コマンドラインの読み込み（`Cli`）、mapper XML の書き方の違い（BOM、DTD の無いもの、単一引用符、Shift_JIS、`.XML`、実体参照）、README の該当する説明。書き方ごとに試験用のソースを作って確かめた。Provider の SQL の組み立て、`ColumnUsages` の列の判定、画面の動作は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）。mapper XML の書き方の違いには指摘なし
  - クラスの中に書いた mapper インターフェース（namespace は `Outer$InnerMapper`）を呼ぶコードを、呼び出し元の検索と呼び出しの木が見つけていなかった
  - `FROM ${table}` の文が、呼び出し元が渡す値（`"sales"`）のテーブルの検索（`table:sales`、`select:sales`）と CRUD 表に出なかった。コマンドラインは `${...}` の値を読んでいなかった
  - import せずに完全な名前（`@org.apache.ibatis.annotations.Select`）で書いたアノテーションの文を読んでいなかった
  - 同じく完全な名前で書いた `@ResultMap`、`@Results`、`@One`、`@Many`、`@Arg` を読まず、ネストした select の呼び出し元を足していなかった

## 2026-12-06 Provider の SQL と列の判定のレビュー

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: Provider の SQL の組み立て（`ExprEvaluator`、`SqlBuilderRenderer`）、構文解析のエラー（`SqlAnalyzer`）、SQL の全体を `${...}` で受け取る文（`MapperScanner`）、列の判定（`ColumnUsages`、`SqlAnalyzer` の列の集め方）、README の該当する説明。Provider の書き方 18 通りと、列の判定を調べる SQL 27 通りを作って確かめた。呼び出し元の検索、影響範囲、画面の動作は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 6 件。6 件を直した（この記録と同じコミット）。SQL ビルダーの句の並び（JOIN の種類の順、OR と AND、LIMIT と OFFSET、複数行の INSERT）、テキストブロック、`ProviderMethodResolver`、`ProviderContext` を受け取るメソッドには指摘なし
  - Provider がほかのクラスの static メソッド（`SqlHelper.selectAll("t")`）、親クラスのメソッド、static import したメソッドで組み立てる SQL を、`${...}` のまま残していた。テーブルも取り出せなかった
  - SQL ビルダーを、ほかのクラスや親クラスのメソッドに渡して足した WHERE を、知らせずに SQL から落としていた。SQL ビルダーを返すメソッド（`Conditions.base("t").WHERE(...)`）の SQL も組み立てていなかった
  - SQL の全体が `${...}` の文で、構文解析できない理由に Java の内部のエラー文（`Cannot invoke ... because ... is null`）を表示していた
  - `<select>${sql}</select>` のように SQL の全体を受け取る文は、呼び出し元が SQL の文字列を渡していても、テーブルと列が空で、テーブルの検索と CRUD 表に出なかった
  - ウィンドウ関数の `PARTITION BY` と `ORDER BY`、`WINDOW` 句、集計関数の中の ORDER BY（`STRING_AGG`、`WITHIN GROUP`、`KEEP`、`GROUP_CONCAT`）、`FILTER (WHERE ...)` に書いた列を、どの句の列にも数えていなかった。`GROUP_CONCAT` の中の列はまったく数えていなかった
  - `JOIN ... USING (user_id)` の列を「?.user_id」にして、`join:orders.user_id` の条件で見つけられなかった

## 2026-12-06 動的 SQL の展開と検索のレビュー

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: mapper XML の動的 SQL の展開（`SqlResolver`）、検索語と絞り込みの条件の一致（`SearchQuery`、`app.js` の検索語の区切り方）、DB ごとの書き方の構文解析（`SqlAnalyzer`、`TableExtractor`）、README の該当する説明。動的 SQL 15 通り、検索の条件 44 通り、DB ごとの書き方 45 通り（Oracle、MySQL、PostgreSQL、SQL Server、DB2）を作って確かめた。呼び出し元の検索、影響範囲、Provider、画面の表示は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）。動的 SQL の展開（`<where>` の小文字の `and` と改行の前の `AND`、`<trim>` の `|` で区切った prefixOverrides、`<set>`、入れ子の `<foreach>`、include の `<property>`、CDATA）と、全角の空白で区切った検索語、Windows の区切り文字（`\`）で書いたファイルのパスには指摘なし
  - SQL Server の角かっこの名前（`[dbo].[Users]`）を書いた SQL を構文解析できず、列を 1 つも取り出していなかった。`col:` や `where:` の検索と列の使われ方の表に出なかった
  - SQL Server の `OUTPUT inserted.id` と MySQL の `LOCK IN SHARE MODE` を書いた SQL を構文解析できず、列を取り出していなかった
  - 構文解析できない Oracle の `INSERT ALL INTO a ... INTO b ...` で、2 つ目からの書き込み先を「読む」テーブルにしていた
  - 閉じていない `"` を含む検索語（入力の途中の `"order`）で、`"` も探す文字に含めて、1 件も一致しなかった

## 2026-12-06 Provider、列の判定、検索を直した変更のセルフレビュー

- 観点: 技術的な正しさ、横展開、日本語の表記
- 範囲: この日の 3 回のデバッグ（「検索と呼び出し元の漏れと誤りのレビュー（3 回目）」「Provider の SQL と列の判定のレビュー」「動的 SQL の展開と検索のレビュー」）で変えたコード（`NestedSelects`、`ExprEvaluator`、`SqlBuilderRenderer`、`JavaMapperReader`、`MapperScanner`、`SqlAnalyzer`、`ColumnUsages`、`TableExtractor`、`SearchQuery`、`app.js` の検索語の区切り方）とテスト、README と REVIEWS.md の該当する説明。式の評価を変えたことが呼び出し元の検索（文の id の評価）と `${...}` の値に及ぼす影響も確かめた。それより前の変更と画面の動作は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）
  - Provider の親クラスのメソッドから呼ぶメソッド（`table()`）を親クラスのものとして読み、Provider に指定したクラスで上書きしたメソッドを使っていなかった。Provider のメソッドそのものが親クラスにあるときは以前からこうなっていた。この日の変更で、Provider のクラスから親クラスの補助のメソッドを呼ぶ場合にも同じ誤りが出るようになっていた
  - `super.table()` を、子クラスで上書きしたメソッドとして読んでいた
  - `UPDATE t SET ... FROM a JOIN b USING (k)` の `k` を、FROM のテーブル `a` ではなく、更新するテーブル `t` の列にしていた
  - `${sql}` の文で、呼び出し元が渡す SQL からテーブルを取り出せなかったときも、詳細の「注意」に「テーブルと列を取り出した」と書いていた

## 2026-12-06 影響範囲の入口と `${...}` の値のレビュー

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: 影響範囲の呼び出しのたどり方と入口の見分け方（`CallGraph`、`app.js` の入口の種類）、`${...}` を置き換える値の読み込み（`ConfigProperties`、`SpringXmlBeans`、`MapperScanner` のファイルの集め方）、README の該当する説明。呼び出しと入口の書き方 16 通り、`${...}` の値の書き方 10 通りを作って確かめた。Spring で渡した値と mybatis-config.xml の値のどちらを優先するかは、MyBatis 3.5.14 と mybatis-spring 2.1.2 の jar を逆アセンブルして確かめた。検索、呼び出し元の検索、Provider、列の判定、画面の表示は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 8 件。8 件を直した（この記録と同じコミット）。メソッド参照（`this::one`、`core::touch`、`Optional` の `ifPresent`、コンストラクター参照のあと）、`Outer.this`、可変長引数、`getBean`、テンプレートメソッドには指摘なし
  - static import したメソッドの呼び出し（`util(core)`）をたどらず、経路がそこで切れていた
  - JAX-RS の `@GET` や `@POST` を付けたメソッドを入口にせず、「呼び出し元が見つからないメソッド」に出していた
  - `CommandLineRunner` と `ApplicationRunner` の `run`、`@PostConstruct`、`InitializingBean` の `afterPropertiesSet` を入口にしていなかった
  - Quartz のジョブの `execute` と、Spring Batch の `Tasklet`、`ItemReader`、`ItemProcessor`、`ItemWriter` のメソッドを入口にしていなかった
  - application.yml の `mybatis.configuration-properties` を読まず、`${...}` をそのまま残していた
  - Spring の XML の設定ファイルで `SqlSessionFactoryBean` の `configurationProperties` に書いた値を読んでいなかった
  - `mybatis.configurationProperties.x` や `mybatis.configuration_properties[a.b]` のように書いたキーを読んでいなかった。Spring はこれらを `mybatis.configuration-properties` と同じキーとして扱う
  - mybatis-config.xml と application.properties に同じ名前の値があるとき、mybatis-config.xml の値を使っていた。MyBatis は Spring から渡した値を優先する

## 2026-12-06 CRUD の判定と新しい Java の書き方のレビュー

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: 文の操作とテーブルの判定（`SqlAnalyzer`、`TableExtractor` の推定）、Java のソースの読み込み（`JavaSources`）、変数の型の決め方（`Declarations`）、SqlSession に渡す文の id の評価（`CallerFinder`、`ExprEvaluator`）、README の該当する説明。操作の判定を調べる SQL 33 通りと、Java の書き方 13 通り、文の id の組み立て方 12 通りを作って確かめた。列の判定、Provider、画面の表示は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 9 件。9 件を直した（この記録と同じコミット）。upsert（`ON CONFLICT DO UPDATE`、`ON DUPLICATE KEY UPDATE`）、MERGE、`DELETE ... USING`、複数の文をつないだ SQL、`LATERAL`、`UNNEST`、`VALUES` の表、パターンの switch、レコードのパターン、`yield`、テキストブロック、`CompletableFuture` に渡すラムダ、mapper の default メソッドには指摘なし
  - `SELECT ... INTO new_t FROM t` で作るテーブルを、テーブルの一覧と CRUD 表に出していなかった
  - `CREATE TABLE t2 AS SELECT ...` で作るテーブルを「読む」にしていた。`DROP TABLE` のテーブルも「読む」にしていた
  - `statementType="CALLABLE"` の文でよく書く `{call proc(?)}` を構文解析できず、エラーにしていた
  - データを書き換える `WITH moved AS (DELETE FROM src ...) INSERT INTO dst ...` で、Java の内部のエラー文（ClassCastException）を表示した。推定でも、`src` を「作る」テーブルにし、WITH の名前 `moved` もテーブルにしていた
  - 構文解析できない SQL の推定で、`ON DUPLICATE KEY UPDATE v = ...` の `v` や `FOR UPDATE NOWAIT` の `NOWAIT` をテーブルにしていた
  - Java 22 の名前の無い変数（`catch (Exception _)`）を書いたファイルを解析できず、ファイルの中の呼び出しをすべて落としていた
  - `var m = userMapper;` のように、ほかの変数やフィールドを入れた `var` の変数からの呼び出しを、呼び出し元の検索と影響範囲で見つけていなかった。`for (var m : mappers)` も同じだった
  - `session.selectOne(UserMapper.class.getName() + ".find")` のように `Class` の名前で組み立てた文の id を読んでいなかった
  - `String.format`、`String.join`、`StringBuilder` で組み立てて SqlSession に渡す文の id を読んでいなかった。共通の DAO が `String.format("%s.%s", NS, id)` で組み立てる id も同じだった

## 2026-12-06 CRUD の判定と文の id の評価のセルフレビュー

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: 直前の「CRUD の判定と新しい Java の書き方のレビュー」で変えたところ（`TableExtractor` の推定、`SqlAnalyzer` の CREATE、DROP、SELECT INTO、`{call}` の扱い、`JavaSources` の `_` の置き換え、`Declarations` の `var` の型、`ExprEvaluator` と `CallerFinder` の文の id の評価）と README の該当する説明。SQL 19 通りを作って確かめ、`Class` の名前のメソッドの値は JDK 21 で動かして確かめた。直前のレビューより前の回で変えたところ（影響範囲の入口、`${...}` の値、画面）は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 5 件。5 件を直した（この記録と同じコミット）
  - 構文解析できない SQL の推定で、`SELECT id, is_delete FROM t` の `t` を「削除する」テーブルにしていた。直前の語が `DELETE` で終わるかだけを見ていたため。`pre_merge INTO x` の `x` も同じ理由で「作る」に加えて「更新する」にしていた
  - 構文解析できない `DROP TABLE a, b`（JSqlParser は複数のテーブルを読めない）と `TRUNCATE` で、テーブルを 1 つも出していなかった
  - `DROP INDEX idx` の索引の名前を、読むテーブルとして出していた。`DROP VIEW` のビューも「読む」にしていた
  - `Outer.Inner.class.getTypeName()` を `n.m.Outer.Inner` にしていた。Java は `getName()` と同じく `n.m.Outer$Inner` を返すので、文の呼び出しを見つけていなかった
  - 共通の DAO の namespace を読むところで、`mapper.getTypeName()` を読んでいなかった

## 2026-12-06 列の判定と呼び出しを書く場所のレビュー

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: 列の判定（`ColumnUsages`）、呼び出し元の検索と影響範囲での式の型の決め方（`Declarations`、`CallerFinder`、`CallGraph`）、フィールドの初期値の扱い（`CallGraph`、`CallerFinder`）、README の該当する説明。列の書き方 65 通り（`${...}` を含むもの 9 通りを含む）と、mapper を呼ぶ場所と書き方 37 通りを作って確かめた。CRUD の判定、Provider、画面の表示は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 6 件。6 件を直した（この記録と同じコミット）。JOIN、副問い合わせ、WITH、`LATERAL`、`CROSS APPLY`、`USING`、ウィンドウ関数、MERGE、複数テーブルの UPDATE、無名クラス、ローカルクラス、enum の定数の本体、レコードのコンパクトコンストラクター、`Optional`、メソッド参照、switch 式には指摘なし。`FOR UPDATE OF t.v` の列と、`INTERVAL ${days} DAY` のように値を受け取る `${...}` は直していない（前者は使う人が探す列ではなく、後者は `${...}` が列か値かを SQL から決められないため）
  - `SELECT u.name AS n ... ORDER BY n` のように ORDER BY に別名を書いた文で、`users.name` を ORDER BY の列に数えていなかった。別名が列の名前と同じ `SELECT name AS name ... ORDER BY name` も同じだった
  - `ORDER BY 2` や `GROUP BY 1` のように項目の番号を書いた文で、その項目の列を数えていなかった
  - `SELECT id FROM users UNION SELECT user_id FROM orders ORDER BY id` の `id` を、テーブルの決まらない「?.id」にしていた
  - `o instanceof UserMapper m` や `case UserMapper m ->` のパターンの変数からの呼び出しを、呼び出し元の検索と影響範囲で見つけていなかった
  - 配列の要素（`mappers[0].find()`、可変長引数を含む）と条件演算子（`(f ? a : b).find()`）からの呼び出しを見つけていなかった
  - ラムダやメソッド参照を入れたフィールド（`Runnable task = () -> mapper.touch();`）を `task.run()` や `executor.submit(task)` で動かす経路を、影響範囲でたどれず、コンストラクターから呼ぶ経路だけを出していた。呼び出し元の一覧ではフィールドの初期値の中の呼び出しをクラスの名前だけで表示していた

## 2026-12-06 同じ名前の mapper、XML の文字コード、`${...}` の値のレビュー

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: 別のモジュールにある同じ単純名の mapper の結び付け（`CallerFinder`）、mapper XML の読み込み（`MapperScanner`、`XmlLoader`）、呼び出し元が `${...}` に渡す値の読み方（`VariableTracer`）、README の該当する説明。同じ単純名の mapper を呼ぶ書き方 9 通り、文字コードと古い形式の XML 2 通り、`${...}` に値を渡す書き方 21 通りを作って確かめた。影響範囲、列の判定、画面の表示は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 8 件。7 件を直した（この記録と同じコミット）。1 件は直さない（理由: enum のメソッドの中の処理（`name().toLowerCase()`）まで値を求めるには、メソッドの中身を実行するのと同じ扱いが要るため）。同じ単純名の mapper（import、`*` の import、完全な名前、同じパッケージ、`getMapper`、文の id の文字列）には指摘なし
  - `encoding="Shift_JIS"` と宣言した mapper XML の `①` のような機種依存文字を、Java の Shift_JIS で読んで文字化けさせていた。その文字で検索しても見つからなかった
  - iBATIS 2 の SQL マップ（`<sqlMap>`）を、警告を出さずに読み飛ばしていた
  - enum の型の変数を使う `kind.name()` の値を「値が決まらない」にしていた
  - switch 式（`switch (k) { case 1 -> "x1"; default -> "x2"; }`）で決める値を読んでいなかった
  - `if` と `else` で値を入れるローカル変数を「値が決まらない」にしていた
  - 同じクラスの `private` のメソッドが返す定数を読んでいなかった
  - `String.format("log_%d", 2024)` の値を読んでいなかった
  - `Kind.ARCHIVE.table()` のように enum のメソッドが返す値（直していない）

## 2026-12-06 MyBatis Generator の文、推定するテーブル、継承した mapper のレビュー

- 観点: 技術的な正しさ（漏れと誤った結果）、横展開、日本語の表記
- 範囲: MyBatis Generator が作る mapper XML（`*ByExample` などの 7 文）と MyBatis Dynamic SQL の mapper（`SqlProviderAdapter` と default メソッド）の読み込みと呼び出し元（`SqlAnalyzer`、`JavaMapperReader`、`CallerFinder`）、構文解析できない SQL のテーブルの推定（`TableExtractor`）、継承元のインターフェースに書いたアノテーションの文、`${...}` の値の詳細と呼び出しの流れの文言（`VariableTracer`、`app.js`）、README の該当する説明。画面は前回の変更の確認（影響範囲のフィールドのラムダ、`${...}` の値の表示）だけで、今回の変更のあとは開いていない。CRUD 表と列の使われ方の表の集計は対象外にした
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 6 件。5 件を直した（この記録と同じコミット）。1 件は直さない（理由: 呼び出し元と影響範囲は、継承した mapper からの呼び出しも継承元の文の呼び出しとして見つけている。文を mapper ごとに分けるには、呼び出し元の結び付け方を変える必要がある。README の制限に書いた）
  - MyBatis Generator の `selectByExample` で、`${criterion.condition} #{criterion.value}` と `order by ${orderByClause}` を含む分岐を構文解析できず、「4 通りの SQL のうち 2 通りは解析できませんでした」と表示していた
  - 構文解析できない SQL のテーブルの推定で、`--` と `/* */` のコメントや、`'FROM x'` のような文字列の中の名前をテーブルにしていた
  - MyBatis Dynamic SQL の mapper の default メソッドが `this::selectMany` で呼ぶ文に、呼び出し元と影響範囲の経路が無かった
  - `SqlProviderAdapter` を使う文に「Provider のクラス SqlProviderAdapter のソースがフォルダの中に見つかりません」と表示していた。SQL は呼び出し元が Java で組み立てるので、その理由を表示するようにした
  - `${...}` の値の詳細の「〜の値はたどりません。」と、呼び出しの流れの「ここから先はたどりません。」を、その箇所でたどっていないことが伝わるように「たどっていません。」に改めた（利用者の指摘）
  - 継承元のインターフェースに書いたアノテーションの文を、MyBatis は継承した mapper ごとに登録するが、ここでは継承元の文として 1 つだけ表示している（直していない）

## 2026-12-06 README を読まない利用者が調べ漏れに気づけるかのレビュー

- 観点: README の制限に書いた読めないもの（ライブラリが作る文、Kotlin のソース、MyBatis Generator の Example、リフレクションなど）が、画面に出ずに検索、呼び出し元、影響範囲、CRUD 表、列の使われ方の表の結果から抜けるか。日本語の表記、横展開
- 範囲: README の「制限」と、読み込み（`MapperScanner`）、呼び出し元の検索（`CallerFinder`）、画面の集計と詳細（`app.js`、`index.html`）。MyBatis-Plus の mapper と Example のクラスと Kotlin のファイルを置いたフォルダを画面で読み込み、警告の一覧、CRUD 表、列の使われ方の表、影響範囲、呼び出し元の無い文の詳細を確かめた。影響範囲の「文から呼び出し元へ」と「呼び出しの流れ」のタブの、呼び出し元が無いときの文言は画面では確かめていない。jar の中にしかない mapper は対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）
  - MyBatis-Plus の `selectById` のように SQL の見つからない文の呼び出しは、どの画面にも出ず、そのテーブルが検索と CRUD 表から抜けていた。読み込みのときに見つけて警告に出し、CRUD 表、列の使われ方の表、影響範囲の件数の行に注記と「警告を見る」のボタンを出すようにした
  - Kotlin のソース、ライブラリの型を継承した mapper、MyBatis Generator の Example のクラスがあっても、読んでいないことを画面で知らせていなかった。読み込みの警告に出すようにした
  - 呼び出し元が見つからない文で、使われていないとは限らないことを、ツールチップでしか知らせていなかった。詳細の本文に出すようにした

## 2026-12-06 SQL の見つからない mapper の呼び出しの検出のデバッグ

- 観点: 技術的な正しさ（誤検出と漏れ）、速さ、日本語の表記、横展開
- 範囲: 前回の変更（c0b9de1）の、SQL の見つからない mapper の呼び出しの検出（`CallerFinder`）と、ライブラリの型の検出（`LibraryMappers`）、集計の注記（`app.js`）。`@Flush`、同じ単純名の MapStruct の mapper、static メソッド、Object のメソッド、`SqlSessionDaoSupport`、MyBatis-Plus の `ServiceImpl` と `IService`、MyBatis Dynamic SQL の `CommonCountMapper` を書いたフォルダを作って確かめた。Java のファイル 3,000 個のフォルダで、読み込みの時間が変わらないことを確かめた。画面は警告の一覧、影響範囲の注記、「文から呼び出し元へ」と「呼び出しの流れ」のタブの呼び出し元が無いときの文言を確かめた。MyBatis-Flex、通用 Mapper、io.mybatis の実際のライブラリの型の名前は確かめていない
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 7 件。6 件を直した（この記録と同じコミット）。1 件は直さない（理由: `JdbcTemplate` の `update` などに `com.example.UserMapper.x` のような文の id の形の文字列を渡すと、SQL の見つからない文の id として警告に出る。SQL の文字列はこの形にならないので、実際のコードではまず起きない）
  - MyBatis の `@Flush` を付けたメソッドの呼び出しを、SQL の見つからない mapper の呼び出しとして警告していた
  - mapper と同じ単純名のほかのクラス（MapStruct の `UserMapper`）を、import せずに同じパッケージから使う呼び出しを、mapper の呼び出しとして扱っていた。SQL の見つからない呼び出しとして警告し、文と同じ名前のメソッドなら呼び出し元にも数えていた
  - MyBatis-Plus の `IService` を継承したインターフェースを、ライブラリの mapper として扱い、そのメソッドの呼び出しを SQL の見つからない mapper の呼び出しにしていた。サービスの型として別の警告に分けた
  - MyBatis-Plus の `ServiceImpl` を継承したクラスの `baseMapper.selectById(id)` と `getBaseMapper().selectList(null)` を、SQL の見つからない呼び出しとして見つけられなかった
  - MyBatis Dynamic SQL の mapper の default メソッドが `this::count` で呼ぶ `CommonCountMapper` の文を、default メソッドと同じ名前なので除いていた
  - CRUD 表などの注記は SQL の見つからない呼び出しが無いと出ないので、`IService` のメソッドしか使わないプロジェクトでは何も出なかった。ライブラリの型を継承した mapper かサービスのクラスがあれば、注記を出すようにした

## 2026-12-06 調べ漏れの知らせが届かない画面と出力のデバッグ

- 観点: 調べ漏れの知らせ（警告と注記）が、結果を見る画面と、結果を貼った先で読む人に届くか。日本語の表記、横展開
- 範囲: SQL の一覧、`called:no` の絞り込み、影響範囲の「Markdown をコピー」、CRUD 表・列の使われ方の表・影響範囲の注記（`app.js`、`index.html`、`app.css`）と、読めなかったファイルの数（`LoadResult`、`WebServer`）。画面は SQL の一覧の注記と `called:no` の注意、影響範囲の Markdown を確かめた。CSV の出力とコマンドライン（`cli.bat`）は対象外にした（コマンドラインは警告を標準エラーに出す）
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）
  - いちばん使う SQL の一覧に、一覧に入っていない文（ライブラリが作る文、Kotlin のソースの文など）があることの注記が無かった。一覧の上に 1 行で出し、押すと理由を読めるようにした
  - `called:no` で絞り込んだ一覧に、使われていないとは限らないことの注意が無かった
  - 影響範囲の「Markdown をコピー」で貼った先では、呼び出し元が見つからない文の注意と、経路に入っていない呼び出しがあることが分からなかった
  - 解析できない mapper XML や Java のソースがあっても、CRUD 表などの注記に出なかった。その文や呼び出しは結果から抜けるので、読めなかったファイルの数を注記に出すようにした

## 2026-12-06 ライブラリが作る文の注記の出し方の見直し

- 観点: 利用者の指摘（「MyBatis Dynamic SQL、MyBatis-Plus が作る文（SQL がソースに無い文）の経路は、ここに入っていません。」の注記が毎回入るか）。技術的な正しさ（MyBatis-Plus のテーブル名の決め方）、日本語の表記
- 範囲: 注記を出す条件（`app.js` の `gapText`、`WebServer` の `gaps`、`SearchQuery.mayUseTable`）と、エンティティからのテーブルの推定（`LibraryMappers`、`ConfigProperties`）。MyBatis-Plus のテーブル名の規則は、MyBatis-Plus のソース（`TableInfoHelper`、`StringUtils.camelToUnderline`、`TableName`）で確かめた。Spring Boot の設定のキー（`mybatis-plus.global-config.db-config.table-prefix`）は、ソースでは確かめていない。MyBatis-Flex、通用 Mapper、io.mybatis のテーブル名の規則は確かめていないので、推定しない
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 1 件。1 件を直した（この記録と同じコミット）
  - ライブラリの型を継承した mapper かサービスのクラスがあると、検索と関係なく、すべての画面と Markdown に同じ注記が出ていた。毎回出る注記は読まれなくなり、本当に漏れがあるときに見落とされる。MyBatis-Plus の文はエンティティからテーブルを推定し、テーブルを指定した検索では、そのテーブルと一致するときだけ注記に数えるようにした。SQL の見つからない mapper の呼び出しの数も、同じ規則で数える

## 2026-12-06 MyBatis-Plus の文のテーブルの推定のデバッグ

- 観点: 技術的な正しさ（テーブルを指定した検索で、関係のある注記が消える漏れ）、日本語の表記、横展開
- 範囲: 前回の変更の、MyBatis-Plus の文のテーブルの推定（`LibraryMappers`、`ConfigProperties`）と注記の数え方（`WebServer` の `gaps`、`SearchQuery`）、警告の文言（`MapperScanner`）。宣言したメソッド、Wrapper の副問い合わせ、mybatis-plus-join、設定ファイルが複数あるとき、schema を書いたフォルダを作って確かめた。schema の付け方、`BaseMapper` のメソッド、Wrapper のメソッドは MyBatis-Plus のソース（3.0 のブランチの `TableInfoHelper`、`GlobalConfig`、`BaseMapper`、`Func`、`Join`、`Update`）で、mybatis-plus-join の型のパッケージは、そのソース（`MPJBaseMapper`、`JoinMapper`）で確かめた。画面での表示は確かめていない（注記の文言と出し方は前回から変えていない）
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 5 件。5 件を直した（この記録と同じコミット）
  - mapper に書いた、XML も注釈も無いメソッドの呼び出しにも、エンティティのテーブルを当てていた。ライブラリが作る文ではないので、ほかのテーブルを使うことがある。`BaseMapper` のメソッドの呼び出しだけにテーブルを当てるようにし、警告でもライブラリが作る文と分けて書くようにした
  - Wrapper の `inSql` や `apply` に書いた SQL のテーブル（副問い合わせの `orders` など）を見ていなかった。`table:orders` の検索で、その文の注記が出なかった
  - mybatis-plus-join の `MPJBaseMapper` を継承した mapper を、ライブラリの型として見つけていなかった。`selectJoinList` などの呼び出しを、警告にも注記にも出さなかった
  - `application.yml` と `application-prod.yml` で `table-prefix` が違うとき、先に読んだファイルの値で推定していた。どちらを使うかは起動のしかたで決まるので、推定しないようにした。Java のコードと Spring の XML で設定したときも同じにした
  - `@TableName` と `db-config` の schema を、テーブル名の前に付けていなかった

## 2026-12-06 c0b9de1 からの変更のセルフレビューとデバッグ

- 観点: 日本語の表記、技術的な正しさ（調べ漏れの注記が消える漏れ）、横展開
- 範囲: c0b9de1 からのコミットしていない変更のすべて（`CallerFinder`、`LibraryMappers`、`ConfigProperties`、`MapperScanner`、`SearchQuery`、`WebServer`、`app.js`、README、テスト）。画面では SQL の一覧の注記（`table:orders`、`table:customers`、`-called:yes`）と警告の一覧の文言を確かめた。CRUD 表と影響範囲は、サーバーが返す注記の値だけを確かめ、画面は見ていない。ドキュメントのコメントの置き場所の誤りは、変更していないファイル（`CallGraph`、`WebServer`）も直した
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 6 件。6 件を直した（この記録と同じコミット）
  - 1 つの `application.yml` の中で、`---` で区切ったプロファイルごとに `table-prefix` が違うと、最初の値で推定していた
  - `db-config: { table-prefix: t_ }` のように 1 行に書いた設定を読まずに、既定の規則でテーブル名を推定していた
  - `bootstrap.yml` を読んでいなかったので、Nacos などの設定サーバーから設定を読むプロジェクトでも推定していた。手元のファイルでは値が分からないので、推定しないようにした
  - SQL の一覧の `called:no` の注意を、そのときの検索窓の文字から決めていたので、検索窓を書き換えてから一覧の表示を切り替えると、検索した条件と合わなくなった。`-called:yes` の検索でも注意を出すようにした
  - `app.js` の `gapText` と `CallerFinder` の `inheritedMapperName` で、前の関数のドキュメントのコメントが新しく足した関数の上に残っていた
  - 変更していない `CallGraph`、`WebServer`、`app.js` にも、ドキュメントのコメントが 2 つ重なった所や、別の宣言の上に離れて残った所があった

## 2026-12-06 コードベース全体のリファクタリングの見直し

- 観点: 技術的な正しさ（呼び出し元の漏れと誤り）、横展開（同じ知識を複数の場所に書いていないか）、日本語の表記
- 範囲: `src/main/java` と `src/main/resources/web` の全体。行数の多いクラス（`WebServer`、`CallGraph`、`CallerFinder`、`VariableTracer`、`ExprEvaluator`）と `app.js` は、メソッドの一覧と、import を読む所と検索の書き方を扱う所を読んだ。`CallGraph`、`CallerFinder`、`VariableTracer` の型の推定のほかの部分、SQL の解析（`sql/`）、テストのコードは対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）。勧めないとしたものが 2 件（`app.js` を複数のファイルに分けること、`CallerFinder` と `CallGraph` を 1 つにまとめること）
  - 型の単純名を import から決める処理が 5 つのクラスの 12 か所にあり、優先の順番がそろっていなかった。`CallerFinder` では `*` の import を同じパッケージより先に見ていて、名指しの import と `*` の import を同じ重みで扱う所もあった。同じ単純名の mapper が 2 つあると、もう一方の mapper の呼び出し元に出すことや、親クラスのフィールドからの呼び出しが漏れることがあった。static import も名指しのものより先に `*` のものを見ていた。`Imports` にまとめ、Java と同じ順番にした
  - 絞り込みの条件の名前（`table:`、`cond:` など）を、`SearchQuery` と `app.js` の両方に書いていた。`SearchQuery` の一覧をページに埋め込み、`app.js` はそれを使うようにした。検索語の区切り方（`"..."` の扱い）は、画面で入力のたびに使うので、両方に残した
  - `WebServer` が 2,100 行あり、HTTP の受け付けと、呼び出しの木の作り置き、影響範囲と呼び出しの流れの JSON、CSV の書き方が 1 つのクラスに入っていた。`CallGraphCache`、`GraphJson`、`ImpactJson`、`Csv` に分けた

## 2026-12-06 リファクタリングのセルフレビューとデバッグ

- 観点: 技術的な正しさ（呼び出し元の漏れと誤り、速さ）、横展開、日本語の表記
- 範囲: 5b91b4b からのコミットしていない変更のすべて（`Imports` と、それを使う `CallGraph`、`CallerFinder`、`ExprEvaluator`、`VariableTracer`、`LibraryMappers`、`SearchQuery`、`WebServer` から分けた 4 つのクラス、`app.js`、`index.html`、README、テスト）。同じ単純名の型が 2 つあるときの境界の場合（入れ子の型の import、パッケージの無いファイル、同じパッケージの mapper ではないクラス、呼び出しの木、定数のクラス）を試験用のソースで動かした。大きなプロジェクトで、読み込みと呼び出しの木を作る時間を変更前と比べた（どちらも変わらない）。画面では「条件を組み立てる」が検索欄の条件を読み取る所だけを確かめた
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 1 件。1 件を直した（この記録と同じコミット）。境界の場合のテストを 5 件足した
  - `app.js` で、絞り込みの条件の名前かどうかを `Object.hasOwn` で調べていた。`app.js` のほかの所は新しいブラウザでしか動かない書き方を使っていないので、古いブラウザ（Chrome 92 以前など）でも動く `Object.prototype.hasOwnProperty.call` にした

## 2026-12-07 呼び出しの書き方の網羅のデバッグ

- 観点: 技術的な正しさ（呼び出し元と呼び出しの木の漏れ）、横展開、日本語の表記
- 範囲: `CallerFinder`、`CallGraph`、`Declarations`。mapper の呼び出しの書き方 30 種類（`var`、メソッド参照、条件演算子、`Outer.this`、try-with-resources、ラムダ、無名クラス、ローカルクラス、enum、switch 式、パターン変数、レコード、`Optional`、`CompletableFuture`、`super.`、引数のクラスを返すヘルパーなど）を試験用のソースに書き、呼び出し元の検索と呼び出しの木の両方で見つかるかを確かめた。手元の試験用のプロジェクトで呼び出し元が見つからない文を一覧にし、ソースの中に同じ id を呼ぶ所が無いかも調べた（漏れは無かった）。`${...}` の値をたどる `VariableTracer` は対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 2 件。2 件を直した（この記録と同じコミット）
  - `super.userMapper.find()` と `super.getUserMapper().find()` を、呼び出し元の検索が見つけていなかった（呼び出しの木は見つけていた）。`this.` と同じに読むようにした
  - `SpringUtils.getBean(UserMapper.class)` のように名前が `getBean` か `getMapper` のものは読んでいたが、プロジェクトで書いた `<T> T bean(Class<T> type)` のようなヘルパーの戻り値の型が決まらず、呼び出し元にも呼び出しの木にも出ず、警告も出ていなかった。ソースからこの形のメソッドを集め、引数のクラスを戻り値の型にするようにした

## 2026-12-07 SQL の読み取りと `${...}` の値のデバッグ

- 観点: 技術的な正しさ（テーブルと列の読み取り、`${...}` の値の漏れ）、横展開、日本語の表記
- 範囲: `SqlAnalyzer`（WITH、UPDATE と DELETE の JOIN、upsert、MERGE、LATERAL、APPLY、CONNECT BY、ストアドプロシージャの呼び出し、FROM に書いた関数など）、`VariableTracer` と `ExprEvaluator`（`${...}` に渡す値の書き方 33 種類。ヘルパーと `super.` からの呼び出し、複数行の呼び出し、ラムダ、switch 式、テキストブロック、static import、enum のフィールドなど）、`Gaps` と `app.js` の「ここに入っていません」の注記。手元の試験用のプロジェクトで、変更の前と後の結果（テーブル、呼び出し元、`${...}` の値）と、読み込みと呼び出しの木を作る時間を比べた（試験用に足したソースのほかは変わらず、時間も変わらない）。画面ではプロシージャを呼ぶ文の注記を SQL の一覧、CRUD 表、影響範囲で確かめた。`CallerFinder` と `CallGraph` は前回の記録で見たので対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）。Oracle の `INSERT ALL` は構文解析できず、列が分からない（テーブルは推定し、構文解析できなかった文として表示しているので、直さない）
  - `CALL p(?)`、`EXEC p ?` と、FROM や JOIN に書いた関数（`TABLE(f(?))`、`FROM f(?)`）の中で使うテーブルが分からないのに、注意も注記も出ていなかった。テーブルが 1 つも無い文になり、CRUD 表とテーブルの条件の検索に入らないことに気づけなかった。呼んでいる名前を文の注意に出し、テーブルの条件で検索したときの「ここに入っていません」の注記に数えるようにした
  - `${...}` に enum の定数のフィールドを渡す書き方（`Sort.NAME.column`、`Sort.NAME.getColumn()`、Lombok の `@Getter`、enum の型の変数の `sort.getColumn()`）の値が決まらなかった。定数の引数とフィールドの初期値から読むようにした
  - Provider の SQL で、enum の定数の `name()` とフィールドが `${式}` のまま残っていた。`${...}` の値と同じ規則で読むようにし、規則を `EnumFields` にまとめた

## 2026-12-07 公開されている MyBatis のプロジェクトとの突き合わせによるデバッグ

- 観点: 技術的な正しさ（呼び出し元と呼び出しの木の漏れ、知らせずに抜ける呼び出し）、横展開、日本語の表記
- 範囲: 前半は、手で書いた試験用のソースで、上の経路の書き方 28 種類、SqlSession に id を渡す書き方 18 種類、読み込むファイルの選び方を試した。後半は、公開されている 6 本のプロジェクト（RuoYi、RuoYi-Vue、mall、JeecgBoot、jpetstore-6、ruoyi-vue-pro。Java と XML と設定ファイルだけを取得）を読み込み、2 つの方法で漏れの候補を一覧にした。1 つは、文の id と同じ名前のメソッドを呼んでいる所を文字列で探し、呼び出し元の検索、呼び出しの木、SQL の見つからない呼び出しのどれにも入っていない所を出す方法。もう 1 つは、受け手の名前がプロジェクトのクラス名に対応する呼び出し（`userService.find()` と `UserService`）で、呼び出しの木に入っていない所を出す方法。どちらも、名前の重なるサービスのメソッドやテストのモックが候補に混じるので、候補は目で見て分けた。`${...}` の値をたどる処理は、条件演算子の id のほかは対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 7 件。6 件を直した（この記録と同じコミット）。1 件は直さない（理由: 下に書く）
  - `holder.new Inner()` で作った内部クラスのメソッドの呼び出しが、呼び出しの木に入っていなかった。`Holder.Inner i = holder.new Inner();` のように型を書いても、作った式の `Inner` を型にしていたので、ほかのクラスのファイルで型が決まらなかった
  - SqlSession に渡す id の一部を条件演算子で選ぶ書き方（`NS + (admin ? "findAll" : "findMine")`）が、どちらの文の呼び出し元にも入っていなかった。README には、条件演算子で選ぶ id は両方の id を呼び出すと書いていた
  - SqlSession に渡した id の値が決まらない呼び出し（メソッドの戻り値から組み立てた id、条件演算子の片方）は、警告も出さずに結果から抜けていた。警告に出すようにした
  - RuoYi の `SpringUtils.getAopProxy(this).selectDeptList(dept)` のように、渡した値と同じ型を返すメソッド（`<T> T getAopProxy(T invoker)`）の戻り値の型が決まらず、呼び出しの木に入っていなかった。RuoYi では、データ権限を確かめるメソッド（`checkDeptDataScope` など）から一覧のメソッドへの呼び出しが、影響範囲の経路から抜けていた
  - JeecgBoot に入っている xxl-job の `XxlJobAdminBootstrap.getInstance().getXxlJobLogMapper().load(id)` のように、ほかのクラスのメソッドの戻り値をつないだ式からの mapper の呼び出しが、呼び出し元の検索から抜けていた（25 か所。呼び出しの木は見つけていた）。この文は `called:no` の絞り込みで、使われていない文として出ていた
  - 型が決まらない式から、文の id と同じ名前のメソッドを呼んでいる所を、警告に出すようにした。初めは、名前が同じだけの呼び出しをすべて数えたので、ruoyi-vue-pro で 186 か所になり、本当の漏れは 1 つも含まれていなかった。式に mapper か dao の語があるものに絞り、Mockito の `verify(...)` と `when(...)` を除いた。6 本では、警告は ruoyi-vue-pro の 1 か所だけになった（id の値が決まらない SqlSession の呼び出しの警告と同じ行なので、そちらにだけ出す）
  - jpetstore-6 の `order.getLineItems().forEach(lineItem -> ...)` のように、メソッドの戻り値のリストの要素を受け取るラムダの引数は、型が決まらない。6 本では、呼んでいるのがエンティティの getter と setter だけで、SQL の経路に関係しないので、直さない

## 2026-12-07 JavaParser の Symbol Solver との突き合わせ

- 観点: 技術的な正しさ（呼び出し元と呼び出しの木の、mapper の呼び出しの漏れと誤り）
- 範囲: 前の節と同じ公開されている 6 本のプロジェクトで、文の id と同じ名前のメソッドを、受け手を書いて呼んでいる所すべて。呼び出し元の検索か呼び出しの木に入っているかと、JavaParser の Symbol Solver（javaparser-symbol-solver-core 3.27.0）で解いた受け手の型が mapper かを比べた。Symbol Solver には依存ライブラリの jar を渡さず、JDK とプロジェクトのソースだけで型を解かせた。SqlSession に文字列の id を渡す呼び出しは、Symbol Solver では比べられないので対象外
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 1 件。直した（この記録と同じコミット）。Symbol Solver だけが mapper の呼び出しと解いた所（いまの作りの漏れの候補）は、6 本とも 0 か所だった
  - 親クラスの型引数に mapper を書いたクラス（`ServiceImpl<SysDictMapper, SysDict>`）で、クラスの名前から static メソッドを呼ぶ所（JeecgBoot の `ResourceUtil.queryManyDictByKeys(...)`）を、型引数の mapper の呼び出しにしていた。宣言の見えない名前を親クラスのフィールドかもしれないとして扱い、型引数の mapper に同じ id の文があれば、その文を呼ぶものとしていたため。import などからクラスの名前と分かる名前は、親クラスのフィールドに見つからなければ、型引数の mapper の呼び出しにしないようにした

## 2026-12-07 Symbol Solver を使った呼び出しの木の突き合わせ

- 観点: 技術的な正しさ（呼び出しの木の漏れ）、横展開（呼び出し元の検索、Provider の SQL、${...} の値の読み方）、日本語の表記
- 範囲: 公開されている 5 本のプロジェクト（RuoYi、RuoYi-Vue、mall、JeecgBoot、jpetstore-6）の、テストを除く Java のソースのメソッドの呼び出し。JavaParser の Symbol Solver が呼び出し先をプロジェクトのメソッドと解いた呼び出しごとに、呼び出しの木にその行の辺があるかを確かめた。Symbol Solver が解けない呼び出し（依存ライブラリの型を通るもの、Lombok の getter など）は対象外。ruoyi-vue-pro は Symbol Solver の実行に時間がかかるので対象外（直す前と後で、消えた辺が無いことだけを確かめた）
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 6 件。5 件を直した（この記録と同じコミット）。1 件は直さない（理由: 下に書く）。直したあと、呼び出しの木に無い辺は、jpetstore-6 で 6 か所、RuoYi で 6 か所、RuoYi-Vue で 5 か所、mall で 0 か所、JeecgBoot で 2 か所になり、どれも直さない 1 件にあたる。直す前は JeecgBoot だけで 915 か所あった。6 本と試験用のフォルダで、直す前にあった辺はどれも残った
  - 同じ名前と同じ数の引数のオーバーロードは、片方の呼び出し元しか呼び出しの木に入れていなかった（jpetstore-6 の `Order.addLineItem(CartItem)` と `addLineItem(LineItem)`）。README には、引数の数が同じオーバーロードは区別しないと書いていた
  - catch の引数からの呼び出しが呼び出しの木に入っていなかった（RuoYi の `catch (CaptchaException e) { e.getMessage(); }`）。catch の引数の型を、いつも分からないものとしていたため
  - 小文字で始まるクラスの名前（JeecgBoot の `oConvertUtils`）から呼ぶ static メソッドが、呼び出しの木に入っていなかった。JeecgBoot の 915 か所のほとんどがこれにあたる。宣言の無い小文字の名前を、親クラスのフィールドとして扱っていたため。呼び出し元の検索、Provider の SQL、`${...}` の値でも、大文字で始まる名前しかクラスの名前として読んでいなかったので、合わせて直した
  - enum の定数の引数に書いた呼び出し（JeecgBoot に入っている xxl-job の `DO_NOTHING(I18nUtil.getString("..."))`）と、enum の中で enum の名前を付けずに書いた定数からの呼び出し（`MINISTER.getName()`）が、呼び出しの木に入っていなかった
  - 親クラスで宣言した入れ子のクラスを子クラスで名前だけで書いたもの（JeecgBoot の `QueryTable`）からの呼び出しが、呼び出しの木に入っていなかった。`${...}` の値でも、そのクラスの定数（`Cols.NAME`）の値を読めていなかったので、合わせて直した
  - メソッドが返すリストや配列の要素を受け取るラムダの引数（RuoYi の `user.getRoles().forEach(role -> ...)`）と、`Map.Entry` の `getValue()` の型は決まらない。5 本では、呼んでいるのがエンティティの getter だけで、SQL の経路に関係しないので、直さない

## 2026-12-07 画面の使い勝手のレビュー

- 観点: 操作の流れと画面の作り、日本語の表記
- 範囲: 画面の全体（最初の画面、読み込み、検索、SQL の一覧と詳細の欄、CRUD 表、影響範囲）。RuoYi-Vue を読み込み、1440×900 の画面で操作した。列の使われ方の表、呼び出しの流れ、ソースのタブ、条件を組み立てる画面、設定と警告の画面は、操作していない
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 9 件。5 件は 7e521a1 で、3 件はこの結果を書き直したコミットで直した。1 件は直していない（理由: 利用者が直す指摘を選び、この 1 件は選ばなかったため）
  - 最初の画面の「はじめに」が、影響範囲と呼び出しの流れに触れていなかった。手順に 1 行足した
  - 読み込み中も、画面の下の欄が「フォルダを指定して読み込んでください。」のままだった。読み込み中は「読み込んでいます…」を、読み込めなかったときは「読み込めませんでした。」を出すようにした
  - フォルダの欄と「最近読み込んだフォルダ」のボタンがパスを先頭から表示するので、長いパスでは末尾のフォルダの名前が隠れ、3 件とも同じ書き出しで見分けられなかった。フォルダの欄は末尾が見えるように表示し、ボタンにはフォルダの名前を先に出すようにした
  - 影響範囲と CRUD 表を出す一覧の欄が、1440 幅でも 530px ほどで、影響範囲の経路が 2 行に折り返していた。一覧のタブの右端に「広げる」を付けた
  - 右の欄が狭いと、SQL の上のタブとチェックボックスの並びが右端で切れていた（「広げる」を確かめていて見つけた）。チェックボックスを次の行に送るようにした
  - 直していない: ファイルの一覧が、最初は SQL の無い Java のファイルまですべて並べる
  - 詳細の欄に、解析できた文でも「構文解析: OK」の行が出ていた。解析できなかった文の理由の行が目に付くように、解析できた文では出さないようにした（あとのコミット）
  - テーブル名で検索すると、`sys_user` で `sys_user_role` の文も当たり、`table:` の条件を知らないとテーブルで絞れなかった。検索語がテーブルの名前と同じで、名前にその語を含むほかのテーブルもあるときは、検索欄の下に `table:` の条件に置き換えるボタンを出すようにした（あとのコミット）
  - 一覧の欄と SQL のタブの上の案内が長かった。押したときの動きを見れば分かる説明を外して短くした（あとのコミット）

## 2026-12-14 ${...} の値を入れた SQL と、呼び出し元の型の決め方のデバッグ

- 観点: 技術的な正しさ（調べ漏れ）、横展開
- 範囲: コミット 3e8acf6 の `MapperScanner.valueSqls`、`columnDot` の Java と `app.js` の一致、`Declarations` の要素の型。小さな mapper と Java を置いて CLI で、`${...}` に値を渡す書き方、呼び出しの書き方 12 種、SQL の構文 8 種を確かめた。ファイルを返す API は、読み込んだファイルの一覧にあるものだけを返すことを読んで確かめた。画面、速度、JSqlParser の中の動きは対象外
- モデル: claude-sonnet-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件を直した（この記録と同じコミット）
  - `${table}` と `${orderBy}` のように値が複数ある `${...}` が並び、組み合わせが 64 通りを超えると、後ろの値（switch の default の値など）のテーブルが検索と CRUD 表から落ちていた。上限を超えるときは、どの値も 1 回は入るように SQL を作る
  - 同じ SQL ができる組み合わせも上限に数え、実際には落ちていないのに「打ち切りました」と注意を出すことがあった
  - `Optional.of(mapper).map(m -> m.find())` や `List.of(a, b).forEach(...)` のように、変数を渡して作った入れ物のラムダの引数の型を決められず、呼び出し元に入らなかった（警告も出なかった）
  - Provider のメソッドがループ（`for (...) s.WHERE("c" + i + ...)`）で足す句は、1 回分だけ含めているのに、そのことを知らせていなかった。注意に出すようにした
  - ソースの日本語（コメントと画面の文言、`src/main` の 2,936 行）を yomiyasu（nanaism/yomiyasu）の lint で点検した。候補は 1 件（「必要な版」を「必要なバージョン」に直した）。ほかに、比喩、感嘆符、絵文字、飾りの記号（矢印は経路とキーの表記なので残した）は見つからなかった
  - 直していない: 値を足して書き換えた変数（`t = "base"; t = t + "_x";`）の値は決まらないとして、`${...}` の値の詳細に出すだけにしている

## 2026-12-14 設定ファイルの値と、<bind> と <foreach> の名前のデバッグ

- 観点: 技術的な正しさ（調べ漏れ）、横展開
- 範囲: `ConfigProperties` の Spring Boot の設定ファイルの読み方、`SqlResolver` の `${...}` の置き換え、`VariableTracer` の `${...}` の値の注記。小さな mapper と Java と設定ファイルを置いて CLI で確かめた。SQL の構文（CTE、EXISTS、UPDATE と DELETE の結合、INSERT SELECT、MERGE など）、検索の条件の変わった入力、CSV、API の Host と合言葉の確認も試したが、指摘は無かった
- モデル: 記録していない
- 結果: 指摘 2 件。2 件を直した（この記録と同じコミット）
  - `mybatis.configuration-properties` の値が `application.properties` と `application-dev.properties`、または yml の `---` で分けたプロファイルで違うと、1 つの値（ファイルの名前で先に並ぶもの）だけを使い、ほかの値のテーブルが検索と CRUD 表から落ちていた。警告も出なかった。最初の値を表示に使い、ほかの値を入れた SQL も解析に含め、値が違うことを警告に出すようにした。`{ }` や `[ ]` で書いた値は読まないので、そのことも警告に出す
  - `<bind>` で作った名前と `<foreach>` の item と index を `${...}` に書くと、詳細に「引数が無いので、実行するとエラーになる名前です」や「引数に、この名前はありません」と、誤った注記を出していた。`<bind>` の値が文字列ならその値を、引数の名前ならその引数の値を出し、`<foreach>` の名前は collection の要素であることを出すようにした
  - 直していない: コンストラクターの引数で渡した値（`new Q("t")`）と、`<foreach>` の要素の値は、たどらない

## 2026-12-14 MyBatis が文に入れる名前と、呼び出し元の書き方のデバッグ

- 観点: 技術的な正しさ（調べ漏れ）、横展開
- 範囲: `VariableTracer` の `${...}` の名前と引数の結び付け、`<include>` の `<property>`、`CallerFinder` の呼び出しの書き方（メソッド参照、mapper の default メソッド、ラムダ、キャスト）。小さな mapper と Java を置いて CLI で確かめた
- モデル: 記録していない
- 結果: 指摘 1 件。直した（この記録と同じコミット）
  - `${_parameter.table}` や `${_parameter.t}` のように、MyBatis が入れる `_parameter` を通して引数の値を書くと、値をたどらず、引数の名前と取り違えた注記を出していた。`${_databaseId}` にも「引数が無いので、実行するとエラーになる名前です」と出していた。`_parameter.x` は引数の `x` としてたどり、`_parameter` そのものと `_databaseId` には、それが何の値かを注記に出すようにした

## 2026-12-14 列の使われ方、resultMap の select、アノテーションと Provider の SQL の確認

- 観点: 技術的な正しさ（調べ漏れ）
- 範囲: `SqlAnalyzer` の列と句（JOIN、副問い合わせ、派生テーブル、UNION、複数のテーブルの DELETE、ON DUPLICATE KEY UPDATE など 15 種）、引用符と大文字小文字の違うテーブル名の検索、`NestedSelects` の resultMap の select（extends、discriminator、ほかの mapper の文）、アノテーションの SQL（定数の連結、別のクラスの定数、テキストブロック、`<script>`）、Provider の SQL（StringBuilder、`new SQL() {{ }}`）。小さな mapper と Java を置いて CLI で確かめた
- モデル: 記録していない
- 結果: 新しい指摘は無かった
  - 気づいたが直していない: 1 行に別々の mapper のメソッドの呼び出しが 2 つあり、どちらも同じ文を resultMap の select で実行するとき、その文の呼び出し元には、その行を経由する文の 1 つだけを出す（行は漏れず、実行する文の一覧には 2 つとも出る）

## 2026-12-15 mapper XML の書き方の確認と、JPA のクエリの読み込み

- 観点: 技術的な正しさ（調べ漏れ）、壊れた入力への強さ
- 範囲: mapper XML の動的 SQL（`<where>`、`<set>`、`<trim>`、入れ子の `<foreach>`、`<choose>`、CDATA、コメント）と、方言ごとの SQL（REPLACE、INSERT IGNORE、ON CONFLICT、TRUNCATE、Oracle の `(+)` と CONNECT BY、LATERAL、FOR UPDATE、DELETE USING、MERGE、CREATE TEMP TABLE AS、ウィンドウ関数）、Shift_JIS と BOM 付きの XML、壊れた XML と Java、id の重複、`:name` と `?1` の引数。小さな mapper と Java を置いて CLI で確かめた。そのあと Spring Data JPA のリポジトリと名前付きクエリを読む処理を足した
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: mapper XML の確認では新しい指摘は無かった。JPA の `@Query`、メソッド名から作るクエリ、名前付きクエリを読むようにした（`JpaQueryTest`）
  - そのあと、`JpaRepository` から受け継ぐ `save` や `findById` と、共通のリポジトリに書いたメソッドも、呼び出し元が見つかったものを文にするようにした
  - `EntityManager` の `createQuery`、`createNativeQuery`、`createNamedQuery` も読むようにした。名前が Repository で終わるだけの MyBatis の mapper は、JPA のリポジトリにしない
  - `orm.xml` の `named-query` と `named-native-query` も読むようにした。テーブルと列の対応は、まだアノテーションからだけ読む
  - `@Id` を getter に書いたエンティティ（JPA の AccessType.PROPERTY）は、getter のアノテーションで列を決めるようにした。前は列を 1 つも読まず、JPQL のフィールドの名前がそのまま列の名前になっていた
  - spring-petclinic で確かめて、次を直した。`mappedBy` の無い `@OneToMany` に `@JoinColumn` を書いた関連を、中間のテーブル（`owners_pets`）でつないでいた。`@JoinTable` の `joinColumns` と `inverseJoinColumns` の列の名前を読まず、既定の名前にしていた。`Repository` だけを継承して書いた `findAll()` が一覧に無かった。引数の違う同じ名前のメソッド（`findAll()` と `findAll(Pageable)`）で、id の重複の警告が出ていた
  - shopizer で確かめて、次を直した。リポジトリの部品（`CategoryRepositoryCustom` と `CategoryRepositoryImpl`）のメソッドを、メソッドの名前のクエリ（`countProductsByCategories`）にしていたのと、SQL の見つからない呼び出しの警告に出していた。`JpaRepository` の `flush` の呼び出しも同じ警告に出していた
  - shopizer の `CategoryRepositoryImpl` のように、`if` と `else` の両方で `StringBuilder` に JPQL を足すクエリは、すべての側の文字列をつなげて構文解析できない文にしていた。`EntityManager` のクエリは、分かれ道の側ごとに SQL を作って解析するようにした（`ExprEvaluator.useIfBranch`）。`createNamedQuery` の見つからない名前の警告が、`orm.xml` を読まないと書いていたのも直した
  - 同じことが MyBatis の Provider の SQL でも起きていた（`if (dept == null) where ... else join ...` が `where ... join ...` になり、推定で読んでいた）。Provider の SQL も分かれ道の側ごとに解析するようにした（`ProviderIfElseTest`）。2 つの処理で使う読み方は `ExprEvaluator.eachIfBranch` にまとめた
  - shopizer の `@Query` の 22 件が構文解析できず、推定で読んでいた。Spring Data の `like %?2%` と、Hibernate のネイティブ SQL の `{h-schema}` が原因だったので、どちらも外して解析するようにした。shopizer の JPA の文は、すべて構文解析できるようになった
  - spring-data-examples の jpa で確かめて、次を足した。`@Procedure` と `@NamedStoredProcedureQuery` のストアドプロシージャ（前は SQL の見つからない呼び出しの警告に出ていた）、Specification を渡す `update`、Spring Data Envers の `findRevisions`、ベクトル検索の `Near` と `Within`（前は `embeddingNear` という無い列にしていた）
  - spring-data-examples のように、いくつものアプリを 1 つのフォルダに置くと、同じ名前のエンティティ（`Customer` が 6 つ）の最初の 1 つで JPQL を書き換え、別のアプリのテーブルと列にしていた。リポジトリのエンティティか、近いフォルダのエンティティを選ぶようにした。同じ名前の名前付きクエリも、エンティティごとに分けて持つようにした。エンティティを namespace にした名前付きクエリの文があると、エンティティの setter の呼び出しを「SQL の見つからない呼び出し」の警告に出していたのも直した
  - まだ読まないもの: Criteria API、`orm.xml` に書いたテーブルと列の対応。README の「対応する JPA の書き方」に書いた

## 2026-12-15 公開されている MyBatis と JPA のアプリでの確認

- 範囲: spring-boot-realworld-example-app（MyBatis）、eladmin（JPA）、mall（MyBatis と MyBatis Generator）を読み込み、呼び出し元の無い文と警告を見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: realworld と eladmin では、すべての文に呼び出し元があり、警告も推定で読んだ文も無かった。eladmin の `@ManyToMany` の結合のテーブル（`sys_users_roles`）も `save` と JPQL の文に入っていた
  - mall の `PmsProductServiceImpl` は、`dao.getClass().getMethod("insertList", List.class).invoke(dao, list)` のように、リフレクションで 7 つの DAO の `insertList` を呼んでいた。この 7 つの文には呼び出し元が無く、影響範囲にも入らず、警告も出ていなかった。リフレクションで探すメソッドを呼び出し元にし、`Object` の引数の DAO は、同じクラスの中でそのメソッドを呼んだ所で渡した値の型から決めるようにした（`ReflectionCallTest`）。決まらないときは、型が決まらない呼び出しの警告に出す
  - 呼び出しの木（`CallGraph`）には、リフレクションの呼び出しを足していない。影響範囲は呼び出し元から始めるので、上の変更で `create` や `update` から API までたどれる。`${...}` の値（`VariableTracer`）は、`invoke` に渡す値を `Object` の配列として読むことになるので、たどっていない
  - mall、litemall、newbee-mall の MyBatis Generator の mapper は、呼び出し元の無い文がどれも使っていない生成のメソッドで、呼び出し元の数もソースの呼び出しの数と合っていた

## 2026-12-17 mybatis-plus-samples での確認と、BaseMapper から受け継ぐメソッドの文

- 観点: 技術的な正しさ（調べ漏れ）
- 範囲: mybatis-plus-samples の 32 のサンプルを 1 つずつ読み込み、警告と呼び出し元を見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: `selectById` や `insert` のように `BaseMapper` から受け継ぐメソッドは、どのサンプルでも「SQL の見つからない mapper の呼び出し」の警告に出るだけで、一覧、CRUD 表、影響範囲に入っていなかった。MyBatis-Plus を使うアプリでは、多くの文がこれにあたる
  - エンティティのテーブルと列から、MyBatis-Plus が実行する SQL を推定して文にした（`MybatisPlusMethods`、`MybatisPlusMethodsTest`）。Spring Data の受け継ぐメソッドと同じく、呼び出し元のあるものだけを残す。resultMap のネストした `select` で実行するもの（mybatis-plus-sample-resultmap の `ManMapper.selectById`）も残す
  - 列の名前は `@TableId`、`@TableField`、`@TableLogic`、`@Version` と、設定ファイルの `map-underscore-to-camel-case`、`logic-delete-field` などから決める（`MybatisPlusTables.entity`）。`column-format` を設定したときは文を作らず、これまでどおり警告に出す
  - 設定ファイルによって `id-type` のようなテーブル名に関係ない値が違うだけで、テーブルを推定できないことにしていた。テーブル名にかかわる値（`table-prefix` など）が違うときだけにした
  - `ServiceImpl<ItemMapper, Item>` の中の `baseMapper.selectById(id)` を、`BaseMapper` を継承したすべての mapper の `selectById` の呼び出しにしていた。フィールドの名前の `baseMapper` から `BaseMapper` の型と推定していたためで、前から XML に `selectById` を書いた mapper があると起きていた。ライブラリのサービスが持つ mapper の名前では、名前から型を推定しないようにした（`CallerFinder`）。呼び出しの木（`CallGraph`）は親クラスのフィールドの型を推定しないので、同じことは起きていなかった（`MybatisPlusMethodsTest` の影響範囲で確かめた）
  - `@Sharding` を付けるために `User selectById(Long id);` と書き直しただけのメソッド（mybatis-plus-sample-sharding）を、mapper に書いたメソッドとして扱い、ライブラリが作る文ではないと警告していた。SQL の注釈も本体も無いメソッドは、ライブラリが作る文のままとした
  - まだ文にしないもの: `IService` と `ServiceImpl` から受け継ぐメソッド、`SqlInjector` で足したメソッド、Wrapper で組み立てる条件の列。README の「MyBatis-Plus の BaseMapper から受け継ぐメソッド」に書いた

## 2026-12-17 RuoYi-Vue-Plus での確認と、自前の共通 mapper を挟んだ MyBatis-Plus の mapper

- 観点: 技術的な正しさ（調べ漏れ）
- 範囲: RuoYi-Vue-Plus（dromara）を読み込み、警告、呼び出し元、影響範囲を見た。ほかの公開アプリ（eladmin、mall、litemall など）で文の数が変わらないことも確かめた
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: `BaseMapper` を受け継ぐメソッドの文が 7 件しか出ていなかった。直したあとは 346 件
  - `interface SysUserMapper extends BaseMapperPlus<SysUser, SysUserVo>` のように、自前の共通の mapper を挟んだ mapper を MyBatis-Plus の mapper と見ていなかった。ライブラリの型を最初に 1 つ見つけたところで探すのをやめていたためと、共通の mapper のエンティティが型変数のままだったため。共通の mapper を継承した型を探し、その型引数からエンティティを決めるようにした（`LibraryMappers`）。`MPJBaseMapper` を継承した mapper も `BaseMapper` を継承したものとして数える
  - 共通の mapper に書いた `selectList()` の default メソッドを mapper に書いたメソッドと見て、MyBatis-Plus が作る `selectList` を推定していなかった。ライブラリが作るメソッドと同じ名前の default メソッドは、SQL の注釈が無ければ、ライブラリが作る文を隠さないようにした
  - 設定のクラスの javadoc に書いた `DynamicTableNameInnerInterceptor` という名前を、テーブル名を動的に変える設定と見て、すべてのテーブルを推定できないことにしていた。`getDynamicTableName()` という名前のメソッドにも一致していた。コメントを除いた本文を見るようにし、名前の一致を厳しくした（`MybatisPlusTables`）
  - サービスから `selectVoById(id)` のような共通の mapper の default メソッドを呼んだ所が、どの文の呼び出し元にもなっていなかった。default メソッドの中で呼ぶ `selectById` などの文の呼び出し元にした。default メソッドの中で呼ぶ `Db.saveBatch` などは、`Db` が使う mapper のメソッドの呼び出し元にした（`CallerFinder`、`MybatisPlusMethods.DB_METHODS`）
  - 共通の mapper のファイルを、それを継承した mapper のファイルより先に読むと、共通の mapper と見ていなかった。`import a.*;` で共通の mapper を import した mapper も見つけていなかった。継承の関係が変わらなくなるまで読み直し、`*` の import からも型を決めるようにした（`CallerFinder`）
  - テストは `MybatisPlusCommonMapperTest`
  - まだ呼び出し元にしないもの: `userMapper.lambda().eq(...).exists()` のように mapper から作る Wrapper のメソッドの呼び出し（警告に出る）、サービスから直接呼んだ `Db` のメソッド、`IService` と `ServiceImpl` から受け継ぐメソッド

## 2026-12-17 MyBatis-Plus の IService と ServiceImpl から受け継ぐメソッド

- 観点: 技術的な正しさ（調べ漏れ）
- 範囲: mybatis-plus-samples と RuoYi-Vue-Plus の確認で残した、サービスから受け継ぐメソッドの呼び出し
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: `userService.getById(id)` のように、`IService` と `ServiceImpl` から受け継ぐメソッドを呼んだ所は、どの文の呼び出し元にもならず、サービスの型を継承していることだけを警告に出していた。MyBatis-Plus を使うアプリでは、コントローラーからサービスのこのメソッドを呼ぶことが多く、影響範囲が API まで届いていなかった
  - サービスを継承した型を探し、実装のクラスの型引数の mapper を決めるようにした（`CallerFinder.findServices`）。自前の共通の `BaseServiceImpl<M, T>` を挟んだクラスと、`*` の import で継承したものも見つける。受け継ぐメソッドを呼んだ所は、そのメソッドが使う mapper のメソッド（`getById` なら `selectById`、`saveBatch` なら `insert`）の呼び出し元にする。対応は `MybatisPlusMethods.SERVICE_METHODS` に書き、`Db` のメソッドと同じ表を使う
  - 実装のクラスが同じ名前と引数の数のメソッドを書き直したときは、そのメソッドの呼び出しとして、mapper の文の呼び出し元にしない
  - `lambdaQuery()`、`query()`、`lambdaUpdate()` などで条件を組み立てて実行する呼び出しは、続けて呼ぶメソッドで文が決まるので、「SQL の見つからない mapper の呼び出し」の警告に出す
  - mapper の文を推定できたサービスは、ライブラリの型の警告と画面の「ここに入っていません」の注記で数えない。推定できないとき（テーブルを推定できないときなど）は、これまでどおり警告と注記に出す（`LibraryReport.warnServices`）
  - 影響範囲は呼び出し元から始めるので、`CallGraph` には足さずに API までたどれる
  - テストは `MybatisPlusServiceTest`。サンプルの図書館の `LoanService` も `ServiceImpl` を継承させ、`list()` を呼ぶ API を足した
  - まだ呼び出し元にしないもの: サービスから直接呼んだ `Db` のメソッド、`userMapper.lambda()` のように mapper から作る Wrapper のメソッドの呼び出し

## 2026-12-17 JDBC と JdbcTemplate に渡した SQL

- 観点: 対応する書き方を増やす
- 範囲: mapper も JPA も使わず、JDBC や Spring の `JdbcTemplate` に SQL を渡すコード。spring-data-examples、RuoYi-Vue-Plus、mybatis-plus-samples で、読んだ文と読まなかった呼び出しを見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: `jdbcTemplate.queryForList("SELECT ...")` や `conn.prepareStatement("...")` の SQL は、一覧、検索、CRUD 表、影響範囲のどこにも出ていなかった。そのことの警告も出ていなかった
  - `JdbcQueryReader` を足し、java.sql の `Connection` と `Statement`、Spring の `JdbcTemplate`、`NamedParameterJdbcTemplate`、`JdbcClient` に渡した文字列を文にした。文字列は `ExprEvaluator` で読み、文の namespace と id と呼び出し元は、`EntityManager` の `createNativeQuery` と同じにした（`JdbcQueryTest`）
  - 呼んだ変数の型は `Declarations` で宣言から決める。宣言の見つからない親クラスのフィールドは、`jdbcTemplate` のような名前から決める。MongoTemplate の `update` や Executor の `execute` のように、同じ名前のメソッドを持つほかの型は数えない
  - `jdbcTemplate.update(con -> con.prepareStatement(sql, ...), keyHolder)` の `con` は、型を書かないラムダの引数なので型が決まらなかった。JdbcTemplate のメソッドに渡したラムダの引数を `Connection` とした
  - `CREATE TABLE` などのテーブルを作る SQL を SELECT の文にしていた（`EntityManager` の `createNativeQuery` も同じ）。mapper XML の `<update>` と同じく UPDATE にした（`JpaQueryReader.statementType`）
  - 引数で受け取った SQL のように、値の分からない文字列を渡した所は警告に出す
  - サンプルの図書館に、`JdbcTemplate` で集計する `LoanReportDao` を足した
  - まだ読まないもの: R2DBC の `DatabaseClient`、jOOQ のように Java のコードで SQL を組み立てるライブラリ

## 2026-12-17 spring-framework-petclinic での JDBC の確認

- 観点: 技術的な正しさ（調べ漏れ）
- 範囲: spring-framework-petclinic の JDBC の実装（`JdbcOwnerRepositoryImpl` など）を読み込み、JDBC の文と呼び出し元を見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: `NamedParameterJdbcTemplate` に渡した 13 の SQL は読めていた。`SimpleJdbcInsert` の `executeAndReturnKey` で owners、pets、visits に行を足す所は、SQL を書かないので文にならず、警告も出ていなかった
  - 変数に入れたところで呼んだ `withTableName` などから、Spring が作る INSERT と、`SimpleJdbcCall` のプロシージャの呼び出しを推定して文にした（`JdbcQueryReader`、`JdbcQueryTest`）。テーブルの名前が分からないときは警告に出す

## 2026-12-18 MyBatis-Plus で Wrapper を組み立てて実行する呼び出し

- 観点: 技術的な正しさ（調べ漏れ）
- 範囲: `userService.lambdaQuery().eq(...).list()`、`ChainWrappers` と `new LambdaQueryChainWrapper<>(mapper)` で始める呼び出しと、RuoYi-Vue-Plus の `userMapper.lambda().eq(...).exists()`。RuoYi-Vue-Plus、mybatis-plus-samples、eladmin、mall、litemall、newbee-mall で、呼び出し元の数と警告を比べた
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: こうした呼び出しは呼び出し元にならず、サービスから始めたものは「SQL の見つからない mapper の呼び出し」、mapper の default メソッドから始めたものは「型が決まらない式から、文の id と同じ名前のメソッドを呼んでいる所」の警告に出ていた。RuoYi-Vue-Plus では後者が 40 か所あった
  - 最後に呼ぶメソッド（`list`、`one`、`count`、`exists`、`page`、`update`、`remove`）から、組み立てを始めたサービスか mapper までたどり、その mapper の文の呼び出し元にした（`CallerFinder.chainTargets`、`MybatisPlusMethods.CHAIN_ENDS`、`MybatisPlusChainTest`）。ローカル変数に入れた Wrapper は、変数の初期値からたどる
  - 自前の `LambdaCrudChainWrapper` のようなクラスは、そのメソッドの中で mapper の型のフィールドから呼ぶメソッドの文にした。はじめは `sqlSelect.setStringValue(...)` のような mapper でないフィールドの呼び出しも数えて、SQL の見つからない呼び出しの警告に出していたので、フィールドを mapper の型のものに絞った
  - RuoYi-Vue-Plus の呼び出し元は 655 から 753 に増え、型が決まらない呼び出しの警告は無くなった。ほかの 5 つのアプリでは、文と呼び出し元の数は変わらなかった
  - まだ呼び出し元にしないもの: サービスから直接呼んだ `Db` のメソッド、`Db.lambdaQuery(User.class)` のようにエンティティのクラスで始める組み立て

## 2026-12-18 芋道（ruoyi-vue-pro）での確認と、MPJBaseMapper を継承した共通の mapper

- 観点: 技術的な正しさ（調べ漏れ）
- 範囲: ruoyi-vue-pro（芋道）を読み込み、文の数、呼び出し元、警告を見た。mapper のほとんどが、mybatis-plus-join の `MPJBaseMapper` を継承した共通の `BaseMapperX<T>` を挟んでいる
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: `BaseMapperX` を挟んだ 610 個の mapper で、`BaseMapper` から受け継ぐ文（`selectById`、`insert` など）を推定していなかった。呼び出しはすべて「SQL の見つからない mapper の呼び出し」の警告に出ていた
  - `MPJBaseMapper` を継承した型は、mybatis-plus-join の型と MyBatis-Plus の `BaseMapper` の型の 2 つとして見つける。共通の型を継承した型を探す処理（`LibraryMappers.withSubtypes`）は、調べた型を名前だけで覚えていたので、2 つ目の MyBatis-Plus の分を調べていなかった。名前とライブラリの組で覚えるようにした（`MybatisPlusCommonMapperTest`）
  - 芋道の文は 265 から 4901 に、呼び出し元は 357 から 24763 に増えた。RuoYi-Vue-Plus の結果は変わらなかった

## 2026-12-18 ThingsBoard での JDBC と JPA の確認

- 観点: 技術的な正しさ（調べ漏れと、誤った警告）
- 範囲: ThingsBoard を読み込み、JDBC と `EntityManager` の読めない所の警告と、型が決まらない呼び出しの警告を 1 つずつ見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: JDBC の読めない所が 147、`EntityManager` が 18、型が決まらない呼び出しが 30 か所と出ていた。多くは SQL を実行しない所だった
  - 初期値を書かないフィールドに、コンストラクターや初期化のメソッドで代入した SQL（`this.removeQuery = citus ? REMOVE_CITUS : REMOVE;`、`String.format(TEMPLATE, ...)`）を読んでいなかった。代入した値を読むようにした。引数を代入したもの（セッターなど）は、値が決まらないとする（`ExprEvaluator.fieldAssignments`）。`${...}` の値も、`final` のフィールドにコンストラクターで代入した値を読む（`VariableTracer`、`FieldAssignmentTest`）
  - 条件演算子は、JDBC と JPA の SQL、Provider の SQL で、`if` と `else` と同じく分かれ道の側ごとに読むようにした。これまでは条件が成り立つ側だけを使い、もう一方のテーブルと列が入らなかった（`ModernSyntaxTest`、`JdbcQueryTest`）。SqlSession に渡す id も、条件演算子で選ぶ値を入れたローカル変数（`String id = f ? NS + "a" : NS + "b";`）なら、両方の文の呼び出しにする。これまでは id が決まらないとして警告に出していた（`FieldAssignmentTest`）
  - `execute((StatementCallback<Object>) stmt -> ...)` のようにキャストしたコールバックや、コールバックの型の変数を渡す呼び出しを、値の分からない SQL として数えていた。`SET search_path TO public` のようなテーブルを使わない文も数えていた。どちらも数えないようにした
  - テストで `when(jdbcTemplate.query(anyString(), ...))` や `when(em.createNativeQuery(anyString()))` のように Mockito で置き換える式を、値の分からない SQL として数えていた。BDDMockito の `then(dao).should().save(...)` と `willReturn(x).given(dao).find(...)` を、型が決まらない呼び出しとして警告していた。どちらも数えないようにした（`JpaQueryTest`、`ReturnTypeAndUntypedCallsTest`）
  - JDBC の読めない所は 41、`EntityManager` は 2、型が決まらない呼び出しは 0 になった。残る JDBC の所は、ファイルから読んだ SQL、引数で受け取った SQL、実行するときに組み立てる検索の SQL など。ほかのアプリと芋道では、文と呼び出し元の数は変わらなかった

## 2026-12-18 spring-data-examples での Spring Data のストアの確認

- 観点: 技術的な正しさ（誤った文と、調べ漏れ）
- 範囲: spring-data-examples を読み込み、JPA 以外のフォルダ（mongodb、cassandra、jdbc、r2dbc など）のリポジトリの文を 1 つずつ見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: MongoDB、Cassandra、LDAP、Redis などのリポジトリを JPA のリポジトリとして読み、ほかのフォルダの同じ単純名の JPA のエンティティの SQL にしていた。Spring Data JDBC と R2DBC のリポジトリは、JPA のエンティティが無いので読んでいなかった
  - 型引数のクラスをエンティティにするとき、単純名だけで引くのは、ソースにその型が無く、名指しの import も無いときだけにした（`JpaEntities.resolve`）
  - リポジトリのストアを、import、継承したインターフェース、`pom.xml` と `build.gradle` の依存から決めるようにした（`SpringDataStores`）。SQL を使わないストアのリポジトリは読まない
  - Spring Data JDBC と R2DBC のエンティティを Spring Data Relational の規則で読み、集約の中のエンティティ、主キーのクラス、`@Embedded` の列を含めた文にした（`JpaEntities.relational`、`SpringDataMethods`、`SpringDataRelationalTest`）。`@Query` はいつも SQL として読む
  - `example.springdata/jdbc/...` のように「.」を含むフォルダに置いたクラスを、そのパッケージのクラスとして見つけられなかった。同じフォルダの名前として扱うようにした（`JavaSources.hasTypeFile`）
  - spring-data-examples の文は 6323 から 6256 に、呼び出し元は 4603 から 4498 になった（誤った文が減り、jdbc と r2dbc の文が増えた）。ほかの 12 のアプリでは、文と呼び出し元の数は変わらなかった
  - R2DBC の `DatabaseClient` の `sql` に渡した SQL も、JdbcClient と同じく文にした（`JdbcQueryTest`）
  - Spring Data JDBC の `jdbc-named-queries.properties` の名前付きクエリを、リポジトリのメソッドの文として読むようにした
  - まだ読まないもの: 主キーのクラスの型の引数を渡すメソッドの名前のクエリ（`findById(EmployeeId id)` は主キーの列に分けない）

## 2026-12-18 JeecgBoot での MyBatis-Plus のテーブルの推定の確認

- 観点: 調べ漏れ（推定できる文を推定していなかった）
- 範囲: JeecgBoot を読み込み、警告の一覧と MyBatis-Plus の文を見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 64 個の mapper のどれも、BaseMapper から受け継ぐ文を推定していなかった。理由は 2 つあった
  - クラウドで動かすアプリ（ゲートウェイなど）の設定ファイルが Nacos から設定を読むので、単体で動かすアプリの `application.yml` があっても、すべての mapper のテーブル名の作り方を分からないとしていた。設定ファイルを置いたフォルダを 1 つのアプリとみなし、どのアプリも設定サーバーから読むときだけ推定しないようにした。設定サーバーを使わないアプリもあれば、その設定ファイルから推定し、そのことを警告に書く（`MybatisPlusConfig`）
  - `DynamicTableNameInnerInterceptor` を使うと、テーブル名を推定できないとしていた。このプラグインは、エンティティから作ったテーブル名を実行するときに変えるので、変える前の名前で推定するようにした。実際のテーブルは違うことがあるので、注記はいつも出す（`LibraryMappers`、`LibraryReport`、`MybatisPlusAppsTest`）
  - JeecgBoot の文は 297 から 730 に、呼び出し元は 540 から 1696 になった。SQL の見つからない mapper の呼び出しの警告は 64 から 0 になった。ほかの 13 のアプリでは、文と呼び出し元の数は変わらなかった
  - テナントとデータ権限のプラグイン（`TenantLineInnerInterceptor`、`DataPermissionInterceptor` など）が実行するときに足す列と条件（`tenant_id = ?` など）は、列の検索と列の使われ方の表に入らないのに、そのことをどこにも書いていなかった。警告に出すようにした（JeecgBoot、RuoYi-Vue-Plus、芋道、mybatis-plus-samples で出る）

## 2026-12-18 DolphinScheduler での確認

- 観点: 技術的な正しさ（誤った警告）と、調べ漏れ
- 範囲: DolphinScheduler を読み込み、警告の一覧と、呼び出し元の無い文を見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: テストの `when(fixture.dao.updateById(any(TaskInstance.class)))` を、型が決まらない式からの mapper の呼び出しとして警告していた。Mockito の `when(...)` と BDDMockito の `given(...)` の引数に書いた呼び出しは、モックの戻り値を決めるだけなので数えないようにした（`CallerFinder`、`ReturnTypeAndUntypedCallsTest`）
  - 呼び出し元の無い 45 の文は、どれも Java のコードから呼んでいないか、テストからだけ呼んでいた。`BaseDao<ENTITY, MYBATIS_MAPPER extends BaseMapper<ENTITY>>` の型変数の mapper からの呼び出しは、継承したクラスの型引数の mapper の文の呼び出し元になっていた
  - 文は 736、呼び出し元は 1634 で、直す前と変わらない

## 2026-12-18 Apache ShenYu での確認

- 観点: 誤った警告と、調べ漏れ
- 範囲: Apache ShenYu を読み込み、警告の一覧と、SQL の見つからない mapper の呼び出しを見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - テストで `Controller.class.getMethod("update", ...)` のように、mapper でないクラスのメソッドを取り出す所を、型が決まらないリフレクションの呼び出しとして警告していた。型が決まって mapper でなければ数えないようにした（`CallerFinder`、`ReflectionCallTest`）
  - クラスの中に書いた mapper（`TagMapperPilot.PilotTagMapper`）とエンティティ（`static class PilotTag`）から、BaseMapper の文を推定していなかった。ファイルの名前と違うクラスも探し（`JavaSources`）、ライブラリの mapper の名前を MyBatis の namespace（`Outer$InnerMapper`）にそろえた（`LibraryMappers`、`MybatisPlusNestedTest`）。これまでは、注釈に SQL を書いたメソッドの文（`Outer$InnerMapper`）の呼び出しを、ライブラリの mapper（`Outer.InnerMapper`）の SQL の見つからない呼び出しにしていた（RuoYi-Vue-Plus のテストで 3 つの文の呼び出し元が見つかるようになった）
  - JdbcTemplate の `execute("SHUTDOWN")` を、値の分からない SQL として数えていた。テーブルを使わない文に足した（`JdbcQueryReader`）
  - ShenYu の文は 997 から 1002 に、呼び出し元は 3590 から 3600 になった。RuoYi-Vue-Plus は 355/753 から 361/766 になった。ほかのアプリ（spring-data-examples は確かめていない）では変わらなかった

## 2026-12-19 Activiti、xxl-job、Nacos での確認

- 観点: 誤った警告と、調べ漏れ
- 範囲: Activiti、xxl-job、Nacos を読み込み、警告の一覧と、呼び出し元の無い文を見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - Activiti は XML の namespace にエンティティのクラスの名前（`ExecutionEntityImpl` など）を書き、文の id の文字列で SqlSession から呼ぶ。そのクラスの getter や setter の呼び出し（150 か所ほど）を、SQL の見つからない mapper の呼び出しとして警告していた。MyBatis はインターフェースにしか mapper を作らないので、namespace の型がソースにあるクラスなら警告しないようにした（`CallerFinder`、`EntityNamespaceTest`）
  - Activiti の呼び出し元の無い 179 の文は、`"insert" + クラスの名前` のように id を組み立てて呼ぶものか、使っていないもので、id を組み立てる所は警告に出ている
  - xxl-job の呼び出し元の無い文（`scheduleUpdate`）は、呼ぶ所がコメントになっていた
  - Nacos の、値の分からない SQL を渡す 113 か所は、Nacos の独自の mapper（`mapper.select(columns, where)`）で組み立てた SQL を渡す所で、警告に出ている
  - 文と呼び出し元の数は、どのアプリでも変わらない

## 2026-12-19 Spring Batch での確認

- 観点: 調べ漏れ
- 範囲: Spring Batch を読み込み、JDBC に値の分からない SQL を渡している所を見た
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - Spring Batch の DAO は、親クラスの `getJdbcClient()` が返す JdbcClient に、`getQuery(FIND)` で `%PREFIX%` をテーブル名の頭の文字（`BATCH_`）に置き換えた SQL を渡す。`getJdbcClient()` の戻り値の型を読んでいなかったので、JDBC の呼び出しと分からなかった。同じクラスか親クラスの、引数の無いメソッドの戻り値の型を見るようにした（`JdbcQueryReader`）
  - `StringUtils.replace(text, from, to)` と `String.replace(from, to)` の値を読んでいなかった。置き換える文字列が分かるときは置き換えた値にし、分からないときは分からない値にした（`ExprEvaluator`、`JdbcGetterReplaceTest`）
  - Spring Batch の文は 149 から 187 に、呼び出し元は 179 から 217 になった。値の分からない SQL を渡す 24 か所は、引数で受け取った SQL を渡す所などで、警告に出ている。ほかのアプリでは文と呼び出し元の数は変わらなかった

## 2026-12-19 サンプルの画面での確認

- 観点: 誤った断定と、画面の分かりにくさ
- 範囲: samples を読み込んだ画面
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - MySQL の `UPDATE users u JOIN orders o ON ... SET total = 1` で、CRUD 表に users だけを更新するテーブルとして出していた。ほかのソースは見ておらず、UPDATE の直後のテーブルを決め打ちしていた。テーブルを付けない列は、どのテーブルの列か SQL だけでは決まらないので、JOIN したテーブルをすべて更新の候補にした。列にテーブルを付けたときは、そのテーブルだけを更新とし、JOIN しただけのテーブルは読むテーブルにした（`SqlAnalyzer`、`SqlAnalyzerTest`）
  - 「ファイル全体」で、選んでいる文の札のヒントが「右上に表示している文です。」で、どこを指すのか分からなかった。選んでいる文で、テーブルや列はこの欄の上に出していると書いた
  - 一覧で、MyBatis の XML の文には書き方の札を出していなかった。どの行にも「MyBatis XML」「JPA」などの札を出し、押すとその書き方の文に絞り込むようにした。MyBatis で実行する文をまとめて探す `source:mybatis` を足した（`SqlStatement.Source`、`SearchQuery`、`SamplesTest`）
  - JPQL の `b.author.name` のように関連をたどる式を、LEFT JOIN でつないでいた。JPA の決まり（パスの式は内部結合）と Hibernate の SQL に合わせて INNER JOIN にした。Spring Data JPA がメソッドの名前から作るクエリは、null にできる関連を LEFT JOIN でつなぐので、そのままにした（`Jpql`、`JpaQueryTest`）
  - CSV の「書いた場所」の列は「MyBatis XML」や「JPA」などを出すので「書き方」にした。並べ方や欄の幅によっては右にない欄を「右の欄」と書いていたヒントを、欄の名前で書いた
  - Spring Data の例の `Order` のように、JPQL のキーワードと同じ名前のエンティティを読めず、テーブルを `Order` にしていた（実際は `SampleOrder`）。FROM などの後ろの語がエンティティの名前なら、キーワードでもエンティティにした。値が 1 つの埋め込みのクラス（`CustomerId`）と比べる式は、その列にした（`Jpql`、`JpaQueryTest`）
  - Shopizer の `left join fetch c.billing cb left join fetch cb.country` のような、埋め込みのフィールドの結合を読めず、`COUNTRY` と `ZONE` のテーブルが文に入っていなかった（注意には出ていた）。埋め込みのフィールドの結合を取り除き、その中の関連を元のテーブルの列でつなぐようにした（`Jpql`、`JpaQueryTest`）

## 2026-12-20 書き方の少ないものの確認

- 観点: 調べ漏れ
- 範囲: JHipster のサンプル、Spring PetClinic の REST 版、RuoYi-Vue を読み込み、警告と呼び出し元の無い文を見た。どれも直すものは無かった。残っていた珍しい書き方を直した
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - MySQL の `DELETE FROM a USING a JOIN b ...` を構文解析できず、テーブルを推定にしていた。同じ意味の `DELETE a FROM a JOIN b ...` にして読む。PostgreSQL の `DELETE FROM a USING b` はそのまま読める（`SqlAnalyzer`、`SqlAnalyzerTest`）
  - Spring Data の例の Immutables のエンティティ（`@Value.Immutable` を付けたインターフェース）のプロパティを読めず、`save` の SQL に集約の中の `ROTOR` のテーブルが入っていなかった。抽象メソッドをプロパティにした（`JpaEntities`、`SpringDataRelationalTest`）

## 2026-12-20 Issue #2（a99568b の全体のレビュー）の確認と対応

- 観点: 調べ漏れ、技術的な正しさ、壊れた入力への強さ、画面の非同期の処理、ビルドと CI、横展開
- 範囲: Issue #2 の指摘 27 項目（優先度高 5、中 13、低・保守性 9）。指摘ごとに今のファイルで再現するかを確かめてから直した。指摘に無い所は、直した処理と同じ書き方をほかの 2 つの処理（`CallerFinder`、`CallGraph`、`VariableTracer` と `ExprEvaluator`）で試しただけで、新しくは見ていない。画面は動かして確かめていない（`app.js` は構文と ES2020 の書き方だけを確かめた）
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 27 項目のうち 20 項目を直し、6 項目は一部を直し、1 項目は直さない（この記録と同じコミット）
  - 動的 SQL の構文解析に使う SQL が 6 通りまでで、7 番目からの `<choose>` の分岐と、入れ子の `<choose>` の分岐を解析していなかった。16 通りまではすべての組み合わせを、それより多ければどの分岐も 1 回は入る組み合わせを作り、64 通りで打ち切ったときは警告に出す（`SqlResolver`、`BranchCoverageTest`）
  - 兄弟のブロックで同じ名前のローカル変数を宣言し直すと、先の宣言の型と値を使っていた。呼び出しの位置から見える宣言を選ぶ（`Declarations.visibleLocal`、3 つの処理と `JdbcQueryReader`、`ShadowedLocalTest`）
  - 条件演算子と switch 式の受け手は片方の型しか読まず、オーバーロードの戻り値も 1 つだけだった。すべての型の呼び出しにする（`Declarations.alternatives`、`CallerFinder`、`CallGraph`、`AlternativeReceiverTest`）
  - 同じ名前の `<bind>` が `<choose>` の分岐ごとにあると最初の値だけを使い、`<if>` の中だけの `<bind>` は引数を見ていなかった（`VariableTracer`）
  - Wrapper の `apply` などに変数で渡した SQL を「テーブルが分かった」としていた。`apply` の 2 つめからの引数（値）は読まない（`WrapperSql`）
  - `ON CONFLICT DO UPDATE` の SET と WHERE の列、`ALTER TABLE` と `CREATE INDEX` のテーブル、UTF-16 の mapper XML、シンボリックリンクの先、親キーを `{ }` やアンカーで書いた YAML、壊れた mybatis-config.xml と Spring の XML、`file1.java` と `file01.java` のように並べ方で同じになるファイル、影響範囲の CSV の 500 件の打ち切り、ほかのクラスの同じ名前の id を受け取るメソッド、`@ElementCollection` のテーブル、エンティティの無いリポジトリ、`EnversRevisionRepository` だけを継承したリポジトリ、Hibernate 6 のクエリのメソッドを、それぞれ読むか警告や注記に出すようにした
  - SQL ビルダーの補助メソッドを展開しきれなかったときに「推定」にしていなかった（`SqlBuilderRenderer`）
  - `String.format("")` があると読み込みの全体が止まった。1 つのメソッドや呼び出しで起きた StackOverflowError も、ほかの呼び出しを調べ続ける（`CallerFinder`、`IdWrapperOwnerTest`）
  - 画面: ソースのタブとテーブルの候補で、あとから返った古い応答を表示していた。読み込みを重ねて始められた。警告と「条件を組み立てる」を続けて開くと例外になった。`ui` に宣言の無いプロパティがあった（`app.js`）
  - 列の条件の正規表現を文と列ごとに作り直し、検索で同じ判定を 2 回していた。正規表現の検索に時間の上限が無かった（5 秒で打ち切る。`SearchQuery`、`RegexTimeLimitTest`）
  - 呼び出しの木を作れなかった世代でも、要求のたびに作り直していた（`CallGraphCache`）
  - 別々の副問い合わせの同じ名前の WITH を、先の WITH とみなしていた。その名前の列を「?.列」にする（`ColumnUsages`）
  - SQL の全体を `${...}` で受け取る文の 50 通りの打ち切り、同じ名前の properties ファイル、無い resultMap と同じ id の resultMap を、注記か警告に出す。`Outer.Inner` の型の名前を import から決める（`MapperScanner`、`ConfigProperties`、`NestedSelects`、`Imports.outerType`）
  - CI: Java 17 と 21 でビルドし、`app.js` を ES2020 の構文として読めるかと、jar から起動して検索できるかを確かめる。`Boot.class` が Java 8 のクラスファイルかをテストで確かめる。Dependabot を足した。4 つの bat の `:pick` をそろえることをコメントと CONTRIBUTING に書いた
  - 直さないもの:
    - 非 final のフィールドの初期値（`ExprEvaluator` は値に使い、`VariableTracer` は決めない）。`ExprEvaluator` で決めないようにすると、`private String namespace = "m.UserMapper."` のような DAO の文の id が決まらず、呼び出し元が漏れる。`VariableTracer` で値に使うと、Lombok の `@Setter` や `@Value` で変わる値を確定の値として出す。どちらも今より漏れや誤りが増えるので、今の扱いのままにした
    - `api()` の時間の上限と、読み込みの待ちの上限。影響範囲や CSV のように時間のかかる要求があり、上限で打ち切ると結果を出せなくなる。古い応答は番号で捨てている
    - 呼び出しの木を作るあいだ、木を使う要求が待つこと。検索と状態の取得は木を使わないので止まらない
    - 呼び出し元を 1 段さかのぼる一覧（`/api/trace`、影響範囲の `callersOf`）の件数の上限。件数はソースの呼び出しの数を超えず、打ち切ると漏れになる
    - `app.js` の関数の単体テスト、`Launcher` や `Cli` などのテスト、Maven Wrapper、enforcer、GitHub Actions の SHA での固定、ライブラリのバージョンの更新。Dependabot の pull request でバージョンを上げるときにまとめて見る

## 2026-12-20 Issue #2 の対応とライブラリの更新のセルフレビュー

- 観点: 調べ漏れ、技術的な正しさ、横展開
- 範囲: 3f2fff8..37972cf の差分（37491f2、ef8f692、37972cf）の `src/main`、`app.js`、CI。テストのコード、README、CONTRIBUTING、bat は、差分がコードと合っているかだけを見た。画面は動かして確かめていない（`app.js` は構文と ES2020 の書き方だけを確かめた）
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果: 指摘 4 件。4 件とも直した（この記録と同じコミット）
  - `<choose>` の一部の分岐にだけある `<bind>`（`<otherwise>` が無いか、`<bind>` の無い分岐がある）を、必ず bind する名前としていた。bind されないときに使う、同じ名前の引数の値が候補から漏れていた。`<if>` の中だけの `<bind>` と同じに扱う（`VariableTracer`、`BindAndForeachVariablesTest`）
  - 古い形の switch 文（`case 1:`）で宣言した変数を、そのあとの case で使うと、同じ名前を別のブロックでも宣言していたときに型が決まらず、呼び出し元と呼び出しの木から漏れていた。switch 文の全体を変数の範囲にする（`Declarations.scopeOf`、`ShadowedLocalTest`）
  - 正規表現の検索を 5 秒で打ち切ったとき、画面は知らせを出すだけで、前の検索の結果を表示したままだった。正しくない正規表現と同じように結果を消して知らせる。「条件を組み立てる」の件数の欄にも出す（`app.js`）
  - mybatis-config.xml の `<properties>` で同じ名前のファイルが複数あるとき、先頭のファイルに無いキーはほかのファイルにあっても値を入れていなかった。はじめは直さないことにしたが、次の外部のレビューでも指摘されたので直した（`ConfigProperties`、`DuplicatePropertiesTest`）

## 2026-12-21 外部のレビュー（a99568b..37972cf）の確認と対応

- 観点: 調べ漏れ、技術的な正しさ、画面の動き、横展開
- 範囲: 外部のレビューの指摘（Issue #2 の対応の残り、3f2fff8 の機能追加、ライブラリの更新）。指摘ごとに今のファイルで再現するかを確かめてから直した。指摘に無い所は見ていない。画面は動かして確かめていない（`app.js` は構文と ES2020 の書き方、SQL の色付けの正規表現は node で確かめた）
- モデル: レビューは不明（外部）。確かめと対応は claude-opus-5-5（エフォート: 不明）
- 結果: 次の 14 件にまとめて直し、6 件は直さない（この記録と同じコミット）
  - 文の id を受け取るメソッドを、クラスの単純名で登録していたので、別のパッケージの同じ名前のクラスのメソッドを読んでいなかった。条件演算子の受け手（`(f ? cache : dao).list(...)`）も片方の型だけで選んでいた（`CallerFinder`、`IdWrapperOwnerTest`）
  - 兄弟の分岐で同じ名前を使ったパターンの変数（`o instanceof UserMapper x`）は、先に書いた型にしていた（`Declarations.visiblePattern`、`ShadowedLocalTest`）
  - ローカル変数の値に、使った所よりあとの代入も入れていた（`id = "m.A.find"; selectOne(id); id = "m.B.find";` で、前の呼び出しの id が B になり、A の呼び出し元が漏れた）。繰り返しの中で使った所よりあとに入れた値は、逆に候補に入れていなかった（`ExprEvaluator`、`VariableTracer`、`Declarations.loopCarried`、`ShadowedLocalTest`、`BindAndForeachVariablesTest`）
  - 動的 SQL の分岐の組み合わせが 16 通りを超えて、どの分岐も入るが組み合わせの一部だけを構文解析したとき、警告を出していなかった（`SqlResolver`、`BranchCoverageTest`）
  - 呼び出しの木を作り終えるのを待つ要求が 4 つあると、HTTP のスレッドが埋まり、検索と状態の取得も待っていた。要求ごとにスレッドを使う（`WebServer`）
  - 画面: 読み込みを始める要求の応答を待つあいだは、読み込みを重ねて始められた。ほかのタブで読み込み直したフォルダのテーブルの候補を、いまのフォルダの候補として使っていた。Enter と履歴からの検索は応答の前に古い誤りの表示を見て履歴に足すかを決めていた。CRUD 表で確定 9 件と候補 1 件を「10?」と表示していた（「9+1?」にした）。`"名前"`、`` `名前` ``、`$$` の文字列、MySQL の `#` のコメントの中の `?` と `:name`、PostgreSQL の `?|` と `?&` をプレースホルダの色にしていた。履歴の最後の 1 件を消すとフォーカスが外れた（`app.js`）
  - Wrapper の受け手を変数の名前だけで判断していたので、`var w = new QueryWrapper<>(); w.apply(sql);` を見ず、`updateService.apply(x)` を Wrapper としていた。宣言の型と初期値で判断する（`WrapperSql`、`WrapperSqlTest`）
  - SQL ビルダーを `this.sql` やキャストで補助メソッドに渡すと、補助メソッドの中の句を入れず、注記も出していなかった（`SqlBuilderRenderer`、`ProviderHelpersTest`）
  - YAML の `mybatis-plus.configuration: { map-underscore-to-camel-case: false }` と `<<: *base` を読まずに、列の名前の作り方を既定のままにしていた（`MybatisPlusConfig`、`ConfigProperties`、`MybatisPlusYamlTest`）
  - シンボリックリンクの先が読み込むフォルダの中のほかの場所と同じだと、同じファイルを 2 回読んでいた（`MapperScanner`、`FileFormatsTest`）
  - `INSERT ALL` で同じテーブルに何回も INTO すると、読まないテーブルを R にしていた。`DROP TABLE a, a` も同じ（`SqlAnalyzer`、`SqlAnalyzerTest`）
  - DOCTYPE のエンティティの警告を、コメントと CDATA の中の `&cols;` でも出していた。ほかのファイルを指すエンティティ（このアプリは読まずに空にする）にも「置き換えて表示します」と書いていた。値の中の `]>` と、英字でない名前も見落としていた（`MapperScanner`、`DoctypeEntityTest`）
  - Dependabot が JSqlParser と JavaParser の更新と、メジャーバージョンの更新を、ほかの更新と 1 つの pull request にまとめていた（`.github/dependabot.yml`）
  - README: `-update:` で候補の文も除くこと、ほかのファイルを指すエンティティの扱いを書いた
  - 直さないもの:
    - SQL の全体を組み合わせの数 × `${...}` のほかの値の数だけ構文解析すること。ほかの値はプロファイルごとの値で、数が少ない。減らすと漏れになる
    - MySQL の `UPDATE users u JOIN orders o SET total = 1` の `total` を、どちらのテーブルの列にもせず「?.total」にすること。README に書いた仕様で、`set:total` で見つかる。両方のテーブルの列の候補にするには、列にも「候補」の区別が要り、検索と表の作りを変える
    - SQL ビルダーの StringBuilder や List を受け取る補助メソッドで句が落ちること。どの書き方を指すかを今のファイルで再現できなかった
    - 検索の履歴をフォルダごとに分けないこと。検索の条件はフォルダを問わず使え、件数には上限（`HISTORY_MAX`）がある。続けて入力した検索を 1 件にまとめることも、入力の途中の検索を履歴に残さないための作り
    - mybatis-config.xml と Spring の XML の DOCTYPE のエンティティ。SQL の文を書くファイルではない
    - JSqlParser の非推奨の API、Maven Wrapper。動作には影響しないので、次に依存するライブラリを上げるときに見る

## 2026-12-21 外部のレビュー（b9ae0c4）の指摘への対応

- 観点: 誤った呼び出し元、警告と注記の出し過ぎと出し漏れ、画面の表示
- 範囲: b9ae0c4 のレビューで出た、残りの指摘と新しい指摘
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - 文の id を受け取るメソッドを、受け手の型の単純名で選んでいた。`a.CommonDao` と `b.CommonDao` が同じ名前のメソッドを持つと、`b.CommonDao` の呼び出しを `a.CommonDao` の文の呼び出し元にもしていた。受け手の型がソースにあれば、パッケージ付きの名前で選ぶようにした（`CallerFinder`、`IdWrapperOwnerTest`）
  - `apply(sql)` の受け手が Wrapper かを、宣言の型の名前に Wrapper を含むかで決めていた。`ResponseWrapper` の呼び出しで推定をやめ、`MyQuery extends QueryWrapper` の変数では推定を続けていた。MyBatis-Plus の Wrapper の型の名前と、それを継承したソースのクラスで決め、`this.w` のフィールドも宣言を見る。ライブラリの名前を書かずに自前の Wrapper だけを使うファイルも読む（`WrapperSql`、`LibraryMappers`、`WrapperReceiverTest`）
  - HTTP の要求ごとにスレッドを作っていたので、重い検索や CSV の出力が同時にいくつも走ることがあった。32 本を上限にして、それより多い要求は待たせる（`WebServer`）
  - 検索の履歴に、応答を待つあいだに書き換えた入力欄の条件を残していた。検索を送ったときの条件を残す。日時の無い履歴は「NaN:NaN」と出していたので、日時を出さない（`app.js`）
  - SQL の色付けで、PostgreSQL の JSON の演算子 `#>`、`#>>`、`#-` を MySQL の # のコメントにしていた。`$tag$` で囲んだ文字列の中の `?` をプレースホルダにしていた。単独の `?` の演算子と、バックスラッシュで書いた引用符は、書き方からは決められないので残した（`app.js`）
  - Provider で、StringBuilder やリストを補助メソッドに渡す（`addJoin(sb)`）と、その中で足した句が黙って落ちていた。「値が決まらない部分」の注記を出す。SQL ビルダーを `Objects.requireNonNull(sql)` に渡したときと、無関係な分岐の同じ名前の String の変数を渡したときは、注記を出さない（`ExprEvaluator`、`SqlBuilderRenderer`、`ProviderPassedValuesTest`）
  - 更新先が決まらない UPDATE の SET の列は `?.total` として数えるので、`set:users.total` では見つからないことを README に書いた
  - Dependabot の GitHub Actions の更新は、メジャーバージョンを上げるものを分ける
  - 同じファイルが 2 か所にある警告を、読まないファイル（.txt など）にも出していた。ハードリンクは 2 回読んでいた。読むファイルだけを比べ、OS がファイルの識別子を返すときはそれでも比べる（`MapperScanner`、`FileFormatsTest`）
  - 「参照…」を続けて押すと、フォルダを選ぶダイアログを 2 つ開いていた
  - 芋道、RuoYi-Vue-Plus、JeecgBoot、サンプルの文と呼び出し元の数は、直す前と同じだった

## 2026-12-21 外部のレビュー（29e9340）の指摘への対応

- 観点: 調べ漏れ、コメントと動きの食い違い、Windows での動き
- 範囲: 29e9340 のレビューで出た残りの指摘
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - ソースに無い型の Wrapper を、コメントでは名前で決めると書きながら、Wrapper ではないとしていた。jar の中の自前の Wrapper を継承したクラスを黙って見落としていた。MyBatis-Plus のパッケージの型か、名前に Query か Update を含み Wrapper で終わる型を Wrapper とし、コメントとテストの説明を直した（`WrapperSql`、`WrapperReceiverTest`、README）
  - MyBatis-Plus の名前を書かないファイルも読むようにしたので、無関係な `query.apply(x)` で、プロジェクト全体の Wrapper のテーブルの推定をやめることがあった。そのようなファイルでは宣言の型で Wrapper と決まる呼び出しだけを読む（`LibraryMappers`、`WrapperSql`、`WrapperReceiverTest`）
  - Windows では OS がファイルの識別子を返さないので、ハードリンクを 2 回読んでいた。大きさと更新日時が同じファイルを `Files.isSameFile` で比べる。テストは Windows でも動かす（`MapperScanner`、`FileFormatsTest`）
  - Provider で、`java.lang.StringBuilder` のようにパッケージから書いた型の変数と、コンストラクターに渡した変数（`new Joins(sb)`）を見落としていた。句を足さない呼び出しをメソッドの名前だけで決めていたので、自前の `helper.format(sql)` でも注記を出していなかった。`Objects.requireNonNull` や `String.format` のように、型の名前と一緒に決める（`ExprEvaluator`、`SqlBuilderRenderer`、`ProviderPassedValuesTest`）
  - 直さないもの:
    - 文の id を受け取るメソッドの受け手の型がソースに無いときと、入れ子のクラスのときは、単純名で選ぶ。どちらもパッケージ付きの名前で比べられないことがあり、候補から外すと漏れになる。同じ名前の別のクラスの文が呼び出し元に入っても、画面で見て外せる
    - SQL の色付けの、単独の `?` の演算子とバックスラッシュで書いた引用符。書き方だけでは決められない
    - variants の警告。組み合わせの数で打ち切ったことを知らせるためのもので、減らすと打ち切りに気づけない
    - 画面の操作から始めた検索（CRUD 表のセルから開く検索など）も履歴に入ること。あとで同じ検索に戻れるほうが役に立つ
    - DOCTYPE のエンティティを、まれに書き方を読み違えること。警告を出すだけで、文の読み込みは変わらない
    - `Declarations.visiblePattern` が、届かない分岐のパターンの変数も候補に入れること。候補が増えるだけで、漏れにはならない

## 2026-12-21 外部のレビュー（138fcc5）の指摘への対応

- 観点: Wrapper のテーブルの漏れ、注記の出し過ぎ、テストの穴
- 範囲: 138fcc5 のレビューで出た指摘
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - MyBatis-Plus の名前を書かないファイルでは、変数の宣言で Wrapper と決まる呼び出ししか読まなかった。`new MyQuery().apply("... from t")` や `w.eq(...).inSql("id", "select ... from t")` に書いた SQL のテーブルが漏れていた。つなぎ始めの受け手の宣言と、new で作った型でも決める（`WrapperSql`、`WrapperReceiverTest`）
  - 宣言だけで読むファイルを、どのライブラリの名前も書かないファイルにしていた。MyBatis-Flex などの名前だけを書いたファイルでは、名前からの推定が働き、無関係な `query.apply(x)` でテーブルの推定をやめることがあった。MyBatis-Plus と MyBatis-Plus-Join の名前で分ける（`LibraryMappers`、`WrapperReceiverTest`）
  - Provider で、`java.util.Objects.requireNonNull(sb)` と、写すだけのコンストラクター（`new ArrayList<>(list)`、`new StringBuilder(sb)`）でも注記を出していた（`ExprEvaluator`、`SqlBuilderRenderer`、`ProviderPassedValuesTest`）
  - MyBatis-Plus のパッケージの型だけで Wrapper と決まる場合のテストを足した
  - 直さないもの:
    - MyBatis-Plus のパッケージの型は Wrapper でない型（`IPage` など）でも同じ名前のメソッドを Wrapper の呼び出しとする。推定をやめる側に倒れるだけで、漏れにはならない
    - 大きさと更新日時が同じファイルがたくさんあると、ハードリンクを比べる回数が増える。読み込むファイルで大きさと更新日時がそろうことは少ない

## 2026-12-21 外部のレビュー（58d460e）の指摘への対応

- 観点: 直したことによる退行、Wrapper のテーブルの漏れ
- 範囲: 58d460e のレビューで出た指摘
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - 58d460e で、つないだ式の受け手をつなぎ始めの宣言だけで決めるようにしたので、`service.lambdaQuery().apply(sql)` で `service` の型が Wrapper でないと、テーブルが分からない警告を出さず、推定を続けていた。つないだ式の途中で Wrapper を作っていれば（`lambdaQuery()`、`query()`、`Wrappers.query()` など）、Wrapper とする（`WrapperSql`、`WrapperReceiverTest`）
  - MyBatis-Plus の名前を書かないファイルで、`svc.query().apply("... from t")`、キャストと条件演算子の受け手に書いた SQL のテーブルが漏れていた。上と同じく途中で作った Wrapper と、キャストの型と、条件演算子のどちらかの受け手で決める
  - コメントに MyBatis-Plus の名前を書いただけのファイルでも、名前から Wrapper を推定していた。コメントの外の名前だけを見る
  - 58d460e の報告で、追加したテストはどれも直す前のコードで失敗すると書いたが、MyBatis-Plus のパッケージで決める場合のテストは、前のコミットで入れた判定なので直す前でも通る
  - 直さないもの:
    - Provider の注記で、句を足さない呼び出しと写すだけのコンストラクターを単純名で見分けること。自前の `ArrayList` や `com.example.Objects` で注記が出ないことがあるが、JDK と同じ名前のクラスを自前で作ることはまれ

## 2026-12-21 外部のレビュー（016afd2、3d4a935）の指摘への対応

- 観点: Wrapper の推定をやめる側への倒れすぎ、条件演算子の分岐
- 範囲: 016afd2 と 3d4a935 のレビューで出た指摘。画面の説明の表示はレビューで動かして崩れていないことを確かめてもらった
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - つないだ式の途中の `query()` と `update()` を、受け手を見ずに Wrapper を作る呼び出しとしていた。MyBatis-Plus の名前を書かないファイルの無関係な `svc.update().apply(x)` で、プロジェクト全体のテーブルの推定をやめていた。そのようなファイルでは `lambdaQuery()` などの MyBatis-Plus に固有の名前だけを見る（`WrapperSql`、`WrapperReceiverTest`）
  - 条件演算子の分岐がつないだ式（`(f ? svc.lambdaQuery() : w.eq(...)).apply(...)`）だと、Wrapper かを決めていなかった。分岐もつないだ式として見る
  - 直さないもの:
    - 文字列のリテラルに MyBatis-Plus のパッケージの名前を書いただけのファイルも、名前を書いたファイルとする。推定をやめる側に倒れるだけで、漏れにはならない

## 2026-12-22 外部の全体デバッグ（3dbb89a）の指摘への対応

- 観点: 調べ漏れ、画面の古い応答、打ち切りの知らせ、遅さ
- 範囲: 3dbb89a の全体デバッグで出た指摘。指摘ごとに、直す前のコードで再現するテストを書いてから直した。画面は動かして確かめていない（`app.js` は構文と、色付けの速さを node で確かめた）
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - 検索が 0 件か誤りで選択を消しても、待っている詳細の応答を捨てていなかった。遅れて返った前の文の詳細を表示し、コピーもその文にしていた（`app.js`）
  - CRUD 表、列の使われ方の表、ファイルの一覧は、ほかのタブで読み込み直したあとの応答も表示していた。`/api/files` は正しくない正規表現で、すべての文を一致したものとして数えていた（`app.js`、`WebServer`、`WebServerTest`）
  - `@jakarta.persistence.Entity` のようにパッケージから書いた JPA の注釈のエンティティと名前付きクエリを、ファイルを選ぶ段階で落としていた（`JpaEntities`、`JpaQueryReader`、`JpaQueryTest`）
  - `var c = ds.getConnection()` と `ds.getConnection().prepareStatement(sql)` に渡した SQL を読んでいなかった。`javax.sql` だけを import したファイルも読んでいなかった（`JdbcQueryReader`、`JdbcConnectionVarTest`）
  - `Function<String, UserMapper>` の `apply(x)`、`CompletableFuture<UserMapper>` の `join()` と `thenAccept(m -> ...)` で受けた mapper の呼び出しを、呼び出し元と呼び出しの木に入れていなかった（`Declarations`、`FutureAndFunctionTypeTest`）
  - 同じ変数を何度も使う式（`s1 = s0 + s0; s2 = s1 + s1; ...`）の評価が倍々に増え、30 段で 30 秒ほどかかった。たどる回数と値の長さに上限を設けた（`ExprEvaluator`、`ExprBudgetTest`）
  - `REPLACE INTO` の列を記録せず、`TRUNCATE TABLE a, b` は最後のテーブルだけにしていた。`CREATE VIEW` のビューを読む、MySQL の `DROP INDEX ... ON t` の t を落とす、`RENAME TABLE` の両方を読む、としていた（`ColumnUsages`、`SqlAnalyzer`、`SqlAnalyzerTest`）
  - 影響範囲の CSV に、経路とメソッドの上限でたどるのをやめたことを書いていなかった（`ImpactJson`、`ImpactCsvTest`）
  - 定義の候補を 50 個で黙って打ち切っていた。全体の数を返して、画面に残りの数を書く（`CallGraph`、`WebServer`、`app.js`、README）
  - コマンドラインで `--regex` を検索語のあとに書くと、空白を含む語を引用符で囲んでいた（`Cli`、`CliTest`）
  - 条件を組み立てる画面で `col:users.` を読み戻すと `col:users.*` に変わっていた（`app.js`）
  - Java の色付けで、文字列ごとにファイルの終わりまでエスケープを探していた。2 万行で 3.6 秒かかっていたのが 0.07 秒になった（`app.js`）
  - Spring の XML のコメントに `<mapper ...>` と書くと、mapper と読み違えて bean を読まなかった（`MapperScanner`、`FileFormatsTest`）
  - CSV の出力と警告の画面は、ほかのタブで読み込み直したあとでも前の結果のまま出していた（`WebServer`、`app.js`、`WebServerTest`）
  - JdbcTemplate の `batchUpdate` に並べた SQL を空白でつないで 1 つの文にしていた。SQL ごとに文にする（`JdbcQueryReader`、`JdbcConnectionVarTest`）
  - Groovy と Scala のソースを、警告を出さずに読んでいなかった（`MapperScanner`、`FileFormatsTest`）
  - 芋道、RuoYi-Vue-Plus、JeecgBoot、サンプルの文と呼び出し元の数は、直す前と同じだった
  - 直さないもの:
    - 自前のジェネリックな型をつないだ式と、ジェネリックなメソッドの戻り値の型。型引数を置き換える処理が要り、`Declarations` の作りを変えるので、別に直す
    - 長い `append` のつなぎ（約 35 回より多いもの）。深さの上限はスタックがあふれるのを防ぐためのもので、超えた部分は値の決まらない部分として注記に出る
    - 引数の数が違う呼び出しも、同じ名前の mapper のメソッドの呼び出し元にすること。親のインターフェースや default のメソッドの多重定義を見落とすと漏れになるので、候補として残す
    - DDL の列（`ALTER TABLE ... ADD COLUMN` など）。列の使われ方の表は句ごとの表で、DDL の列を入れる句が無い
    - `application.properties` を ISO-8859-1 で読むこと。MyBatis と同じ読み方で、Spring Boot に合わせるかはバージョンごとの読み方を確かめてから決める
    - YAML の 1 行に書いた文書と `!!map`、ほかのクラスの定数で書いた文の id、深い入れ子の StackOverflowError。まだ確かめていない

## 2026-12-22 外部の確認（0e0702a）と Issue #7 の残りへの対応

- 観点: 前の対応の境界条件、Issue #7 の低い項目で触れていなかったもの
- 範囲: 0e0702a の確認で出た指摘と、Issue #7 の「優先度低・保守性」の項目。画面は動かして確かめていない（`app.js` は構文を node で確かめた）
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - `batchUpdate("delete from a1", extra)` のように値の分からない String の引数が混ざると、後ろの引数を警告なしに落としていた。`batchUpdate(new String[] {})` は何も実行しないのに警告に出していた（`JdbcQueryReader`、`JdbcConnectionVarTest`）
  - 詳細の要求の誤りで、前に選んだ文の古い 409 から検索をやり直し、選択を先頭に戻していた。CRUD 表と列の使われ方の表は、誤りの応答だと世代を見る前に終えていた（`app.js`）
  - 条件を組み立てる画面で、`table:*` と `col:*` の説明が入力の案内のままだった（`app.js`）
  - CompletableFuture の `thenAcceptBoth`、`thenCombine`、`acceptEither`、`applyToEither` のラムダと、`exceptionally` などをつないだ式の受け手を、呼び出し元に入れていなかった（`Declarations`、`FutureAndFunctionTypeTest`）
  - `ALTER TABLE users RENAME TO members` で新しい名前を出していなかった。`RENAME TABLE` と同じく、前の名前の削除と新しい名前の作成にする（`SqlAnalyzer`、`SqlAnalyzerTest`）
  - ファイルの一覧で続けて押すと、前に押したファイルの遅れた応答で選択を変えていた。読み込みの途中に選んだほかのフォルダを、知らせずに捨てていた（`app.js`）
  - `--no-browser` でフォルダを指定すると、読み込みを始めていなかった。`--port=abc` はスタックトレースを出していた（`Launcher`）
  - 保存できない長さのエディタのコマンドで 500 になり、値をそのまま返していた。`idx=4294967296` を 0 番の文にしていた。1 MB より大きい POST の本文を黙って切り詰めていた（`WebServer`、`WebServerTest`）
  - エディタのコマンドで、パスの中の `{line}` という名前のフォルダも行番号にしていた（`EditorCommand`、`WebServerTest`）
  - 一覧の `${...}` の札と、CRUD 表と列の使われ方の表の見出しは、キーボードで押せなかった（`app.js`）
  - 読み込み直しと重なった文の詳細で、呼び出しの木の呼び出し元を空にして黙って欠けさせていた。古い世代の要求が遅れて来ると、いまの世代の呼び出しの木を捨てて作り直していた（`WebServer`、`CallGraphCache`、`app.js`）
  - `${...}` の値で、`String.join("_", "sales", "2025")` を読んでいなかった（`VariableTracer`、`DollarValuesTest`）
  - 芋道、RuoYi-Vue-Plus、JeecgBoot、サンプルの文と呼び出し元の数は、直す前と同じだった
  - 0e0702a の報告で「直していない 8 件」と書いたが、上の節の直さないものは項目を数えると 9 件だった
  - 直さないもの:
    - `application.properties` を ISO-8859-1 で読むこと。Spring Boot も文字コードを指定しないときは ISO-8859-1 で読む（`OriginTrackedPropertiesLoader` で確かめた）
    - `DROP INDEX users.idx_name`。SQL Server では「テーブル.索引」、PostgreSQL などでは「スキーマ.索引」なので、書き方からはテーブルを決められない
    - 構文解析できない `UPDATE ONLY` と `DELETE FROM ONLY` の推定と、推定の経路で MySQL の `#` のコメントやドル引用の中の語をテーブルとみなすこと。推定は構文解析できない文の補助で、構文解析の誤りも一緒に表示している
    - 自前の `Box<UserMapper>` の `thenApply` のラムダも mapper の型にすること。呼び出し元が増える側の誤りで、漏れにはならない
    - 0e0702a の節に書いた直さないもの（ジェネリックな型の置き換え、長い `append`、引数の数の違い、DDL の列、YAML の 1 行の書き方と `!!map`、ほかのクラスの定数で書いた文の id、深い入れ子）は、そのまま残す

## 2026-12-22 外部の確認（8accbef）の残りへの対応

- 観点: 前の対応の境界条件
- 範囲: 8accbef の確認で出た残り。Issue #7 のチェックボックスは確認した側で直した項目に付けてある
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - `batchUpdate("DELETE FROM b1", makeSql(), "DELETE FROM b2")` のように、メソッド呼び出し、キャスト、フィールド、条件演算子の String が混ざると、後ろの SQL を警告なしに落としていた。2 つめから先に SQL の文字列があり、どの引数も String でないと分からなければ、可変長の形として 1 つずつ文にする。値の分からない引数は警告に出す（`JdbcQueryReader`、`JdbcConnectionVarTest`）
  - CompletableFuture に `exceptionallyAsync` と `exceptionallyCompose` をつないだ式の受け手を、呼び出し元に入れていなかった（`Declarations`、`FutureAndFunctionTypeTest`）
  - 起動済みのアプリがあるときの `--no-browser` とフォルダの指定で、フォルダを読み込まず、そのことも知らせていなかった。開けば読み込む URL を出し、まだ読み込んでいないことを知らせる（`Launcher`）
  - 読み込み直す前の世代の呼び出しの木の要求を、500 にしていた。ほかの世代の要求と同じく 409 にする（`CallGraphCache`、`WebServer`）
  - `${...}` の値で、要素が 1 つの `String.join("_", "only_table")` を読んでいなかった（`VariableTracer`、`DollarValuesTest`）
  - 芋道、RuoYi-Vue-Plus、JeecgBoot、サンプルの文と呼び出し元の数は、直す前と同じだった
  - 直さないもの:
    - `ALTER TABLE app.users RENAME TO app.members`。JSqlParser が構文解析できず、推定の経路でもテーブルを決めない。構文解析の誤りは表示している

## 2026-12-22 外部の追加デバッグ（Issue #8）への対応

- 観点: ファズ寄りの堅牢性、検索と条件の往復、大きなプロジェクトでの性能と上限、対応範囲の実地確認
- 範囲: Issue #8 の 13 項目（94c9e77 の確認で出た残りを含む）。画面は動かして確かめていない（`app.js` は構文を node で確かめた）
- モデル: claude-opus-5-5（エフォート: 不明）
- 結果:
  - 文ごとの元の記述を行全体で切り取っていたので、1 行に文 5,000 件を並べた mapper XML でメモリが足りなくなり、読み込み全体が失敗していた。XML は SAX の列、Java は JavaParser の位置で文の所だけを切り取り、ほかの読み取りでも 2 万字で打ち切る。同じファイルはヒープ 512 MB で 2.2 秒で読める。1 行に並べた `@Select` 2,000 件は 1.5 秒（`SqlText`、`MapperScanner`、`XmlLoader`、`JavaMapperReader`、`OneLineSourceTest`）
  - 継承の JOINED で親のクラスに書いたフィールドと、`@SecondaryTable` のテーブルの列を、主なテーブルの列としていた。そのテーブルを主キーで結合し、その列として数える。`save` は親と二次のテーブルにも INSERT と UPDATE をする（`JpaEntities`、`Jpql`、`SpringDataMethods`、`JpaJoinedInheritanceTest`）
  - `batchUpdate("DELETE FROM b1", makeSql())` のように 2 つめから先にリテラルが無いと、警告なしに 1 つめだけを文にしていた。String を返す自分のメソッドと String のフィールドは SQL として読み、SQL か引数か分からない値は警告に出す（`JdbcQueryReader`、`JdbcConnectionVarTest`）
  - `future.exceptionally(...).join()` のように、結果の型を変えないメソッドのあとに `join()` をつないだ式の型を決めていなかった（`Declarations`、`FutureAndFunctionTypeTest`）
  - `${...}` の値で、要素が 1 つの変数か `+` の式の `String.join` を読んでいなかった（`VariableTracer`、`DollarValuesTest`）
  - CLI で、引用符を書いた条件の値を、さらに引用符で囲んで読めなくしていた。空白を含む条件は値だけを囲む（`Cli`、`CliTest`）
  - 列の使われ方の表の「?.email」の行から、列の名前だけの `col:email` で絞り込み、表の件数と食い違っていた。`col:?.email` は、どのテーブルの列かが決まらない列だけに一致させる（`SearchQuery`、`app.js`、`UnknownTableColumnTest`）
  - `col@foo:`、`source:xmls`、`called:yse`、`parse:okay`、`table:` が案内なく 0 件になっていた。画面の一覧の上と CLI に案内を出す。画面は `col@foo:` を条件のチップにしない（`SearchQuery`、`WebServer`、`Cli`、`app.js`、`SearchProblemsTest`）
  - NBSP で区切った語を、サーバーは 1 語、画面は 2 語にしていた。サーバーも区切る（`SearchQuery`、`SearchProblemsTest`）
  - 「どれかの語」のときのテーブルの案内のボタンが、文言と違う結果にしていた。そのときは出さない。条件を組み立てる画面の件数に、文の種類の絞り込みを含むと書く。`table:users|` の説明に空の選択肢を入れない（`app.js`）
  - 影響範囲、呼び出しの流れ、定義へ移る、値の 1 段さかのぼりで、呼び出しの木を作り終えるまで要求を待たせていた。202 を返して裏で作り、画面は作っていることを出しながら送り直す（`WebServer`、`app.js`、`WebServerTest`）
  - ファイルの一覧の並べ替えを要求のたびにしていた。世代ごとに 1 度だけ作る（`WebServer`）
  - 読み込みの呼び出し元探しで、入れ子のクラスを探すたびにすべてのファイルのフォルダを作り直し、mapper の名前の数千の選択肢の正規表現をファイルごとに試していた。フォルダと型の名前を作り置きし、名前は語に分けて引く。芋道の呼び出し元探しは 97 秒から 68 秒になった（`JavaSources`、`WordSet`、`CallerFinder`、`Imports`）
  - 名前が `*Mapper.xml` なのに mapper の要素が無いファイル（空、バイナリ）を、警告なしに飛ばしていた（`MapperScanner`、`FileFormatsTest`）
  - 警告が数千件あると、画面に全部の項目を作っていた。種類ごとに 500 件まで並べ、絞り込みとコピーはすべてを対象にする（`app.js`）
  - 芋道、RuoYi-Vue-Plus、JeecgBoot、サンプルの文と呼び出し元の数は、直す前と同じだった
  - 直さないもの:
    - 型を変える `exceptionallyCompose`。JDK の `exceptionallyCompose` は結果の型を変えない（`Function<Throwable, ? extends CompletionStage<T>>` を受けて `CompletableFuture<T>` を返す）ので、その形はコンパイルできない
    - 読み込みの並列化。SQL の構文解析はすでに並列にしている。呼び出し元探しは 1 回の走査で表を作りながら進むので、走査の前に解析だけを並列にしてみたが、時間は変わらなかった（解析は時間の多くを占めていなかった）。代わりに、測って時間のかかっていた所の繰り返しを除いた
    - スキーマの候補とファイルの一覧の応答の上限。ファイルの木と条件の候補はすべての名前を使う。ファイルの一覧は世代ごとに作り置きにした
    - 条件を組み立てる画面で `parse:ok|ng` と `called:yes|no` を行にすること。どの文にも当てはまるので、絞り込まないことを案内に出す

## 2026-12-22 外部の確認（25c9612）の残りへの対応

- 観点: Issue #8 の対応の境界条件
- 範囲: 25c9612 の確認で出た 8 件。画面は動かして確かめていない（`app.js` は構文を node で確かめた）
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 8 件とも当てはまり、すべて直した
  - JPA の `@Query` とメソッド名のクエリ、名前付きクエリ、JDBC、MyBatis-Plus では、元の記述を行全体で切り取っていた。文の所だけを切り取り、JDBC と `EntityManager` では呼び出しを書いた文にする。JDBC と `EntityManager` の呼び出し元のコードもほかの呼び出し元と同じく 200 字で打ち切る。JDBC の 5,000 件を 1 行に並べたファイルで、元の記述の合計は約 1 億字から約 26 万字に、読み込みは 6.2 秒から 1.8 秒になった（ヒープ 512 MB。`JavaMapperReader`、`SqlText`、`OneLineSourceTest`）
  - 開始タグが複数の行にわたり、その終わりの行に次の文も並ぶ XML で、次の文の開始タグをこの文の始まりとしていた。タグの終わりからさかのぼって始まりを決める。`orm.xml` の名前付きクエリでも同じ処理を使う（`XmlSource`、`OneLineSourceTest`）
  - JPQL の UPDATE と DELETE、`deleteBy` で、継承の JOINED の親のテーブルと `@SecondaryTable` のテーブルに更新と削除を付けず、列も主なテーブルの列にしていた。主キーで結合した 1 つの UPDATE か DELETE にする（`Jpql`、`JpaJoinedInheritanceTest`）
  - JPQL で、親のテーブルの列を埋め込みのフィールド、外部キー、関連の JOIN、別名の無いエンティティから使うと、主なテーブルの列にしていた。エンティティを読む SELECT では、親と二次のテーブルの `*` も列に入れる（`Jpql`、`SpringDataMethods`、`JpaJoinedInheritanceTest`）
  - `-parse:ok|ng` は 0 件になるのに、「絞り込みません」と案内していた。`-` を付けた条件の案内を、実際の結果に合わせる（`SearchQuery`、`SearchProblemsTest`）
  - 呼び出しの木を待つ画面の要求を、作り終えるまで送り続けていた。ほかの文やタブに移ったらやめ、移らなくても 10 分でやめて知らせる（`app.js`）
  - `batchUpdate` に、型変数を返すメソッド（`<T> T pick(T a)`）の値を渡すか、1 つめにほかのクラスの定数を渡すと、2 つめから先を警告なしに落としていた。SQL か分からない値として警告に出す（`JdbcQueryReader`、`JdbcConnectionVarTest`）
  - 入れ子の mapper（`Outer$InnerMapper`）が 1 つあると、すべての mapper の名前を正規表現で探していた。`$` を含む名前も語に分けて引く（`WordSet`、`WordSetTest`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道の文、テーブル、列、呼び出し元、警告は、直す前と同じだった

## 2026-12-22 全体のセルフレビューとデバッグ（67d272e）

- 観点: 直前の対応（018e0a5）で試していない書き方、JPA と JDBC の漏れ、画面の動き、API の変則的な入力
- 範囲: JPQL の書き換え（27 とおり）、JDBC と JdbcTemplate の呼び出し方（約 30 とおり）、SQL の解析（26 とおり）、API の誤った引数（19 とおり）。画面はサンプルを読み込んで Edge で操作した（検索、CRUD 表、列の使われ方の表、影響範囲、呼び出しの流れ、102 件の文の詳細）。MyBatis の動的 SQL、`${...}` の値、MyBatis-Plus の推定、CLI、起動と終了は対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 7 件。すべて直した。SQL の解析、API、画面では誤りは見つからなかった
  - 別名の無いエンティティが副問い合わせにもあると、別名の無い語を列に置き換えていなかった。`update Savings set owner = ?1 where id in (select ...)` で、書き換える親のテーブルが出なかった。語を書いた問い合わせから外側へ順に、その名前のフィールドを持つエンティティを探す（`Jpql`、`JpaJoinedInheritanceTest`）
  - 継承の JOINED の親のエンティティを読むか削除するときに、子のテーブルが注意も無く欠けていた。TABLE_PER_CLASS の親は、子のテーブルが入っていないことを注意に出す（`JpaEntities`、`Jpql`、`SpringDataMethods`、`JpaJoinedInheritanceTest`）
  - 継承の JOINED の親に主キーのほかのフィールドが無いと、親のテーブルが欠けていた（`JpaEntities`、`JpaJoinedInheritanceTest`）
  - HQL の `insert into エンティティ` と `update versioned` のエンティティを、テーブルの名前にしていなかった（`Jpql`、`JpaJoinedInheritanceTest`）
  - エンティティの名前を別名の代わりに書いた式（`Savings.owner`）を、列に置き換えていなかった（`Jpql`、`JpaJoinedInheritanceTest`）
  - `new JdbcTemplate(ds).update(...)`、`JdbcClient.create(ds).sql(...)`、キャストした式、`holder.getJdbcTemplate()` と `holder.jdbcTemplate` からの呼び出しを、警告なしに落としていた（`JdbcQueryReader`、`JdbcConnectionVarTest`）
  - 同じ行の 2 つの呼び出しが同じ id の文になり、id の重複の警告が出ていた。2 つめからの id に `#2` を付ける（`JdbcQueryReader`、`JpaQueryReader`、`JdbcConnectionVarTest`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples の結果は直す前と同じだった。芋道では、`new JdbcTemplate(...)` から呼んだ 23 件の文が増え、ほかは同じだった

## 2026-12-22 続きのセルフレビューとデバッグ（04f3a25）

- 観点: 前の節で対象外にした範囲の漏れ
- 範囲: MyBatis の動的 SQL とアノテーション（28 とおり）、`${...}` の値、MyBatis-Plus の推定（メソッド 14 個）、mapper の呼び出し方（40 とおり）、CLI のオプション（15 とおり）、起動と終了（Java 8 での案内、2 つめの起動、`--stop`、ポートの指定）。検索の画面とタスクトレイは対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 4 件。すべて直した。動的 SQL、MyBatis-Plus、CLI では誤りは見つからなかった
  - `entry.getValue()`、`map.values().stream().findFirst().get()`、`map(Map.Entry::getValue)`、`Objects.requireNonNull(mapper)`、`Iterator` の `next()`、`List.of(mapper)` を入れた `var`、レコードの成分を取り出すラムダとパターンなどからの呼び出しを、呼び出し元と呼び出しの木に入れていなかった。40 とおりのうち 15 とおりで漏れていた（`Declarations`、`HeldValueCallsTest`）
  - 型の決まらない変数の名前に mapper か dao の語が無いと、上の漏れを警告にも出していなかった。変数に値を入れた式とその型からも見分ける（`CallerFinder`、`Declarations`、`HeldValueCallsTest`）
  - 動いているアプリのポートを書いたファイル（`instance.port`）に範囲の外の番号があると、起動も終了もできなかった（`Launcher`、`LauncherPortTest`）
  - `--port=70000` でスタックトレースを出していた。使える範囲を案内する（`Launcher`、`LauncherPortTest`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道の文と呼び出し元は、直す前と同じだった。芋道の読み込みの時間も変わらなかった
  - 直さないもの:
    - `(m = userMapper).find()`、`new Holder<>(userMapper).get().find()`、`holder.value.find()` で `value` の型が型変数のもの、`this.<UserMapper>bean().find()`。まれな書き方なので対応しない。後ろの 3 つは警告にも出ない

## 2026-12-22 続きのセルフレビューとデバッグ（8a605c2）

- 観点: ファイルをまたぐ呼び出しの漏れ、JPA と Spring Data JDBC の列の対応、画面の操作
- 範囲: ほかのファイルのクラスから取り出した mapper の呼び出し（22 とおり）、JPA のクエリとエンティティの書き方（約 35 とおり）、Spring Data JDBC の埋め込み。画面は Edge で、条件を組み立てる画面との往復（16 とおり）、ソースの表示、2 つのタブでの読み込み直しを試した。影響範囲の入口の種類、CSV の中身、文字コードは対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 9 件。すべて直した。画面では誤りは見つからなかった
  - `holder.getAll().get(0).find()` のように、ほかのファイルのメソッドが返す `List`、`Map`、`Optional` などから取り出した mapper の呼び出しを、警告なしに落としていた。22 とおりのうち 15 とおりで漏れていた。継承したメソッドと、Lombok が作る getter からも決める（`MemberTypes`、`Declarations`、`HeldValueCallsTest`）
  - `@AttributeOverride` を読まず、埋め込みのフィールドと親クラスから受け継いだフィールドの列を、書き換える前の名前にしていた（`JpaEntities`、`JpaMappingVariantsTest`）
  - `@ElementCollection` の要素が `@Embeddable` のクラスのとき、その列を持ち主のテーブルの列にしていた。`JOIN i.tags t` は、値のテーブルではなく `i.tags` というテーブルにしていた（`JpaEntities`、`Jpql`、`JpaMappingVariantsTest`）
  - `deleteByName` のようなメソッドで、多対多の結合のテーブルと要素のコレクションのテーブルの削除が出ていなかった（`JpaQueryReader`、`SpringDataMethods`、`JpaMappingVariantsTest`）
  - `@IdClass` の複合の主キーを、最後の 1 列だけにしていた（`JpaEntities`、`JpaMappingVariantsTest`）
  - `@Formula` のフィールドを列として数え、`updatable = false` の列を UPDATE に入れていた（`JpaEntities`、`SpringDataMethods`、`JpaMappingVariantsTest`）
  - `TREAT(p AS Card).brand` の列が出ず、`com.example.Status.OPEN` のような enum の定数を列にしていた（`Jpql`、`JpaMappingVariantsTest`）
  - レコードで書いた `@Embeddable` の列を読んでいなかった（`JpaEntities`、`JpaMappingVariantsTest`）
  - Spring Data JDBC で、埋め込みのフィールドを使う `findByDimWidth` の列に prefix が付かず、レコードの `@Transient` の成分を列にしていた（`JpaEntities`、`JpaMappingVariantsTest`）
  - サンプル、RuoYi-Vue-Plus、芋道の結果と、spring-data-examples の文、テーブル、列、呼び出し元は、直す前と同じだった（2 件の注意の文だけが変わった）。芋道の読み込みは 95 秒から 91 秒で、変わらなかった

## 2026-12-22 続きのセルフレビューとデバッグ（926d43d）

- 観点: 影響範囲の入口、文字コード、CSV の中身
- 範囲: 入口になるメソッドの書き方（36 とおり）、mapper XML の文字コード（12 とおり）、Java のソースの文字コード（5 とおり）、画面の 4 つの表の CSV（件数、列の数、改行、数式になる値、長い値）。芋道と RuoYi-Vue-Plus では、すべての文の影響範囲を直す前と比べた。Markdown の出力は対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 9 件。すべて直した
  - UTF-8 と宣言したか宣言の無い Shift_JIS の mapper XML を、警告なしに文字化けさせていた。読める文字コードで読み、MyBatis では読めないことを警告に出す（`MapperScanner`、`EncodingsTest`）
  - BOM のある UTF-16 の Java のソースを、警告なしに読み飛ばしていた（`JavaSources`、`EncodingsTest`）
  - EUC-JP の Java のソースを、Windows-31J として読んで文字化けさせていた（`JavaSources`、`EncodingsTest`）
  - 1 行にいくつものメソッドを書いたファイルで、呼び出し元のメソッドを、その行の最後のメソッドにしていた（`CallGraph`、`Impact`、`FrameworkEntriesTest`）
  - 同じ行の 2 つのメソッドが同じ文を呼ぶとき、呼び出し元を 1 つだけにしていた（`CallerFinder`、`Impact`、`FrameworkEntriesTest`）
  - API のパスに書いた定数（`@GetMapping(ApiPaths.USERS)`）を、式のまま表示していた。README には書いていなかった（`CallGraph`、`FrameworkEntriesTest`）
  - 同じファイルに書いたほかのクラスの定数を、構文木を残さずに読んだファイルでは解決できなかった（`JavaSources`、`FrameworkEntriesTest`）
  - フィルター、インターセプター、`@ExceptionHandler`、GraphQL、`@XxlJob`、`RocketMQListener` などのメソッドを、呼び出し元が見つからないメソッドにしていた（`CallGraph`、`FrameworkEntriesTest`）
  - CSV に、Excel の 1 つのセルの上限（32,767 字）を超える SQL を出していた。上限で打ち切り、そのことをセルに書く（`Csv`、`CsvCellTest`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道の読み込みの結果は、直す前と同じだった。芋道の影響範囲では、フィルターなど 16 個のメソッドの入口の表示が変わった

## 2026-12-22 続きのセルフレビューとデバッグ（f2bfd77）

- 観点: SQL の式の中の列の漏れ、影響範囲の Markdown、resultMap のネストした select
- 範囲: 式と句の書き方（198 とおり。目印の列が記録されるかを調べた）、SQL の文（35 とおり）、resultMap のネストした select（継承、discriminator、constructor、循環、複数の resultMap）、画面の「Markdown をコピー」（4 とおりの検索）
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 6 件。すべて直した。resultMap のネストした select では誤りは見つからなかった
  - `SUBSTRING(a FROM b FOR c)`、`POSITION(... IN a)`、`OVERLAY`、`MATCH(a, b) AGAINST (...)`、`a IS UNKNOWN`、`JSON_OBJECTAGG` の列と、その中の副問い合わせのテーブルを記録していなかった。構文解析の部品が、これらの式の中を調べないため（`ColumnUsages`、`SqlAnalyzer`、`SqlAnalyzerTest`）
  - PostgreSQL の `data#>>'{a}'` の列を `data#` という名前にしていた（`SqlAnalyzer`、`SqlAnalyzerTest`）
  - `ON CONFLICT (email)` の列を記録していなかった（`ColumnUsages`、`SqlAnalyzerTest`）
  - `MERGE INTO t USING dual ON (id = ?)` の `id` を、どのテーブルの列か決まらない列にしていた（`ColumnUsages`、`SqlAnalyzerTest`）
  - MySQL の `SELECT @n := @n + 1` を構文解析できず、列を記録していなかった（`SqlAnalyzer`、`SqlAnalyzerTest`）
  - 影響範囲の Markdown で、検索語にバッククォートがあるとコードの囲みが崩れ、`<init>` が HTML のタグとして消え、一致する文が無いときに見出しだけが残っていた（`app.js`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道の結果は、直す前と同じだった
  - 直さないもの:
    - `FOR UPDATE OF a` と `SELECT TOP (a)` の列。ロックする対象と件数の指定で、値を読み書きする列ではない。`TOP` に列を書くことはまれ
    - `a[b]` の `b`。SQL Server の `[b]` という名前と区別できない
    - 構文解析できない `a IS JSON`、`a = (+) b`、`WHERE CURRENT OF c`、`SET a = 1, (b, c) = (SELECT ...)`。構文解析の誤りは表示している

## 2026-12-22 外部の確認（9eb9c8a）の指摘への対応

- 観点: 型の推定による誤った帰属と、警告に出ない漏れ
- 範囲: 25c9612 より後の 7 つのコミットへの指摘（中 7 件と、低めの 5 件）。すべて再現してから直した
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 12 件とも当てはまり、すべて直した。確かめる途中で見つけた 1 件も直した
  - `TREAT(a AS Checking).brand` の型を捨て、同じ名前のフィールドを持つ最初の子の列にしていた。書いた子の列にし、`TREAT` を書かずに子が決まらないときは注意に出す（`Jpql`、`JpaEntities`、`JpaMappingVariantsTest`）
  - 型の分かるフィールドと getter でも、`jdbcTemplate` という名前なら JdbcTemplate の文にしていた。名前で決めるのは、宣言が見えないときだけにする（`JdbcQueryReader`、`JdbcConnectionVarTest`）
  - `insert into 子エンティティ` で、継承の JOINED の親と `@SecondaryTable` のテーブルへの INSERT が欠けていた。列の入るテーブルごとに INSERT を分ける（`Jpql`、`JpaQueryReader`、`JpaMappingVariantsTest`）
  - 引数の数の同じオーバーロードを、先に書いたものの型にしていた。渡した値の型で絞り、決まらなければ警告に出す（`Overloads`、`Declarations`、`HeldValueCallsTest`、`AlternativeReceiverTest`）
  - ファイルの名前と違う型（同じファイルに書いた package-private のクラス）のメンバーを、警告なしに引けなかった（`MemberTypes`、`JavaSources`、`HeldValueCallsTest`）
  - 自分のクラスの `get()` などでも、宣言した戻り値の型より、型引数を優先していた。`List.remove(0)`、`BlockingQueue.take()`、`NavigableMap.firstEntry()` などからの呼び出しは、警告なしに落としていた（`Declarations`、`HeldValueCallsTest`）
  - 半角カナだけの Shift_JIS の Java のソースを、EUC-JP として読んで文字化けさせていた。Shift_JIS と宣言して UTF-8 で書いた mapper XML は警告なしに文字化けし、BOM の無い UTF-16 の Java のソースは読めなかった（`JavaSources`、`MapperScanner`、`EncodingsTest`）
  - `org.springframework.jdbc.core.simple.JdbcClient.create(ds)` のようにパッケージから書いた呼び出しを、警告なしに落としていた（`JdbcQueryReader`、`JdbcConnectionVarTest`）
  - 引数が 3 つの `doFilterInternal` なら、フィルターでないクラスでも入口にしていた（`CallGraph`、`FrameworkEntriesTest`）
  - Micronaut の `@Get("/users")` を入口にしていなかった。API を呼ぶ側の Forest の `@Get` と区別するため、import を見る（`CallGraph`、`FrameworkEntriesTest`）
  - `SELECT dummy FROM dual` で、テーブルに出さない `dual` の列を出していた。`FROM dual, a` では `dummy` を `a` の列にしていた（`SqlAnalyzer`、`ColumnUsages`、`SqlAnalyzerTest`）
  - 影響範囲の Markdown で、パスや名前の `*`、`[`、語の端の `_` が、強調やリンクになることがあった（`app.js`）
  - 指摘の外で見つけたもの: `class MyTemplate extends JdbcTemplate` の型の変数からの呼び出しを、警告なしに落としていた（`MemberTypes`、`JdbcQueryReader`、`JdbcConnectionVarTest`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道の結果は、直す前と同じだった。芋道の呼び出しの木を作る時間は、26 秒から 28 秒になった

## 2026-12-22 指摘への対応（69e86ce）のセルフレビュー

- 観点: 直前の対応で足した型の推定、オーバーロードの絞り込み、JPQL の子のエンティティ、文字コードの判定
- 範囲: 9eb9c8a から 69e86ce までの差分。オーバーロードと受け継いだメソッド（32 とおり）、子のエンティティのクエリ（12 とおり）、JDBC の型（9 とおり）、文字コード（10 とおり）を試した。画面は対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 11 件。すべて直した。上の 4 件は 69e86ce で入れたもの、次の 4 件は前からあったもの、最後の 3 件は直したコードをもう一度読んで見つけたもの
  - 孫のエンティティがフィールドを受け継いでいるだけで、どの子のフィールドか決まらないという注意を出していた（`JpaEntities`、`JpaMappingVariantsTest`）
  - `TREAT` に書いたエンティティが見つからないときに、知らせずにほかの子の列にしていた（`Jpql`、`JpaMappingVariantsTest`）
  - オーバーロードの絞り込みが Java の規則と違っていた。クラスの型変数の引数を合わないものとし、`int` の値を `Long` の引数に渡せるものとし、`f(long)` と `f(double)` を 1 つに決めていなかった（`Overloads`、`MemberTypes`、`HeldValueCallsTest`）
  - 句読点とかぎ括弧だけの EUC-JP を、半角カナとして読んでいた（`JavaSources`）
  - 方式を書かない `@Inheritance`（既定の SINGLE_TABLE）の子のエンティティを、別のテーブルにしていた（`JpaEntities`、`JpaMappingVariantsTest`）
  - ほかのファイルの親クラスやインターフェースから受け継いだメソッドの戻り値からの呼び出しを、落とすか、見つけているのに型が決まらないという警告を出していた（`CallerFinder`、`HeldValueCallsTest`）
  - `class Bag extends ArrayList<UserMapper>` のように入れ物を継承したクラスから取り出した mapper の呼び出しを、警告なしに落としていた（`MemberTypes`、`Declarations`、`HeldValueCallsTest`）
  - enum の定数を渡した値の型を決めていなかった（`MemberTypes`、`HeldValueCallsTest`）
  - `f(Object)` と `f(Bar)` に型の継承が分からない値を渡すと、`f(Bar)` だけに絞り、呼び出し元から落としていた。型が違う引数に、数と String のほかの値を渡しているときは絞らない（`Overloads`、`HeldValueCallsTest`）
  - 型引数が分からず仮に Object とした値を、Object の値として絞っていた（`Declarations`、`HeldValueCallsTest`）
  - 1 つの呼び出しを調べる途中で例外が起きると、知らせずに飛ばしていた。1,500 回つないだ式の呼び出しで起きることを確かめ、警告に出すようにした。テストは、起きるかどうかがスタックの大きさで変わるので書いていない（`CallerFinder`、`LibraryReport`）。4 つのプロジェクトの読み込みでは、飛ばされていた例外は無かった
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道の結果は、直す前と同じだった
  - 直さないもの:
    - `f(Collection)` と `f(List)` に `ArrayList` を渡したとき、両方を候補に残すこと。JDK の型の継承は調べていない。候補が増える側の誤りで、漏れにはならない
    - GBK の Java のソース。UTF-8 でないソースは Windows-31J か EUC-JP として読む

## 2026-12-22 javac と比べるセルフレビュー（69e86ce のあとの未コミットの変更を含む）

- 観点: 型の推定の漏れと誤った帰属を、手で選んだ例ではなく、機械的に作った例で確かめる
- 範囲: `Declarations`、`Overloads`、`MemberTypes` の型の決め方。JPA、SQL の解析、画面は対象外
  - オーバーロード: 引数の型 28 種類と渡す値 45 種類を乱数で組み合わせ、`javac` が選んだメソッドと比べた（23 回、約 12,000 の呼び出し）
  - 入れ物から取り出す式: List、Map、Stream、Optional などの式と使い方を乱数で組み合わせ、`javac` でコンパイルできたものを、呼び出し元の検索と呼び出しの木の両方で調べた（6 回、約 5,400 の式）。同じ id を持つおとりの mapper を混ぜた版でも 3 回調べた
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: はじめの 1 回ずつで、オーバーロードは 522 のうち 6、取り出す式は 896 のうち 197 が、警告なしに漏れていた。直したあとは、どの回も漏れは 0 で、おとりとの取り違えも 0
  - オーバーロードを Java と違う順に選んでいた。箱から出して `f(int)` を呼ぶより先に、継承で `f(Object)` を呼ぶ。`Number` に String を、`CharSequence` に数を渡せるものとし、`1.5f` を double としていた（`Overloads`、`Declarations`、`HeldValueCallsTest`）
  - `collect(Collectors.toMap(...))`、`groupingBy(...)`、`mapping(...)` で集めた Map と List から取り出した mapper の呼び出しを落としていた（`Declarations`、`HeldValueCallsTest`）
  - `new ArrayList<>(mappers)`、`List.copyOf(mappers)`、`Collections.unmodifiableList(mappers)` で写したものも落としていた（同上）
  - `map(byName::get)`、`mapToObj(i -> mappers.get(i))`、`flatMap(Holder::find)`、`reduce(...)`、`Stream.concat(...)` の先も落としていた（同上）
  - `Result<UserMapper>` の `getData()` のように、戻り値やフィールドの型が型引数で決まるもの、`var x = holder.mapper;`、2 次元の配列、`toArray(new UserMapper[0])[0]` も落としていた。呼び出しの木でも同じだった（`Declarations`、`MemberTypes`、`CallerFinder`、`CallGraph`、`HeldValueCallsTest`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道の結果は、直す前と同じだった
  - 乱数で作る検証のプログラムは、リポジトリに入れていない。見つけた書き方は `HeldValueCallsTest` に入れた

## 2026-12-22 Hibernate と比べるセルフレビュー（19a4942 のあと）

- 観点: JPA の文に出すテーブルと列が、Hibernate の実行する SQL と合っているか
- 範囲: `Jpql`、`JpaEntities`、`SpringDataMethods`、`JpaQueryReader`。継承の 3 つの方式、`@SecondaryTable`、埋め込みのクラス、複合の主キー、多対多の関連、`@ElementCollection` のあるエンティティで、JPQL、メソッドの名前のクエリ、受け継ぐメソッドを合わせて 177 とおり実行した（Hibernate 6.6.4、Spring Data JPA 3.4.1、H2）。Hibernate の SQL とテーブルと操作の種類、列を比べた。Spring Data JDBC、R2DBC、MyBatis、画面は対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 10 件。すべて直した。漏れの無い文は 177 のうち 124 から 135 に増えた。残りの 42 は下の「直さないもの」に当たる
  - JPQL の `DELETE` と `deleteAllInBatch` で、多対多の中間のテーブルと `@ElementCollection` のテーブルの削除が注意も無く欠けていた（`Jpql`、`SpringDataMethods`）
  - メソッドの名前から作る削除（`deleteByOwner`）に、はじめに読む SELECT と、子のエンティティだけが持つ関連の削除が入っていなかった（`JpaQueryReader`、`SpringDataMethods`）
  - `TABLE_PER_CLASS` の親のエンティティの文で、子のテーブルを注意に出すだけだった。子のテーブルの SQL も入れる（`Jpql`、`SpringDataMethods`）
  - `IS EMPTY`、`SIZE`、`MEMBER OF` で、中間のテーブルを注意に出すだけだった。副問い合わせにする（`Jpql`）
  - `JOIN FETCH` したエンティティの、`JOINED` の子のテーブルが欠けていた（`Jpql`）
  - `SELECT p.keeper FROM Pet p` で、関連先のテーブルが欠けていた（`Jpql`）
  - `TYPE(a) = Card` で、子のテーブルが欠け、`Card` を列にしていた（`Jpql`）
  - `INSERT INTO Line (key.ordNo, key.seq, qty)` の列を、テーブルの列の名前にしていなかった（`Jpql`）
  - すぐに読む関連（EAGER）のテーブルが文に入っていないことを、知らせていなかった。注意に出す（`JpaEntities`）
  - 相手の側に外部キーのある `@OneToOne` は、`LAZY` と書いても Hibernate がすぐに読む。これも注意に出す（`JpaEntities`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道を直す前と比べた。文のテーブルが変わったのは spring-data-examples の 2 件（メソッドの名前から作る削除に SELECT が付いた）だけで、ほかの差はサンプルと spring-data-examples に EAGER の注意が付いたことだった
  - 見つけた書き方のテストは `JpaMappingVariantsTest` に入れた。Hibernate で SQL を実行するプログラムは、リポジトリに入れていない
  - 直さないもの:
    - EAGER の関連のテーブルを文に入れること。関連の先の関連まで続くので、注意に出すだけにする
    - `save` の前の SELECT。前から注意に出している
    - `UPDATE` と `DELETE` で、Hibernate が対象の行を一時テーブルに集めるための SELECT。データベースによって使わないこともあり、書き込むテーブルは文に入っている
    - `@SecondaryTable` の列がすべて null のときに、`save` がその行を削除すること

## 2026-12-22 Hibernate と比べるセルフレビューの 2 回目（6fc4e73 のあと）

- 観点: 1 回目に直したコードが、直すときに使わなかったエンティティと書き方でも合っているか。Hibernate が自動で足す条件が入っているか
- 範囲: `Jpql`、`JpaEntities`、`SpringDataMethods`、`JpaQueryReader`。1 回目と同じ環境（Hibernate 6.6.4、Spring Data JPA 3.4.1、H2）で、新しく作った 2 組のエンティティのクエリ 314 とおりを実行し、テーブルと操作の種類、列を比べた。Spring Data JDBC、R2DBC、MyBatis、画面は対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 9 件。すべて直した。はじめの 3 件は、よく使う書き方なのに注意も出ていなかった
  - `@SQLRestriction`、`@Where`、`@SoftDelete` の条件の列が出ず、`@SQLDelete` と `@SoftDelete` の論理削除を DELETE としていた（`JpaEntities`、`Jpql`、`SpringDataMethods`、`JpaQueryReader`）
  - 別名の無い `from Item where parent.iname = 'x'` や `from Party where made is empty` で、関連先のテーブルと列が欠けていた（`Jpql`）
  - 1 つのテーブルにまとめる継承で、子を見分ける列（`dtype` など）が出ていなかった（`JpaEntities`、`Jpql`、`SpringDataMethods`）
  - `exists (select k from i.kids k where k.price > 1)` のように副問い合わせの FROM にコレクションを書くと、構文の正しくない SQL になり、WHERE の列が欠けていた（`Jpql`）
  - 相手の側に外部キーのある `@OneToOne` を `a.prof is null` と書くと、相手のテーブルが欠けていた（`Jpql`）
  - `m.job.shop.items is empty` のように、埋め込みのクラスを通るコレクションのテーブルを、注意に出すだけだった（`Jpql`）
  - `SELECT a.branch.accts` のように SELECT に書いたコレクションの、`JOINED` の子のテーブルが欠けていた（`Jpql`）
  - `TYPE(i.maker) = Firm` のように、関連をたどる `TYPE` の関連先のテーブルが欠けていた（`Jpql`）
  - `KEY(a)` を Map の値の列にしていた。`@MapKeyColumn` と `@OrderColumn` の列は、`save` の INSERT にも入れる（`JpaEntities`、`Jpql`、`SpringDataMethods`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道を 6fc4e73 と比べた。差は spring-data-examples の 1 件で、子のエンティティのある `User` の `save` に `dtype` の列が付いた
  - 見つけた書き方のテストは `JpaMappingVariantsTest` に入れた
  - 直さないもの:
    - 1 回目に「直さないもの」とした、EAGER の関連と、一時テーブルに集めるための SELECT
    - `u.roles is not empty` の関連先が `@SoftDelete` のときに、Hibernate が関連先のテーブルも外部結合で読むこと。結果に影響しない結合で、中間のテーブルは文に入っている
    - `TABLE_PER_CLASS` の子のエンティティの UPDATE と DELETE で、Hibernate 6.6.4 が親のテーブルにも書き込むこと。UPDATE は、親のテーブルに無い列を書いてエラーになった

## 2026-12-22 Hibernate と比べるセルフレビューの 3 回目（2 回目の未コミットの変更を含む）

- 観点: 2 回目に足した条件の処理が、継承と組み合わせても合っているか。まだ試していない外部キーの書き方で、結合の列が合っているか
- 範囲: `JpaEntities`、`Jpql`、`SpringDataMethods`。1 回目と同じ環境で、新しく作った 1 組のエンティティのクエリ 156 とおりを実行し、テーブルと操作の種類、列を比べた。`JOINED` と `TABLE_PER_CLASS` の継承と論理削除の組み合わせ、複合の外部キー、`@MapsId`、`@IdClass`、WHERE に OR、CASE、窓関数、WITH、UNION のある JPQL を含む。Spring Data JDBC、R2DBC、MyBatis、画面は対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 8 件。すべて直した。漏れの無い文は、156 のうち 97 から 132 に増えた。はじめの 2 件は 2 回目に入れたもの、残りは前からあったもので、注意も出ていなかった
  - `JOINED` の継承の親に `@SoftDelete` を書くと、親のテーブルの列を子のテーブルの列とし、論理削除なのに親のテーブルの行を DELETE していた（`JpaEntities`、`Jpql`、`SpringDataMethods`）
  - `existsById` と `deleteAllInBatch` に足した条件が、結合していないテーブルの列を使っていた（`SpringDataMethods`）
  - 複合の外部キー（`@JoinColumns`）を、実際には無い 1 つの列（`ord_id` など）にしていた。`@JoinTable` の複合の列も、1 つめだけを使っていた（`JpaEntities`、`Jpql`、`SpringDataMethods`）
  - `referencedColumnName` で主キーでない列を参照する関連を、主キーと結合していた（`Jpql`）
  - `@PrimaryKeyJoinColumn` に書いた子のテーブルの主キーの名前と、`@MapsId` で外部キーと共有する主キーの名前を読んでいなかった（`JpaEntities`）
  - 外部キーの列の名前を書いていないとき、関連先の主キーの列の名前にかかわらず `_id` を付けていた（`JpaEntities`）
  - 関連のフィールドに書いた `@SQLRestriction`、`@Where`、`@SQLJoinTableRestriction` の条件が出ていなかった（`JpaEntities`、`Jpql`）
  - `JOINED` の継承の親に `@DiscriminatorColumn` を書いたとき、`TYPE` と INSERT にその列が出ていなかった（`JpaEntities`、`Jpql`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道の結果は、直す前と同じだった
  - 見つけた書き方のテストは `JpaMappingVariantsTest` に入れた
  - 直さないもの:
    - 1 回目と 2 回目に「直さないもの」とした、一時テーブルに集めるための SELECT と、`save` の前の SELECT
    - `@OrderBy` を書いたコレクションを `JOIN FETCH` したときに、Hibernate が足す ORDER BY の列
    - 複合の外部キーを `SET l.ord = ?1` のように更新するときの、2 つめからの列。注意に出す

## 2026-12-22 MyBatis-Plus と Spring Data JDBC の SQL との比較（a310085 のあと）

- 観点: 本物のライブラリと機械的に比べたことの無い、MyBatis-Plus と Spring Data JDBC の SQL の推定が合っているか
- 範囲: 画面と、Wrapper に書いた条件、Spring Data R2DBC は対象外
  - `MybatisPlusTables`、`MybatisPlusMethods`: アノテーションの設定を変えた 21 のエンティティで BaseMapper のメソッド 357 とおりを実行し、テーブルと列を比べた（MyBatis-Plus 3.5.12、H2）。`logic-delete-field` と `table-prefix` を設定した場合も同じ数を比べた
  - `SpringDataMethods`、`JpaQueryReader`: 子と孫のエンティティ、`@Version` などのある 3 つの集約で、受け継ぐメソッドとクエリ 45 とおりを比べた（Spring Data JDBC 3.4.1。メソッドの名前から作る削除は 3.5.6 と 4.0.0 も）
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 10 件。すべて直した
  - MyBatis-Plus（`MybatisPlusTables`、`MybatisPlusMethods`、`MybatisPlusOptionsTest`）
    - `@TableName(Names.TAB)` のように定数で名前を書くと、文を 1 つも作らなかった（テーブルを推定できないという警告は出ていた）
    - 論理削除の `deleteById` で、一緒に更新する `update_time` などの列（`fill`）が出ていなかった
    - エンティティを渡す `update` で、`@Version` の条件が出ていなかった
    - `@OrderBy` の列が出ていなかった
    - `excludeProperty` に書いたフィールドと、`FieldStrategy.NEVER` の列を入れていた
    - 論理削除の値が `null` のとき、`IS NULL` ではなく `= null` と書いていた。`update = "%s + 1"` も読んでいなかった
  - Spring Data JDBC（`SpringDataMethods`、`JpaQueryReader`、`SpringDataRelationalTest`）
    - 集約の孫のエンティティのテーブルを、注意に出すだけだった。主キーのある子の中のものは SQL に入れる
    - `findByMemo` と `deleteByMemo` のようなクエリで、集約の中のエンティティのテーブルが欠けていた。`@Query` でエンティティを返すときは注意に出す
    - `@Version` の条件が出ず、`@ReadOnlyProperty` と `@InsertOnlyProperty` の列を書き込むものとしていた
  - JPA の `@Version` の条件も、`save` の UPDATE と 1 件ずつの DELETE に出ていなかった。前の 3 回の比較では、比べる列からバージョンの列を外していたので気づかなかった（`JpaMappingVariantsTest`）
  - サンプル、RuoYi-Vue-Plus、spring-data-examples、芋道を a310085 と比べた。芋道と RuoYi-Vue-Plus では、論理削除に自動で値を入れる列が付くなど、上の直しによる差だけだった
  - 直さないもの:
    - `IdType.AUTO` の主キーを INSERT の列に入れること。値を渡せば列に入るので、入れたままにする
    - Wrapper に書いた条件の列。前から注意に出している
    - `insertOrUpdate` は、この比較では行のある場合の SELECT しか実行されず、INSERT と UPDATE を確かめていない

## 2026-12-22 MyBatis-Plus の Wrapper の列と、残りの比較（6a1a0b9 のあと）

- 観点: 前の節で残した、Wrapper の条件の列、`insertOrUpdate`、Spring Data R2DBC
- 範囲: 画面と、mybatis-plus-join の `selectJoinList` などの文は対象外
  - `WrapperColumns`: Wrapper の書き方 27 とおりを MyBatis-Plus 3.5.12 で実行し、SQL の列と比べた。芋道と RuoYi-Vue-Plus で、読み切れない呼び出しを調べた
  - `insertOrUpdate` を、行の無い場合とある場合で実行した。Spring Data R2DBC 3.4.1 のメソッド 17 とおりを比べた
  - `SqlAnalyzer`: 列の名前になりうる語 約 230 を、SELECT、WHERE、UPDATE、INSERT に書いて解析した
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 見つけたもの 3 件。すべて直した
  - Wrapper の条件、並べ替え、更新の列が、注意に出るだけで検索と表に入っていなかった。呼び出し元の Wrapper から読んで入れる（`WrapperColumns`、`MapperScanner`、`MybatisPlusWrapperTest`）。芋道では 2,023 の文に列が入り、読み切れない呼び出しは 58 か所だった。比べた 27 とおりで、注意なしに欠けた列は無かった
  - `uuid` や `number` という名前の列を SELECT や WHERE に書いた文が構文解析に失敗し、列がすべて落ちていた。解析のライブラリが型の名前として読むため。XML の文も同じだった（`SqlAnalyzer`、`SqlAnalyzerTest`）
  - 前の節で足した `@Version` の条件が、R2DBC の `delete` にも付いていた（`SpringDataMethods`）。`insertOrUpdate` と、R2DBC のほかのメソッドに漏れは無かった
  - 芋道の読み込みの時間は 95 秒前後のままだった
  - 直さないもの:
    - 引数で受け取った Wrapper を、呼んだ側までたどること。場所を注意に出す
    - `update(null, wrapper)` でも、エンティティのすべての列を更新する列の候補に残すこと。エンティティを渡す呼び出しと同じ文にまとめているため
    - `select`、`check`、`foreign` のような SQL の予約語を、引用符なしで列の名前に書いた文

## 2026-12-22 Wrapper の条件の画面での確認（ae99304 のあと）

- 観点: 前の節で足した Wrapper の条件を、画面で読めるか。読めていないのに注意が出ない呼び出しが無いか
- 範囲: RuoYi-Vue-Plus を読み込んで、Edge で文の詳細を見た。芋道と RuoYi-Vue-Plus の、読み切れないとした呼び出しをすべて読んだ
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 4 件。すべて直した
  - Wrapper の SQL を「注意」の 1 文に並べていて、列の多い文では読めなかった。詳細に「Wrapper の条件」の欄を作り、呼び出し元ごとに並べた。CLI でも表示する（`app.js`、`WebServer`、`Cli`、`WrapperUse`）
  - `postMapper.lambda().eq(...).voList()` のような自前の Wrapper の呼び出しと、型の分からない変数を渡す呼び出しを、読めていないのに注意に出していなかった。前の節の「注意なしに欠けた列は無かった」は、この 2 つの書き方を含んでいなかった。前者は読み、後者は注意に出す（`WrapperColumns`、`MybatisPlusWrapperTest`）。RuoYi-Vue-Plus で列を読めた文は、18 から 65 に増えた
  - 条件を、書いた順と逆に並べていた（`WrapperColumns`）
  - 呼び出しの木で見つけた呼び出し元の Wrapper を読んでいないことを、画面で知らせていなかった。数を表示する（`app.js`）
  - 直さないもの: 自前の `selectPage(pageReqVO, ids)` のように、`BaseMapper` と同じ名前で引数の違うメソッドの呼び出しにも「読み切れない」と出すことがある。漏れを見落とすより、余分に出すほうにした

## 2026-12-22 引数で受け取った Wrapper（d5597a1 のあと）

- 観点: 前の節で残した、引数で受け取った Wrapper の条件を読めるか
- 範囲: `WrapperColumns`。芋道と RuoYi-Vue-Plus の、読み切れないとした呼び出し。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 見つけたもの 2 件。どちらも直した（`WrapperColumns`、`MybatisPlusWrapperTest`）
  - `selectPagePostList(page, wrapper)` のように Wrapper を引数で受け取るメソッドの条件を読んでいなかった。そのメソッドを呼んでいる所を探して読む
  - `LambdaQueryBuilder` のような、型の名前に Wrapper の付かない変数を読んでいなかった
  - RuoYi-Vue-Plus の読み切れない呼び出しは 12 か所から 1 か所になった。残りは、どこからも呼ばれていないメソッド。芋道は 80 か所のままで、多くは SQL の断片を自前の関数で組み立てる `apply` と、ほかのクラスの static メソッドに Wrapper を渡すもの
  - 芋道の読み込みの時間は 95 秒前後のままだった
  - 直さないもの: 引数を 4 つ以上さかのぼる Wrapper と、メソッドの参照（`this::run`）で渡した Wrapper

## 2026-12-22 static のメソッドで足す Wrapper の条件（603ff40 のあと）

- 観点: 前の節で芋道に残った、読み切れない呼び出しの列を減らせるか
- 範囲: `WrapperColumns`。芋道と RuoYi-Vue-Plus。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 見つけたもの 2 件。どちらも直した（`WrapperColumns`、`MybatisPlusWrapperTest`）
  - `CrmPermissionUtils.appendPermissionCondition(query, ...)` のように、ほかのクラスの static のメソッドで足す条件を読んでいなかった
  - `apply(MyBatisUtils.findInSet("group_ids"), id)` のように列の名前を渡して SQL を作る関数で、その列が入っていなかった。作る SQL は分からないので、読み切れないという注意は残す
  - 芋道では 17 の文に列が増え、減った列は無かった。読み切れない呼び出しは 80 か所のままで、うち 8 か所はテストのソース
  - 直さないもの: mybatis-plus-join の `innerJoin` などで結合するテーブルと、`selectJoinList` などの文。前から警告か注意に出している

## 2026-12-22 検索から漏れたことに気づけるかの確認（603ff40 のあと）

- 観点: 読み切れない文が検索の条件から外れたときに、画面を見た人が気づけるか
- 範囲: SQL の一覧、CRUD 表、列の使われ方の表、影響範囲の注記と CLI。小さなプロジェクトを Edge で操作し、芋道で件数と時間を調べた
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 2 件。どちらも直した
  - 読み切れない列があるという注意は、その文の詳細にしか出ていなかった。`where:usr.mail` で検索すると、Wrapper や Map の条件、構文解析できない SQL、値の決まらない `${...}` のために一致しなかった文が 4 件あっても、結果は 0 件で、注記も出なかった。件数と文の名前を出す（`Unread`、`Gaps`、`SearchQuery`、`WebServer`、`Cli`、`app.js`、`UnreadTest`）
  - 前回のフォルダを読み込んでいる間に、ほかのフォルダを指定して開くと（`?load=`）、指定したフォルダを知らせずに捨てていた。続けて読み込む（`app.js`）
  - 芋道で `where:system_users.mobile` を検索すると 2 件、検索ごとの時間は約 0.1 秒だった。テーブルを付けない `order:create_time` では 85 件になるので、テーブルを付けた検索のほうが役に立つ
  - mybatis-plus-join の `selectJoinList` などの文は作らず、警告と注記のままにする。どのテーブルの検索でも注記が出ることを確かめた
  - 直さないもの: 列やテーブルの条件を使わない、語だけの検索では数えないこと。語の検索は、読めた SQL の文字だけを探す

## 2026-12-22 影響範囲を実際の呼び出しと比べる（17821d4 のあと）

- 観点: 影響範囲の経路が、実際に動かしたときの呼び出しと合うか
- 範囲: `CallGraph` と `Impact`。89 種類の書き方を組み合わせた Spring のアプリを生成して Spring 6.2 で起動し、API を 1 つずつ呼んで、動いた文を影響範囲の入口と比べた。書き方の 2 つの組み合わせ 7,921 とおりと、4 つまでの組み合わせ 2,500 とおり。`@Async`、リフレクション、動的プロキシは対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: たどれない書き方 35 種類。33 種類をたどれるようにし、AOP の 2 種類は入口として表示する。直したあとは、AOP のほかに漏れは無く、実際には呼ばれない API が出ることも無かった
  - Map などのフィールドに入れたラムダやメソッド参照を、あとで呼ぶ書き方。登録したコンストラクターで経路が終わっていた。登録を受け取るクラス、enum の定数の引数、レコードの成分も読む（`Callbacks`、`CallGraph`、`CallbackCallsTest`）
  - `Comparator` などのライブラリの型を実装したクラスを `new` で渡す書き方と、`Function` などの Bean をフィールドで受け取る書き方
  - `Kind.valueOf(name).run()` と `Arrays.stream(Kind.values())` の、定数ごとの本体のメソッド（`Declarations`、`CallGraph`）
  - try-with-resources の `close()`、拡張 for 文の `iterator()`、文字列につないだ値の `toString()`
  - `@Around` などのアドバイスを「呼び出し元が見つからないメソッド」に入れていた。「AOP」の入口にし、対象を絞る式を表示する（`CallGraph`、`app.js`）
  - 1 つの文からたどるメソッドの上限が 3,000 個で、芋道では 195 の文が打ち切りになっていた。20,000 個にすると、文と入口（テストを除く）の組が 78,763 増え、減ったものは無かった。いちばん時間のかかる文で 0.12 秒が 0.34 秒になった。木を作る時間は 35 秒から 39 秒になった
  - 直さないもの: アドバイスの対象のメソッドを呼ぶ API までたどること。フィルターと同じく、ほとんどの API が並ぶことになる。同じフィールドに入れた関数のうちどれが動くかは区別せず、「実装 2 個」の印を付ける

## 2026-12-22 外部のレビュー（Issue #10）への対応

- 観点: 9 コミット分のレビューの指摘が今のファイルに当てはまるか
- 範囲: Issue #10 の 13 項目。JPA の指摘は、同じ書き方のエンティティを Hibernate 6.6 で動かし、実行した SQL と比べてから決めた。指摘に無い所は見ていない。画面は、足した注記だけを Edge で確かめた
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 次のものを直した
  - 外部キーの名前: `referencedColumnName` だけを書いたもの、複合の一部だけに名前を書いたもの、片方向の `@OneToMany` の `@JoinColumn`、複合の `@PrimaryKeyJoinColumns`（`JpaEntities`、`JpaCollectionRulesTest`）
  - コレクションに書いた `@SoftDelete` と、`IS EMPTY` などで関連先に付く `@SQLRestriction`（`JpaEntities`、`Jpql`、`SpringDataMethods`）
  - すぐに読むコレクションと、埋め込みのクラスや関連先の先のすぐに読む関連を、注意に出す
  - `TABLE_PER_CLASS`: abstract の親のテーブルを付けない。`save` に子のテーブルを入れる。INSERT の相手と同じ親を読むとき、子のテーブルも読む
  - UPDATE と DELETE で関連をたどる式を副問い合わせにする。`SELECT new Dto(a.main)` で関連先を読む。メソッドの名前から作るクエリは、関連先に条件があれば結合する
  - Wrapper: 比べる値の文字列、同じ行の別の文、実行したあとに足した条件、入れ直す前の条件を列にしない。2 つ目の Wrapper の引数の条件を読む。受け手の型が分からない呼び出しは読み切れないとする。`first` に書いた SQL を知らせる（`WrapperColumns`、`MybatisPlusWrapperTest`）。芋道では、増えた列も減った列も無かった。文を実行したあとで Wrapper を使っているだけの呼び出しを読み切れないとしなくなり、392 の文から注意が無くなった
  - 除く条件で検索したとき、読み切れないために残っているかもしれない文を数える。列を読み切れている `product_${id}` の文を、無い列の検索で数えない（`Unread`、`SearchQuery`、`Gaps`、`app.js`、`UnreadTest`）
  - 埋め込みのクラスの `updatable = false`、`Status.OPEN` の形の定数、PostgreSQL の `#-`、同じファイルのジェネリックなクラスの戻り値
- 直さないもの
  - `update Versioned v set ...`: Hibernate も `VERSIONED` と読み、`Could not resolve root entity 'v'` で失敗する
  - `@OneToOne` に書いた `@PrimaryKeyJoinColumn(name = ...)`: Hibernate は名前を使わず、主キーの列で結ぶ
  - JPQL の `u.dep.id`: Hibernate も、関連先に条件があっても結合しない
  - SELECT の CASE の中に書いたエンティティ: Hibernate 6.6 では例外になる
  - 呼び出しの木で見つけた呼び出し元の Wrapper を、一覧の注記に数えること。検索のときに木がまだ無いことがある。数は詳細に表示している
  - `select Savings from Savings` と `join s.emb e on ...` の表示の SQL: テーブルと列は合っているので、見た目だけの違いとして残した

## 2026-12-22 セルフレビューと外部のレビュー（Issue #11）への対応（715ba01 のあと）

- 観点: 直前の 2 つのコミットで、動かない処理まで経路や列に入れていないか。漏れが残っていないか
- 範囲: `69423b8` と `715ba01` の差分と、Issue #11 の 12 項目。小さなプロジェクトを作って境界の書き方を試した。JPA の 3 項目は Hibernate 6.6 で動かして確かめた。画面は動かしていない（`app.js` は構文だけを確かめた）
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 次のものを直した
  - 影響範囲で、動かない処理まで経路に入れていたもの: 関数を入れたフィールドを返すだけのメソッドと `toString()` や `keySet()` を呼ぶだけの所、自前の `error(price)` に渡した値の `toString()`、作っただけで使わない `new Cmp()`、`forEach` を上書きしたクラスの `iterator()`（`CallGraph`、`Callbacks`、`CallbackCallsTest`）
  - 影響範囲の漏れ: `Supplier<T> s = memo(() -> ...)` のように、関数を包んで返すメソッドを通してフィールドに入れた関数
  - Wrapper: `eq(ready(), "mail", 1)` の `ready()` が返す `true` を列の名前にして、`mail` を落としていた。`new Unrelated().g(wrapper)` を、同じ名前のほかのメソッドの呼び出しとしていた。注意の文を「読み切れなかった列は入っていません」に変えた（`WrapperColumns`、`MapperScanner`）
  - `TABLE_PER_CLASS` の親と子の間にある abstract のクラスに、無いテーブルを付けていた。すぐに読む関連の注意で、同じエンティティへの 2 つ目の関連の先を出していなかった（`JpaEntities`、`Jpql`）
  - 除く条件の知らせを CLI に出していなかった。知らせを出さない設定にすると、列の使われ方の表の「読み切れない列があります」まで消えていた（`Cli`、`app.js`）
- 直さないもの
  - `@OneToMany` に書いた `@SoftDelete`: Hibernate は `@SoftDelete cannot be applied to @OneToMany` で起動しない
  - 複合の主キーの相手に列を 1 つだけ書いた `@JoinColumn`: Hibernate は `maps to 1 columns but 2 columns are required` で起動しない
  - abstract の親への `insert into Animal ... values`: Hibernate は無いテーブルに INSERT して失敗する
  - `new` で作ってほかのメソッドに渡したクラスのメソッドが、渡した先で実際に呼ばれるか。渡した先はフォルダの外のことが多く、調べられない

## 2026-12-22 ${...} の値を実際の SQL と比べる（18f3539 のあと）

- 観点: `${...}` の値を「決まる」としたとき、実際に入る値が抜けていないか。`18f3539` の外部の確認で残った 2 件
- 範囲: `VariableTracer` と、アノテーションの SQL の定数（`ExprEvaluator`）。代入、分岐、ループ、例外、ラムダ、Map と Entity の書き換えを無作為に組み合わせた Java を生成し、MyBatis 3.5.20 で 300 回ずつ動かして入った値と比べた。mapper を呼ぶメソッドの中で決まる値だけを比べ、呼び出し元をさかのぼって読む値と、Provider の SQL は対象外。知らせを出さない設定の画面は Edge で確かめた
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 直す前は、決まるとした約 13,300 か所のうち 65 か所で、実際の値が抜けていた。原因ごとに直し、最後に生成した 6,000 メソッドでは、決まるとした 13,356 か所のどれにも抜けは無かった
  - Map や Entity をほかの変数、フィールド、配列にも入れて、そこから値を変える書き方。`keySet()` や `entrySet()` を通して Map を変える書き方。値が決まらないとする（`VariableTracer`、`ChangedValuesTest`）
  - ラムダ式の中の書き換えと、ラムダ式の中の mapper の呼び出し。書いた順で値を絞っていたので、いつ動いてもよいように候補に含める
  - `reset()` のような setter でないメソッドと、つないで書いた setter（`c.other("k").setX("b")`）
  - `"a" + null` を `a` と読んでいた。`(char) 98` や、`double` の変数に入れた `3` も違う形で読んでいた
  - アノテーションの SQL で、`10L` を `10L`、`0x10` を `0x10`、`(1 + 2)` を `12` と読んでいた。リテラルの読み方を 1 か所にまとめた（`Numbers`）
  - 4 つの実際のプロジェクトでは、決まる値の数は変わらなかった
  - 外部の確認の残り: ライブラリのログのクラスを継承して `error("{}", p)` と呼ぶと、`p` の `toString()` を経路に入れていなかった（`18f3539` で入れた漏れ）。作ったクラスの `toString()` を呼ぶだけで、ライブラリに渡したものとしていた（`CallGraph`、`Callbacks`、`CallbackCallsTest`）
  - CLI の除く条件の知らせにテストを足した（`CliTest`）
  - 直さないもの: アノテーションの SQL の、`N * 2` のような計算、`(int) 定数`、`double` の定数に書いた `3`、桁あふれ。計算は `${N * 2}` のまま表示する。残りは違う数を表示するが、テーブルと列の名前に使うことはまず無い

## 2026-12-22 さかのぼって読む ${...} の値と、Provider の SQL を実際の値と比べる（前の節のあと）

- 観点: 呼び出し元をさかのぼって読んだ値と、Provider のソースから推定した SQL に、実際のものが抜けていないか
- 範囲: `VariableTracer`、`GraphJson` のさかのぼる処理、`ExprEvaluator`。引数をいくつものメソッドに渡す Java と、分かれ道のある Provider を生成し、MyBatis 3.5.20 で動かした値と SQL を比べた。Provider は、テーブルと列の名前がすべて入るかだけを比べた。画面は「${...} の値」の欄だけを Edge で確かめた。Provider の引数の Map と Entity の値は対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: どちらも直し、最後の生成では抜けは無かった
  - さかのぼって読む値: 直す前は、決まるとした 414 か所のうち 58 か所で抜けていた。直したあとは 8,610 か所で 0 だった。`if (sort == null) { sort = "id"; }` のように引数を入れ直す値と、再帰で渡す値を読んでいなかった。条件演算子の一方が引数のときも、もう一方の値を出してさかのぼる（`VariableTracer`、`CallGraph`、`GraphJson`、`app.js`、`TracedValuesTest`）
  - Provider の SQL: 直す前は、480 のメソッドのうち 333 で、テーブルか列が欠けていた。128 では、そのことを注意にも出していなかった。`return` が 2 つ以上あるメソッド、`if` の中の入れ直し、入れ子の `if`、switch の 2 つ目からの値、StringBuilder を渡したメソッドを、側ごとに読む。直したあとは、最後の 1,600 のメソッドで 0 だった（`ExprEvaluator`、`ProviderBranchesTest`）
  - 分かれ道が 64 通りを超える Provider では、通っていない側があることを注意に出す
  - 4 つの実際のプロジェクトでは、Provider をほとんど使っていないので、文の内容は変わらなかった。芋道の読み込みは 100 秒前後で、前と同じだった
  - 直さないもの: `String.valueOf(引数)` に呼び出し元が `null` を渡すと文字の `null` が入ること。テーブルや列の名前にはならない

## 2026-12-23 外部のレビューへの対応（73143b7、ea475aa、6434d10 のあと）

- 観点: 外部のレビューで残った指摘のうち、`${...}` の値と Provider の SQL の 6 件。同じ原因の漏れがほかに無いか
- 範囲: `ExprEvaluator`、`VariableTracer`、`GraphJson` のさかのぼる処理。オーバーロード、`setLength`、渡した先での入れ直しを足した Provider を生成し、MyBatis 3.5.20 で動かした SQL と、テーブルと列の名前が欠けていないかを比べた。一覧と詳細の画面についての 3 件は対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 6 件とも再現し、直した。直す前は 1,600 の Provider のメソッドのうち 409 で、テーブルか列が欠けていた（うち 23 は注意も無かった）。直したあとは、同じ 1,600 を含む 9,440 のメソッドで 0 だった
  - StringBuilder を渡すメソッドと、文字列を返すメソッドのオーバーロードを、引数の数だけで選んでいた。渡した値の型で選び、決まらなければどれも読む（`ExprEvaluator`、`ProviderBranchesTest`）
  - `setLength(0)`、`delete(0, sb.length())`、`clear()` で空にする書き方と、`setLength(sb.length() - 2)` で末尾を削る書き方を読んでいなかった。渡した先で引数に別の StringBuilder を入れたあとの `append` を、呼び出し元に足していた
  - 上の修正の途中で見つけたもの: 結果に残らない文字列を読むために、分かれ道の側を使っていた。そのため、残るほうの文字列を読まずに終わることがあった
  - 64 通りで打ち切ったときに、注意に「すべてのテーブルと列を解析に含めています」と書いていた。`if` を 70 段重ねた Provider の読み込みは、16 秒から 2 秒になった
  - 引数に入れ直す値を探すときに、同じ名前の、無名クラスのフィールドと内側の変数への代入を拾っていた（`Declarations.refersTo`、`VariableTracer`、`TracedValuesTest`）
  - 自分自身だけが呼ぶメソッドで、再帰で渡す値を候補に入れていなかった（`GraphJson`、`app.js`）
  - 4 つの実際のプロジェクトでは、文の内容と `${...}` の値は変わらなかった
- 残っているもの: 一覧と詳細の画面の 3 件（詳細図のテーブルの数が札の数と違うことがある、検索のエラーのときに種類と書き方のボタンの件数が空になる、展開した呼び出し元の一覧が畳まれる）

## 2026-12-23 String.format の書式と、読み込みの時間（90c7bd2 のあと）

- 観点: 書式に入れたテーブルと列が抜けていないか。大きなプロジェクトの読み込みで、何に時間がかかっているか
- 範囲: `String.format` と `formatted` を読む 3 か所（`ExprEvaluator`、`VariableTracer`、`CallerFinder`）。書式の読み方は、同じ書式を Java で実行した結果と比べた。時間は芋道（Java 10,477 ファイル）の読み込みを Java Flight Recorder で調べた。画面は変えていないので対象外
- モデル: Claude（エフォート: 不明）
- 結果: 漏れ 3 件と、時間のかかる処理 2 つを直した
  - `%1$s` のような番号の付いた指定を読んでいなかった。Provider の SQL ではテーブルが抜け、`table:` の検索で外れたことも知らせていなかった。書式の読み方を `Formats` にまとめ、幅の指定（`%-5s`、`%05d`）も読む（`FormatsTest`、`FormatSqlTest`）
  - はじめの引数に `Locale` を書いた `String.format` で、SQL の全体を値の決まらないものにしていた
  - `${...}` の値では `formatted` と、値の候補が 2 つ以上ある引数を読んでいなかった
  - 型を探すたびに、ファイルの構文木の全体をたどっていた。型の名前の一覧を、解析したときに 1 度だけ作る（`JavaSources.typeIn`）
  - JavaParser が構文木を作ったあとに行う書き方の検査に、読み込みの約 3 割の時間を使っていた。省く（`WithoutValidation`）。1,945 ファイルで、構文木は検査をしたときと同じだった
  - 芋道の読み込みは約 95 秒から約 50 秒になった。表示する文、列、注意は直す前とすべて同じだった
  - 直さないもの: `%x`、`%c`、`%f` など、`%s` と `%d` のほかの変換。値が決まらないという注意に出す

## 2026-12-23 画面の残りの 3 件への対応（4634a4b のあと）

- 観点: 外部のレビュー（Issue #12）で残った、一覧と詳細の画面の 3 件。詳細の図を表示し直す所がほかに無いか
- 範囲: `app.js`。jsdom で画面を動かし、直す前に 3 件とも起きることと、直したあとに起きないことを確かめた。呼び出し元が遅れて届くところは、サーバーの応答を差し替えて作った。ブラウザーでの見た目は確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 3 件とも直した。同じ原因のもの 1 件も直した
  - 詳細の図の「テーブル」の数: テーブルの数のまま残し、テーブルが決まらない列などの札があれば「ほか 1」のように添える。札の数に合わせると、文が使うテーブルを実際より多く見せることになるため
  - 検索のエラーのときの、種類と書き方のボタンの件数: 「–」を表示する。前の結果の件数や 0 を出すと、一致した数と取り違えるため
  - 「＋N」で展開した呼び出し元が、残りの呼び出し元が届くと畳まれていた。展開したままにし、選んでいた呼び出し元も選び直す
  - 同じ文を選んだまま検索語を変えたときも、呼び出し元、テーブル、列の展開と、開いた注意、閉じた欄が元に戻っていた。そのままにする

## 2026-12-23 リストと配列の要素で組み立てる SQL（15b9d30 のあと）

- 観点: 値が決まらないことを注意に出さずに、テーブルか列を落としている書き方が無いか
- 範囲: `ExprEvaluator`（アノテーション、Provider、JDBC、JPA に渡す文字列）。50 種類ほどの Provider を書いて読み、リストと配列の 16 種類は、コンパイルして動かした SQL とテーブルと列の名前を比べた。`${...}` の値（`VariableTracer`）と画面は対象外
- モデル: Claude（エフォート: 不明）
- 結果: 注意の出ない漏れ 3 件を直し、読める書き方を増やした（`ListElementsTest`）
  - 拡張 for 文の変数を空文字列にしていた。`for (String t : List.of("u1", "u2"))` で足すテーブルが抜け、注意も出ていなかった。要素が決まれば分かれ道と同じく要素ごとに SQL を作り、決まらなければ値の決まらないものにする
  - `list.addAll(...)`、`Collections.addAll(...)`、`array[0] = ...`、`list = List.of(...)` で入れた要素を落としていた
  - `List<String> l = names();` のように、メソッドから受け取ったリストとほかのメソッドで足した要素を、無いものとしていた。値が決まらないと注意に出す
  - `Stream.of(...)`、`Arrays.stream(...)`、`map(c -> "a." + c)` と、フィールドに入れた配列を `Collectors.joining` でつなぐ書き方を読む
  - 芋道の 4 モジュールとサンプルでは、表示する文と注意は変わらなかった
  - 直さないもの: 入れ子の for 文の要素を 1 つの名前につなぐ書き方（`p + q`）の、すべての組み合わせ。条件演算子を 2 つつなぐ書き方と同じで、どの要素も 1 回は通すが、組み合わせは作らない

## 2026-12-23 繰り返しの変数を渡す ${...} の値（50a4519 のあと）

- 観点: よくある書き方で、`${...}` に入る値を読めていないものが無いか
- 範囲: `VariableTracer`。値の渡し方を 22 種類書いて、値が決まるかを見た。どれも値が決まらないことは表示していて、注意の出ない漏れは無かった
- モデル: Claude（エフォート: 不明）
- 結果: 読める書き方を 1 種類増やした（`LoopVariableValuesTest`）
  - `for (String t : List.of("a", "b")) { mapper.clear(t); }` のように、並べて書いたリストや配列、それを入れた変数と `final` のフィールドの要素を渡す書き方と、`LIST.forEach(t -> mapper.clear(t))` を読む。渡したテーブルが検索と CRUD 表に入る。要素をあとから変えるかもしれないものは、値を決めない（`Elements`）
  - 前の節で足した、フィールドのリストと配列の読み取りも同じ判定にした。`static` ブロックなどで要素を変えている配列を、宣言の値だけで読んでいた
  - 直さないもの: `LIST.get(0)`、`ARRAY[1]`、`Map.of(...).get("k")`、`"a_b".replace(...)`、メソッド参照（`LIST.forEach(mapper::clear)`）。値が決まらないと表示する

## 2026-12-23 SQL を書かない JPA と JDBC の呼び出し（201f0da のあと）

- 観点: 文にも警告にも出ない、JPA と JDBC の書き方が無いか
- 範囲: `JpaQueryReader`、`JdbcQueryReader`。書き方を 50 種類ほど書いて読み、Broadleaf Commerce、ThingsBoard、shopizer、spring-framework-petclinic でも、直す前と文と警告を比べた。画面は変えていないので対象外
- モデル: Claude（エフォート: 不明）
- 結果: 何も出ない漏れ 5 件を直した（`EntityOperationsTest`、`SimpleJdbcTest`、`NativeQueryAnnotationTest`）
  - `EntityManager` の `find`、`persist`、`merge`、`remove` などと、Hibernate の `Session` の `get`、`save` などを読んでいなかった。渡したエンティティのテーブルと列から文を作る（`EntityOperations`）。エンティティが決まらない所は警告に出す。Broadleaf Commerce では、文が 148 件から 342 件になり、決まらない所が 21 か所残った
  - Spring Data JPA 3.4 からの `@NativeQuery` を読んでいなかった
  - `new SimpleJdbcInsert(ds).withTableName("users").execute(...)` のように、変数に入れずに続けて書いたものを読んでいなかった。変数に 2 つの `SimpleJdbcInsert` を入れ直すと、あとのテーブルが抜けていた。名前の集め方を `SimpleJdbc` に分けた
  - `sqls.forEach(jdbcTemplate::execute)` のように、メソッド参照に渡る SQL があることを知らせていなかった。警告に出す
  - 名前付きクエリの名前が見つからないなど、クエリの分からないリポジトリのメソッドを知らせていなかった。警告に出す。上の 4 つのプロジェクトでは 0 個だった
  - 直さないもの: 取り出したエンティティの値を変えるだけで実行される UPDATE。どの変更が書き込まれるかはトランザクションの範囲で決まるので、README に書くだけにする。共通の DAO の型引数の `T` は継承したクラスごとに読み分けずに警告に出す

## 2026-12-23 JdbcTemplate と JPA のほかのライブラリ（96bd5cb のあと）

- 観点: SQL を実行するライブラリのうち、文にも警告にも出ないものが無いか
- 範囲: `JdbcQueryReader`、`JpaQueryReader`。Spring、Spring Batch、Hibernate、Commons DbUtils、jOOQ、Jdbi の書き方を 1 つのクラスに並べて読んだ。画面は変えていないので対象外
- モデル: Claude（エフォート: 不明）
- 結果: どれも何も出ていなかった。4 種類を読めるようにし、残りは警告に出す（`SqlLibrariesTest`）
  - Spring の `SqlUpdate` と `MappingSqlQuery` など、Spring Batch の `JdbcCursorItemReader` と `JdbcBatchItemWriter`、Commons DbUtils の `QueryRunner` に渡した文字列を読む（`SqlReceivers`）。Spring の `HibernateTemplate` の HQL と、`save` などに渡したエンティティも読む
  - jOOQ、Doma、S2JDBC、Jdbi、Querydsl など、SQL を読まないライブラリを使っているファイルがあることを、import から見分けて警告に出す（`UnreadLibrary`）。これまでは jOOQ を読まないことを README に書いていただけだった
  - `createNativeQuery("{call p()}")` を、値の分からない文字列として数えていた
  - Broadleaf Commerce、ThingsBoard、芋道の 4 モジュールでは、文は変わらなかった
  - 直さないもの: ライブラリの一覧に無いライブラリ。使っていることに気づけないので、見つけたら一覧に足す

## 2026-12-23 読み込みの速さの続き（92b1d94 のあと）

- 観点: 大きなプロジェクトの読み込みで、省ける処理が残っていないか。mapper の呼び出し元と SQL のテーブルに、読めない書き方が無いか
- 範囲: 芋道（Java 10,477 ファイル）の読み込みを Java Flight Recorder で調べた。呼び出し元は 24 種類、SQL は 54 種類を書いて読んだ。画面は変えていないので対象外
- モデル: Claude（エフォート: 不明）
- 結果: 省ける処理を 2 つ省いた。芋道の読み込みは直す前のものと同時に動かして約 74 秒から約 69 秒になった。表示する文、列、注意は同じだった
  - フィールドと変数の型を調べるたびに、その変数への代入をクラスの全体から探していた。結果を使う、初期値が `new` のときだけ探す（`Declarations`）
  - 型を探すときに、同じパッケージのファイルをすべて構文解析していた。その名前の型を宣言していそうなファイルだけにする（`JavaSources.mayDeclare`、`MayDeclareTest`）
  - 呼び出し元の 24 種類はすべて見つかった。SQL の 54 種類で抜けたのは、`CALL p1((SELECT x FROM t1))` の引数に書いた副問い合わせのテーブルだけだった
  - 直さないもの: 上の `CALL` の引数の副問い合わせ。使うテーブルが分からないことは、文の注意に出している

## 2026-12-23 JPA、JDBC、Provider の漏れのレビューと、Issue #12 の残りへの対応（5219bd3 のあと）

- 観点: 外部のレビューで見つかった 7 件と、Issue #12 に残っていた 2 件が今のコードにも当てはまるか。同じ原因の漏れがほかの書き方に無いか
- 範囲: `EntityOperations`、`JpaQueryReader`、`JdbcQueryReader`、`SqlReceivers`、`SimpleJdbc`、`UnreadLibrary`、`Elements`、`ExprEvaluator`、`VariableTracer`。Provider とリストの操作は、乱数で作った Java を本物の MyBatis で動かした SQL と比べた。samples、ruoyi-vue-plus、芋道など 4 つの MyBatis のプロジェクトと、Broadleaf Commerce、shopizer、OpenMRS では、直す前と結果を比べた。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 9 件とも当てはまったので直した（`InheritedFieldsTest`、`SimpleJdbcTest`、`SqlLibrariesTest`、`ListElementsTest`、`TracedValuesTest`、`ExprBudgetTest`）
  - 親クラスのフィールドの `EntityManager`、`JdbcTemplate`、`QueryRunner` で実行する SQL が、文にも警告にも出なかった。使う側のファイルにライブラリの名前が無く、読むファイルに選ばれていなかった。テストを書く途中で、`JpaUtil.em().persist(user)` のようにほかのクラスのメソッドから受け取る形と、`JdbcTemplate` を継承したクラスをほかのファイルで使う形も同じ理由で漏れると分かり、一緒に直した（`Inheritors`）
  - `import` の後ろがタブだと、読まないライブラリの警告が出なかった
  - `em.persist(b ? user : role)` のように渡す値が分かれるとき、片方のエンティティしか読んでいなかった
  - `SimpleJdbcInsert` で、同じ名前のローカル変数とフィールドの設定が混ざり、条件演算子で分かれる設定が抜けていた
  - リストの別名での追加、`replaceAll` や `Arrays.fill` での置き換え、ほかのメソッドやクラスでの変更を知らせずに、変える前の要素だけを読んでいた。リストを操作する Provider 1,200 件で、注意の出ない漏れは 676 件から 0 件になった。このうち 475 件は、`${変数名}` を足して値が決まらないと注意に出すもの。リストを操作しない Provider 4,800 件では漏れは無い
  - メソッドが自分自身を呼んで渡す `${...}` の値が、`col:` などの検索に入らなかった
  - 入れ子の `if` を 70 段並べた Provider の読み込みに、書き方によって 10 秒ほどかかった。JavaParser の `isAncestorOf` は中の構文木をすべて調べるので、親をたどる `Declarations.contains` に替え、分かれ道の側ごとに同じ計算をしないようにした。試した 20 通りの書き方では、いちばん遅いもので約 2 秒になった。レビューにある 17.6 秒の書き方そのものは手元に無く、確かめていない
  - 比べた 7 つのプロジェクトでは、Broadleaf Commerce の注意の言い回しのほかは変わらなかった。読み込みの時間は、芋道（約 91 秒）では変わらず、JPA を使う Broadleaf Commerce と OpenMRS では、調べるファイルが増えるので 2 秒ほど延びた（14.7 秒から 16.9 秒、9.1 秒から 11.6 秒）
  - 直さないもの: ほかのオブジェクトのフィールドの `SimpleJdbcInsert`（`other.insert.execute(...)`）。テーブルの名前が分からない呼び出しとして警告に出す

## 2026-12-23 ほかのクラスから受け取る形の検証への対応（01c632e のあと）

- 観点: 外部の検証で見つかった、何も出ない書き方 3 つと、継承の子のテーブルが検索に入らないことが、今のコードにも当てはまるか。同じ原因の漏れがほかの書き方に無いか
- 範囲: `Declarations`、`EntityOperations`、`JdbcQueryReader`、`SqlReceivers`、`SpringDataMethods`。`EntityManager` と `JdbcTemplate` の受け取り方を 40 種類ほど書いて読んだ。Broadleaf Commerce、OpenMRS、shopizer、samples、ruoyi-vue-plus、芋道などの 7 つのプロジェクトで、直す前と結果を比べた。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 4 件とも当てはまったので直した（`InheritedFieldsTest`、`SqlLibrariesTest`、`JpaJoinedInheritanceTest`）
  - `ctx.getBean(EntityManager.class).persist(user)` のように、型を渡して受け取った値をすぐに使う形が、何も出なかった。変数に入れてから使う形だけを読んでいた。`getBeanProvider(...).getObject()` と `ctx.<EntityManager>getBean("em")` も読む
  - リスト、配列、Map から取り出した `JdbcTemplate` をすぐに使う形（`templates.get(key).update(...)`）が、何も出なかった
  - Spring の `StoredProcedure` と `SqlCall` を読んでいなかった。渡した名前のプロシージャを呼ぶ文にする。確かめる途中で、`SqlUpdate` なども含めて、ほかのファイルの親クラスを通して継承したクラスのコンストラクターの `super(ds, "...")` が漏れることがあると分かり、一緒に直した
  - 親のエンティティの型で `persist` や `save` をするとき、`JOINED` の子のテーブルは注意に出すだけだった。1 つのテーブルにまとめる継承では、子だけにある列が注意も無く抜けていた。どちらも子のエンティティの SQL を足す
  - 比べた 7 つのプロジェクトでは、Broadleaf Commerce の 8 件の推定した SQL か注意が変わっただけで（文のテーブルと列は同じ）、読み込みの時間もほぼ同じだった
  - 直さないもの: `SqlUpdate` や `StoredProcedure` のオブジェクトの `execute` や `update` を呼ぶ所を、呼び出し元に出すこと。出ないことを文の注意に書く

## 2026-12-23 SqlUpdate などを実行する所の呼び出し元、036d231 の検証への対応、依存ライブラリの確認（036d231 のあと）

- 観点: Spring の `SqlUpdate`、`StoredProcedure` などのオブジェクトの `update` や `execute` を呼ぶ所が、呼び出し元と影響範囲に出るか。外部の検証で残っていた 6 件が今のコードにも当てはまるか。依存ライブラリに公開済みの脆弱性が無いか
- 範囲: `SqlObjectCalls`（新規）、`SqlReceivers`、`JdbcQueryReader`、`MemberTypes`、`Declarations`、`app.js` の印の説明、`pom.xml` の依存とプラグイン。`EntityManager` と `JdbcTemplate` の受け取り方を 46 種類書いて読んだ。これまでの 7 つのプロジェクトのほかに、`org.springframework.jdbc.object` を使う CiteSeerX と smartfactory を読んだ。画面は、詳細と影響範囲の印の説明と、影響範囲の Markdown だけをブラウザで確かめた
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果:
  - `update` や `execute` を呼ぶ所を、文の呼び出し元にした（`SqlLibrariesTest`）。CiteSeerX では、Spring のオブジェクトに渡した SQL から作った文が 296 件あり、295 件に実行する所が出た。残る 1 件は、作ったオブジェクトをどこからも実行していない。読めた SQL を実行する所で、呼び出し元に出ないものは無かった
  - 外部の検証の 6 件のうち、`Map.of(...).get(...)`、自分で書いた `Provider<T>`、クラスを変数や定数で渡す `getBean`、自分で書いた同じ名前の `StoredProcedure`、中間の親クラスの `super(ds, name)` への警告の 5 件を直した（`WrappedReceiversTest`、`SqlLibrariesTest`）
  - 残る 1 件の `Optional.of(...).orElseThrow()` と `List.of(em).get(0)` は、手元で書いた形では直す前から読めた。渡す値が条件演算子で分かれる形と、`java.util.Optional.of` のようにパッケージから書く形が漏れていたので直した
  - 確かめる途中で、`new Run(ds, "proc1")` のように、SQL を引数で受け取る自分のクラスに渡した SQL を読んでいないと分かり、直した。引数の順が Spring と違うコンストラクターも読む
  - これまでの 7 つのプロジェクトでは結果が変わらず、読み込みの時間もほぼ同じだった（芋道で約 98 秒）
  - jar に含める JSqlParser 5.4 と JavaParser 3.29.0、テストの依存、Maven のプラグインに、OSV に登録された脆弱性は無かった。jar にライセンスの文書が入っていなかったので足した（`ThirdPartyTest`）
  - 直さないもの: 変数の型だけから決めた候補が 50 を超える呼び出しを、呼び出し元に出すこと。その所は警告に出す

## 2026-12-23 SqlUpdate などの呼び出し元の再検証への対応（47b3e94 のあと）

- 観点: 外部の再検証で見つかった 8 項目が今のコードにも当てはまるか。同じ原因の漏れと誤りがほかの書き方に無いか
- 範囲: `SqlObjectCalls`、`Declarations`、`MemberTypes`、`JdbcQueryReader`、`EntityOperations`、`Overloads`、呼び出し元をまとめる `MapperScanner`。指摘の要約と再現コードをもとに確かめた。samples、ruoyi-vue-plus、芋道、CiteSeerX など 9 つのプロジェクトで、直す前と結果を比べた。画面は印の説明の文を足しただけなので、ブラウザでの確認は対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 8 項目とも当てはまった。下の「直さないもの」のほかは直した（`WrappedReceiversTest`、`SqlLibrariesTest`）
  - `Optional.ofNullable(ctx.getBean(EntityManager.class)).orElseThrow()` のように、包んだ中身がクラスを渡して受け取ったものだと、何も出なかった。前の節で「直す前から読めた」としたのは、中身を変数にして試していたため
  - 別の変数、ほかのメソッド、リスト、ほかのクラスを通した `setSql` や代入で SQL が変わるオブジェクトを、印を付けずに 1 つの文に決めていた。変わりうる文をすべて候補にして印を付ける
  - `SqlUpdate::update`、パターンの変数、`<T extends SqlUpdate>`、`My.this.update()`、static import したフィールドからの呼び出しが、呼び出し元に出なかった
  - `Q.this.u.update()` を、内側のクラスの同じ名前のフィールドの文に結び付けていた。子クラスが `update` をオーバーライドしているかもしれない呼び出しには、印を付ける
  - `Run(String, DataSource)` と `Run(DataSource, String)` のように、引数の数が同じで SQL の位置が違うコンストラクターでは、片方の SQL が漏れていた
  - 自分で書いた `Map` クラスの `Map.of(...)` を、`java.util.Map` として読んでいた（618737b で入れた誤り）
  - 確かめる途中で、`class Dao extends BaseDao<JdbcTemplate>` が親クラスの `T jdbc()` をそのまま使う形と、ほかのファイルの型変数を型引数なしで使う形も漏れると分かり、一緒に直した
  - 9 つのプロジェクトでは文、注意、呼び出し元の行が変わらず、CiteSeerX の呼び出し元に印は付かなかった。読み込みの時間もほぼ同じだった（芋道で 82 秒から 94 秒の間）
  - 直さないもの: メソッドの名前を `\u0075pdate` のように Unicode エスケープで書いた呼び出し。同じメソッドの同じ行で同じ文を 2 回以上実行する所を分けて出すこと（呼び出し元は行ごとに 1 件とする）

## 2026-12-23 型引数、import、可変長の引数の検証への対応（875a12c のあと）

- 観点: 外部の検証で見つかった 5 件（高 1 件、中 2 件、低 2 件）が今のコードにも当てはまるか。同じ原因の漏れがほかの書き方に無いか
- 範囲: `Declarations`、`CallerFinder`、`SqlObjectCalls`、`JdbcQueryReader`、`JpaQueryReader` と、例外を捕まえる所の全体。samples、ruoyi-vue-plus、芋道、CiteSeerX など 9 つのプロジェクトで、直す前と結果を比べた。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 5 件とも当てはまった。下の「直さないもの」のほかは直した（`WrappedReceiversTest`、`SqlLibrariesTest`）
  - `Registry.<? extends EntityManager>bean()` があると、JavaParser の `AssertionError` で読み込み全体が止まっていた。javac はエラーにする書き方だが、JavaParser は読める。`X` の型として読む。ほかの所で同じ例外が起きても、その所だけを警告に出して読み込みを続ける
  - `import java.util.Map;` を書いたファイルでも、同じファイルのほかのクラスの中に `Map` があると、そちらの型として読んでいた。mapper の呼び出し元も漏れていた。同じパッケージの別のファイルの `Map` では、漏れは再現しなかったが、「SQL の見つからない mapper の呼び出し」の警告が誤って出ていたので直した
  - 可変長の引数の要素（`us[0].update()`）で呼ぶ `setSql`、`update`、`persist`、`prepareStatement` が、何も出なかった
  - `super(ds, (String) sql)` のようにキャストして渡すコンストラクターは、渡した SQL を読めていても警告が残っていた
  - 確かめる途中で、`new Run(ds, sql).update()` の `sql` を読めないときに、同じクラスのほかの文に印を付けずに結び付けていたと分かり、印を付けるようにした
  - 9 つのプロジェクトでは文、注意、呼び出し元の行が変わらず、読み込みの時間もほぼ同じだった（芋道で 91 秒と 93 秒）
  - 直さないもの: `Registry.<?>bean()` のように型の手がかりが無い呼び出しを読むこと（javac でコンパイルできない書き方で、警告も出ない）。コンストラクターの可変長の引数の何番目が SQL かを決めることと、引数を加工して（`s.trim()` など）渡す形の警告を消すこと

## 2026-12-23 型引数を書いた呼び出しと、型変数の要素の検証への対応（90c41b2 のあと）

- 観点: 外部の検証で見つかった漏れ 2 件が今のコードにも当てはまるか。同じ原因の漏れが、呼び出しの木とほかの書き方に無いか
- 範囲: `Declarations`、`MemberTypes`、`CallerFinder`。`CallGraph` と `${...}` の値は、結果だけを確かめた。mapper の受け取り方を 39 種類、型変数で宣言した `SqlUpdate`、`JdbcTemplate`、`EntityManager` の使い方を 25 種類書いて読んだ。samples、ruoyi-vue-plus、芋道、CiteSeerX など 9 つのプロジェクトで、直す前と結果を比べた。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 2 件とも当てはまったので直した（`WrittenTypeArgumentsTest`）
  - `Registry.<UserMapper>bean().clear("w_tbl")` の呼び出しが、呼び出し元、呼び出しの木、`${...}` の値のどれにも出なかった。`Registry` の宣言が見えると、戻り値の型が `T` と決まったものとして扱い、警告も出していなかった。型変数を書いた型に置き換え、`T` までしか分からない式は、型の決まらない式として警告に出す
  - `<T extends SqlUpdate> void run(T... ts)` の `ts[0].update()` のように、型変数の配列、可変長の引数、リストから取り出した要素で実行する文が、呼び出し元に出なかった。`JdbcTemplate` と `EntityManager` では、文も出なかった
  - 確かめる途中で、`<T extends UserMapper> T bean()` と `Box<?>` の `get()` のように、上限の型から決まる mapper も漏れると分かり、一緒に直した
  - 9 つのプロジェクトでは文、注意、呼び出し元の行、警告が変わらず、読み込みの時間もほぼ同じだった（芋道で 93 秒と 99 秒）
  - 直さないもの: `ctx.getBeanProvider(UserMapper.class).getObject()` や `Optional.of(ctx.getBean(UserMapper.class)).get()` から、変数に入れずに呼ぶ mapper。型の決まらない式として警告に出る

## 2026-12-23 SqlUpdate などの呼び出し元と型の推定のセルフレビュー（d797991 のあと）

- 観点: 47b3e94 のあとの 3 つのコミット（875a12c、90c41b2、d797991）に、警告も印も出ない漏れと、文の取り違えが無いか。同じ原因の漏れがほかの読み取りに無いか。同じ知識が重複していないか
- 範囲: 3 つのコミットで変えた `SqlObjectCalls`、`Declarations`、`MemberTypes`、`CallerFinder`、`JdbcQueryReader`、`EntityOperations`、`MapperScanner` の差分。同じ原因を探すために、SQL の文字列を読む `ExprEvaluator` も調べた。samples、ruoyi-vue-plus、芋道、CiteSeerX など 9 つのプロジェクトで、直す前と結果を比べた。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 指摘 8 件。すべて直した（`OverriddenMethodsTest`）
  - `op().update()` の `op()` を子クラスでオーバーライドしていると、子クラスの文が呼び出し元に出ず、親クラスの文には印が付かなかった。`super.op()` と `Outer.this.op()` は、別の同じ名前のメソッドの文に取り違えていた
  - `Run r = new Run(ds); r.setSql(...)` のように、`SqlUpdate` を継承したクラスの変数に SQL を渡し、メソッドの引数や getter で渡した先で実行すると、呼び出し元に出なかった
  - ほかのクラスのフィールドへの代入（`dao.insert = Ops.make()`）は、型の名前を書いていないファイルでは見つけていなかった
  - `jdbc.update(sql())` と `em.createNativeQuery(sql())` の `sql()` を子クラスでオーバーライドしていると、子クラスの SQL のテーブルが漏れていた。`where(sb)` のように SQL を足すメソッドも同じだった。3 つのコミットより前からの漏れ
  - `Outer.this.mapper().del()` の呼び出しを、内側のクラスの同じ名前のメソッドが返す mapper の呼び出しにしていた
  - ライブラリの型を継承した mapper で、`reg.<UserMapper>bean("x").get(1)` の `get` の呼び出しが漏れていた
  - `SqlUpdate` などを継承したクラスを調べる所で、例外を捕まえていなかった
  - `Declarations` で、メソッドを持つクラスを集める処理が 2 か所に重複していた
  - 9 つのプロジェクトでは、注意の文に「子クラスのオーバーライド」を足したほかは、文、呼び出し元の行、警告が変わらず、読み込みの時間もほぼ同じだった（芋道で 103 秒と 102 秒）
  - 直さないもの: 親クラスでは抽象メソッドで、子クラスだけに中身がある `"delete from " + table()` の値を読むこと。`${table()}` の形で残り、文の注意に表示する

## 2026-12-23 オーバーライドしたメソッドの読み取りの検証への対応（fa595e1 のあと）

- 観点: 外部の検証で見つかった 7 項目（漏れ、印の無い誤り、候補の多すぎ）が今のコードにも当てはまるか。同じ原因の漏れがほかの書き方に無いか
- 範囲: `ExprEvaluator`、`SqlObjectCalls`、`MemberTypes`、`Inheritors`、`JavaSources`、`Unread`。7 項目の書き方と、インターフェースの default メソッド、`insert` の位置の書き方を書いて読んだ。samples、ruoyi-vue-plus、芋道、CiteSeerX など 9 つのプロジェクトで、直す前と結果を比べた。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 7 項目とも当てはまったので直した（`OverriddenMethodsTest`）
  - `jdbc.update(sql())` の `sql()` が抽象メソッドかインターフェースのメソッドのとき、文が出ず警告だけだった。実装したクラスの SQL を読む
  - ローカルクラスと enum の定数の `{ ... }` でオーバーライドしたメソッドが、注意も警告も無く漏れていた
  - 型変数を具体的な型にした引数と、可変長の引数を配列にした引数のオーバーライドが漏れていた。別のパッケージの package-private のメソッドと、単純名だけが同じ型の引数のメソッドは、オーバーライドではないのに候補に入れていた
  - `StringBuilder` の `insert`、`replace`、`delete` などを、位置が決まれば読む。位置が決まらない書き換えと、ほかの変数やメソッド参照で足す文字列は、文の注意に出し、検索では「条件に合うかもしれない文」に数える
  - `super::update` と、無名クラスがオーバーライドした `update()` を、印を付けずに文の呼び出し元にしていた
  - 親クラスの名前が小文字か `_` で始まると、子クラスを見つけていなかった。`super.u` のフィールドと `I.super.op()` は、文が決まるのに「オブジェクト不明」の印を付けていた
  - 確かめる途中で、パッケージとフォルダの名前が合わないファイルに書いたインターフェースの default メソッドも漏れると分かり、一緒に直した
  - 9 つのプロジェクトでは文、注意、呼び出し元の行、警告が変わらず、読み込みの時間もほぼ同じだった（芋道で 94 秒と 91 秒）
  - 直さないもの: 変数に入れない `new StringBuilder("...").insert(16, "...")` を読むこと。値の分からない SQL として警告に出る

## 2026-12-23 StringBuilder の書き換えと enum の実装の検証への対応（48928e3 のあと）

- 観点: 外部の検証で見つかった 7 項目（漏れ、48928e3 で起きた後退、印の無い誤り）が今のコードにも当てはまるか。同じ原因の漏れがほかの書き方に無いか
- 範囲: `ExprEvaluator`、`MemberTypes`、`SqlObjectCalls`、`SqlAnalyzer`、`TableExtractor`。7 項目の書き方を約 60 通り書いて読んだ。samples、ruoyi-vue-plus、芋道、CiteSeerX など 9 つのプロジェクトで、直す前と結果を比べた。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 7 項目とも当てはまったので直した（`StringBuilderChangesTest`、`OverriddenMethodsTest`）
  - enum がインターフェースのメソッドを実装したとき、その SQL が注意も警告も無く漏れていた。enum が継承した型を調べていなかった
  - `if`、ループ、`switch`、`try` の中で `delete`、`replace`、`setLength` を呼ぶと、消したあとの SQL だけを読んでいた。48928e3 で起きた後退。消さない SQL も分かれ道の側として読む。末尾の「,」や「AND」を削るだけなら分けない
  - 子クラスの `sb.insert(16, ...)` で足したテーブルが漏れていた。原因は `insert` ではなく、分かれ道の一部の SQL を構文解析できないと、その SQL のテーブルを捨てていたこと。残りの SQL が構文解析できても、できない SQL のテーブルを推定して足す
  - `where(StringBuilder... sb)` と `where(StringBuilder[] sb)`、フィールドの StringBuilder、条件演算子、switch 式、配列、`Stream.of(sb)`、渡した値を返すメソッドを通した書き換えに、注意を出していなかった。`((StringBuilder) sb).append(...)` は SQL として読む
  - 引数が 4 つの `insert`、引数が 3 つの `append`、`setCharAt`、`reverse`、`appendCodePoint` を読み違えていた
  - 無名クラスの中の `super.update(1)` と `super::update` で、親クラスか自分がオーバーライドした `update(Object...)` を見ずに、印なしで文の呼び出し元にしていた
  - 9 つのプロジェクトでは文、テーブル、注意、呼び出し元の行、警告が変わらず、読み込みの時間もほぼ同じだった（芋道で 89 秒と 93 秒）
  - 直さないもの: `s[0].append(...)` のように配列と可変長の引数から足す文字列と、フィールドの StringBuilder に足す文字列を SQL として読むこと。文の注意に出し、検索では「条件に合うかもしれない文」に数える

## 2026-12-23 super.execute と推定するテーブルの検証への対応（81fb097 のあと）

- 観点: 外部の検証で見つかった 3 項目が今のコードにも当てはまるか。`super.execute(Map)` は、指摘の前提が Java と Spring の動きに合うか
- 範囲: `ExprEvaluator`、`TableExtractor`、`SqlObjectCalls`（変更なし）。samples、ruoyi-vue-plus、芋道、CiteSeerX など 9 つのプロジェクトで、直す前と結果を比べた。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 2 件を直した（`StringBuilderChangesTest`）。1 件は直さない
  - 範囲が変数の `append(文字列, 開始, 終了)` で、範囲の外かもしれないテーブルを、注意を付けずに出していた。テーブルは残し、文の注意に出す
  - 構文解析できない SQL から、実在しないテーブル（`base`、`delete`）を推定していた。`insert` の位置がテーブルの名前の途中になるときは、名前のすぐ後ろに入れて読む。`FROM` の直後の `delete` や `where` などはテーブルにしない
  - 9 つのプロジェクトでは文、テーブル、注意、呼び出し元の行、警告が変わらなかった
  - 直さないもの: 親クラスが `StoredProcedure` の `execute(Map)` をオーバーライドしているときに、子クラスの `super.execute(...)` を文の呼び出し元にすること。Java の `super` は直近の親クラスのメソッドを呼び、`StoredProcedure` のメソッドは動かない。spring-jdbc 5.3.31 で、指摘の名前のあるクラスと無名クラスの両方を実行し、プロシージャを呼ばないことを確かめた。`OverriddenMethodsTest` で今の動きを確かめる

## 2026-12-23 共通の DAO のエンティティと設定ファイルの SQL（2b15300 のあと）

- 観点: 警告に出すだけで読んでいなかった、共通の DAO の `T` で渡すエンティティと、設定ファイルに書いた SQL を読めるか。読み込みが遅くならないか
- 範囲: `JpaQueryReader`、`EntityOperations`、`ExprEvaluator`、`VariableTracer`、`ConfigProperties`、`SpringXmlBeans`。小さなプロジェクトで書き方を約 30 通り試し、芋道、ThingsBoard、Broadleaf など 6 つのプロジェクトで、直す前と結果を比べた。画面は変えていないので対象外
- モデル: Claude（エフォート: 不明）
- 結果: 2 件を読めるようにし、そのときに見つけた 1 件を直した（`CommonDaoTest`、`SettingValuesTest`）
  - `class BaseDao<T>` の `em.persist(value)` や `em.find(type, id)` は、`T` に書いた型を子クラスと変数の宣言から探し、そのエンティティの SQL を並べる。ThingsBoard では決まらなかった 6 か所のうち 4 か所（80 個あまりの DAO の書き込み）を読めた
  - `@Value`、`@ConfigurationProperties`、`getProperty`、`ResourceBundle`、`@ConfigProperty`、Spring の XML の `property` と `constructor-arg` で入れる SQL とテーブルの名前を、設定ファイルの値から読む。mapper の `${...}` に渡す値にも使う
  - YAML の値を次の行に続けて書くと、1 行目だけを値としていた
  - 6 つのプロジェクトのうち、文が変わったのは ThingsBoard だけ（4 件増えた）。芋道の読み込みは同時に動かして 59 秒と 63 秒だった。プロファイラーで見ると、足した処理は全体の 0.3% ほどで、差は計測のばらつきと考えた
  - 直さないもの: ThingsBoard の残りの 2 か所（`entity instanceof HasVersion v` で受けた変数を渡す `em.persist(v)`）、`new UserDao(sql)` のように、@Bean のメソッドの引数をコンストラクターに渡して入れる SQL。どちらも警告に出る

## 2026-12-23 引数で渡す SQL の漏れ（3696669 のあと）

- 観点: 公開されているプロジェクトのソースにある SQL の文字列と読み取りの結果を突き合わせ、知らせの無い漏れが無いか。警告に出すだけだった、引数で受け取る SQL を読めるか
- 範囲: `ExprEvaluator`、`JdbcQueryReader`、`JpaQueryReader`、新しい `PassedSql`。芋道、ThingsBoard、Broadleaf など 6 つのプロジェクトで、直す前と結果を比べた。画面は変えていないので対象外
- モデル: Claude（エフォート: 不明）
- 結果: 3 件を直した（`ChangedParameterTest`、`PassedSqlTest`）
  - `String join(String sql) { sql += " JOIN roles ..."; return sql; }` のように、補助のメソッドの中で引数に足すか入れ直した文字列を、注意も警告も無く落としていた。Provider の SQL も同じだった
  - 条件演算子などで分かれる SQL の一部だけ値が分からないとき、その側のテーブルが入っていないことを知らせていなかった。文の注意に出す
  - 引数で受け取った SQL を実行するメソッドは、呼ぶ所で SQL を読んで文にする。SQL の一部だけを受け取るメソッドには、呼ぶ所で渡す値を入れた SQL のテーブルと列を足す。ThingsBoard では文が 2,033 件から 2,082 件に増えた。属性や時系列のテーブルを読み書きする文が、これまでは警告に場所が出るだけだった
  - 呼ぶ所を探す処理は、はじめ芋道の読み込みを 25 秒遅くした。型の名前を探すファイルを絞り、足した処理を全体の 3% ほどにした
  - 直さないもの: `sqls.forEach(dao::run)` のようなメソッド参照で渡す SQL と、呼ぶ相手の型が分からない呼び出しで渡す SQL。SQL を実行している所を警告に出す

## 2026-12-23 ほかのプロジェクトで見つけた漏れ（bf8d65e のあと）

- 観点: まだ試していない公開プロジェクトで、ソースにある SQL のテーブルが結果に出ているか
- 範囲: `JdbcQueryReader`、`ExprEvaluator`。OpenMRS、Apache Fineract、Openfire、JForum、OFBiz、Roller、Spring Batch を読み込み、SQL の文字列のテーブルと結果を突き合わせた。前からの 6 つのプロジェクトでは、直す前と結果を比べた。画面は変えていないので対象外
- モデル: Claude（エフォート: 不明）
- 結果: 3 件を直した（`LibraryConnectionTest`）。1 件は残っている
  - Liquibase の `JdbcConnection` のように java.sql ではない型の `prepareStatement` に渡した SQL を、警告も無く落としていた。OpenMRS では約 40 件の文が漏れていた
  - 無名クラスの中から使う、外側のメソッドのローカル変数の SQL を読めなかった
  - `+` で 40 回より多くつないだ SQL を読めなかった。式をたどる深さの上限にかかっていた。左の式から順につないで読む
  - 残り（「ほかのオブジェクトとフィールドから来る SQL の漏れ」の節で直した）: `"select " + rm.schema() + " where ..."` のように、ほかのオブジェクトのメソッドが返す SQL の一部。Fineract では 200 件ほどの文で `${rm.schema()}` の形で残り、その中のテーブルが入っていない

## 2026-12-23 設定値の読み取りと共通の DAO の検証への対応（6ebec7f のあと）

- 観点: 外部の検証で見つかった 6 項目（漏れ、設定ファイルの値ではないものを値にする誤り）が今のコードにも当てはまるか
- 範囲: `ExprEvaluator` の `insert`、`InjectedSettings`、`VariableTracer`、`TypeBindings`、`SpringXmlBeans`、`YamlFile`。samples、ruoyi-vue-plus、芋道、CiteSeerX など 9 つのプロジェクトで、直す前と結果を比べた。画面は変えていないので対象外
- モデル: claude-opus-5-6（エフォート: 不明）
- 結果: 6 項目とも当てはまった。次のものを直した（`StringBuilderChangesTest`、`SettingValuesTest`、`CommonDaoTest`）
  - `from a_tbl, base_ins` のように「,」で並べた名前の途中に `insert` すると、実在しない `base` を注意なしで出し、`base_ins` が漏れていた。引用符で囲んだ名前、漢字の名前、コメントのあとの名前も含めて、名前のすぐ後ろに入れて読み、注意を付ける
  - 自分で書いた `getProperty`、`getString`、`@Value`、`@ConfigurationProperties` と、`@ConfigurationProperties` のクラスでフィールドを返さないメソッドを、設定ファイルの値にしていた。static のフィールドに付けた `@Value` も、Spring は値を入れないので読まない。設定ファイルに無い `@Value` のフィールドを、初期値の SQL にしない
  - Spring の XML の `c:` の属性、`p:find-sql` の形の名前、`parent` の Bean の値、`type` を書いた `constructor-arg`、内側に書いた `java.lang.String` の Bean を読む
  - 共通の DAO をレコードで書いた形と、`BaseDao<? extends User>` の変数だけの形を読む。`T` に書いた型が見つからなければ、上限の型にする
  - キーの始まりを書かない `@ConfigurationProperties`、`props.sql.find`、継承した設定のクラス、名前を書かない `@ConfigProperty`、レコードの成分の `@Value`、`this.bundle`、子クラスが `super(sql)` で渡す `@Value`、引数が 3 つの `getProperty`、YAML のアンカーを付けた値を読む
  - 9 つのプロジェクトでは文、テーブル、注意、呼び出し元の行、警告が変わらず、読み込みの時間もほぼ同じだった（芋道で 97 秒と 97 秒）
  - 直さないもの: YAML の `{ }`、リスト、`<<:` の値と、子クラスのセッターから親クラスのセッターに渡す値。値の分からない SQL として警告に出る。`app.find_sql` で `app.find-sql` と `app.findSql` の両方を候補にすることと、`messages.properties` やテストの設定ファイルの値を候補に入れることは、どの値を使うかがソースから決まらず、注意も出ているので、候補を残す

## 2026-12-24 ほかのオブジェクトとフィールドから来る SQL の漏れ（d3ee19f のあと）

- 観点: `"select " + rm.schema()` のように、SQL の一部をほかのオブジェクトのメソッドが返す文。調べる途中で見つけた、フィールドに入れ直す SQL
- 範囲: `ExprEvaluator`、新しい `FieldValues`、`SqlAnalyzer`、`TableExtractor`、`InjectedSettings`。Fineract、OpenMRS、Roller、Openfire、芋道、ThingsBoard、Broadleaf、y3、petclinic、shopizer で、直す前と結果を比べた。画面は変えていないので対象外
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを直した（`FieldValuesTest`）
  - ほかのオブジェクトのメソッドが返す SQL を `${rm.schema()}` のまま残していた。Fineract では、テーブルの分からない文が 287 件から 53 件に減り、258 件の文でテーブルが増えた
  - 初期値のあるフィールドに、ほかのメソッドかコンストラクターで入れ直すか足した SQL を、注意も無く落としていた
  - 2 つのメソッドが同じフィールドに別の SQL を入れて実行すると、どちらの文も最初の SQL になっていた。使うメソッドの中で入れた値を使う
  - コンストラクターと `static { }` の中の、ローカル変数に入れた SQL を読めなかった（警告には出ていた）
  - 親クラスのフィールドに、子クラスが `super("users")` か代入で入れる値を読めなかった（注意には出ていた）
  - `ALTER TABLE ${table} ADD CONSTRAINT ${name} ${definition}` で、実在しない `ADD` をテーブルにしていた。構文解析できない `ALTER TABLE` のテーブルを推定できなかった
  - 設定ファイルの値を入れる引数を探すときに、`getValue(` を書いただけの子クラスのファイルも毎回読み直していた。ThingsBoard の読み込みが 97 秒から 62 秒になった
  - 直さないもの: `new Query().from("users").build()` のように、オブジェクトのメソッドを続けて呼んで組み立てる SQL。入れた値は `${式}` の形で残り、注意に出る

## 2026-12-24 ライブラリの接続と引数で渡す SQL の検証への対応（上の節と同じコミット）

- 観点: 外部の検証で見つかった残り 8 項目（漏れ、実行しない SQL を実行するとする誤り）
- 範囲: `JdbcQueryReader`、`PassedSql`、`ExprEvaluator`、`YamlFile`。画面は変えていないので対象外
- モデル: Claude（エフォート: 不明）
- 結果: 8 項目とも再現し、次のものを直した（`LibraryConnectionTest`、`PassedSqlTest`、`SettingValuesTest`、`StringBuilderChangesTest`）
  - `var sql = "select ..."` の変数を渡すと、`JdbcTemplate` でも `Connection` でも、警告も無く落としていた。型の決まらない `var` をコールバックと見なしていた
  - `executeQuery` か `executeUpdate` だけを使い、import にも JDBC の出てこないファイルを読まなかった
  - 型の分からないものの `execute("delete from ...")` を落としていた。渡した値が SQL の文だと分かるときだけ読む
  - ライブラリの接続を継承したクラスの中の `prepareStatement(...)`、`this.prepareStatement(...)`、`super.prepareStatement(...)` と、そのクラスの変数で呼ぶ形を落としていた
  - 型の分からない接続のメソッド参照（`c::prepareStatement`）が警告に出なかった
  - 子クラスか実装したクラスが、渡した SQL を実行しないメソッドでオーバーライドしていても、親クラスのメソッドが実行するとしていた。変数の型から動くメソッドを決め、どちらもありうるときは注意を付ける
  - `@Value` を付けたレコードの成分を `props.sql()` で読む形、ほかのクラスのメソッドが引数に足して返す SQL、コメントで始まる `insert`、`find: &find |` の形の YAML を読む
  - テストで `verify(connection).prepareStatement("...")` と書いて呼び出しを確かめるだけの所を、実行する文にしていた。芋道で 3 件
  - 直さないもの: SQL の定数を別のファイルに書き、型の分からない相手の `execute` に渡すファイル。JDBC の言葉も SQL も出てこないので、読むファイルの選び方で外れる。`execute` を書いたファイルをすべて構文解析すると、読み込みが遅くなる

## 2026-12-24 警告にだけ出ていた SQL の書き方（27d2407 のあと）

- 観点: 値が分からない SQL として警告に出るだけで、テーブルを読めていなかった書き方。Map や enum に並べた SQL、リストの要素ごとの実行、可変長の引数、ループで 1 つずつ足す SQL
- 範囲: `ExprEvaluator`、新しい `HeldValues` と `Loops`、`FieldValues`、`EnumFields`、`PassedSql`、`JdbcQueryReader`。Fineract、ThingsBoard、芋道、OpenMRS、Roller、Openfire、JForum、Spring Batch、Broadleaf、y3、petclinic、shopizer で、直す前と結果を比べた。画面は変えていないので対象外
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを直した（`HeldValuesTest`）
  - `SQLS.get(key)`、`map.forEach((k, v) -> ...)`、`Properties`、`ImmutableMap.builder()`、`Optional.orElse(...)`、`Supplier.get()`、`it.next()`、`queue.poll()` で取り出す SQL を読む
  - どの定数か分からない enum の変数の `q.sql`、`q.getSql()`、オーバーライドしたメソッド、`name()` を、すべての定数について読む。引数の数の同じコンストラクターは型で選ぶ
  - `sqls.forEach(sql -> j.update(sql))`、`sqls.forEach(j::update)`、配列の変数を渡す `batchUpdate(sqls)`、リストか可変長の引数で受け取って実行するメソッドを読む
  - ループで足す文字列を要素の数だけつなぐ。2 回めから「,」や AND を足す条件も見るので、`select a, , from t` のような構文解析できない SQL にならない。Fineract では、構文解析できない文が 24 件から 20 件に減った
  - `replaceAll`、`MessageFormat.format`、`substring`、`repeat`、`Collections.nCopies`、続けて書いた `StringJoiner` の `add` を読む
  - `String sql = ""` で始めて、あとで別の SQL を入れる文に、値の分からない文字列を渡すという注意を付けていた
  - 構文解析できない文で、`${f(a, b)}` の「,」の前と後ろを別のテーブルにしていた
  - ThingsBoard では、テーブルの分からない文が 111 件から 105 件に減った。芋道、Openfire、JForum、Spring Batch、Broadleaf、y3、petclinic、shopizer のテーブルは変わらなかった
  - 読む分かれ道が増えたので、大きいプロジェクトの読み込みは長くなった（同時に動かして比べると、ThingsBoard で 76 秒から 95 秒、Fineract で 66 秒から 90 秒）
  - 直さないもの: SQL を書いたファイルを読んで実行するもの、2 次元の配列の要素、変えられるリストのフィールドに入れた SQL、`Pair` の値。値の分からない SQL として警告か注意に出る

## 2027-01-01 オーバーライドの呼び出し元と、オブジェクトに入れ直す SQL の検証への対応（54115fe のあと）

- 観点: 外部の検証で見つかった残り 6 項目（呼び出し元の漏れ、注意なしの古い値、自分のクラスのメソッドを JDBC とする誤り、何も出ない `execute`、警告にだけ出る書き方）
- 範囲: `ExprEvaluator`、`FieldValues`、`HeldValues`、`PassedSql`、`JdbcQueryReader`、`Elements`、画面の印の説明（`app.js`）。ThingsBoard、Fineract、芋道、OpenMRS、Roller、Openfire、JForum、Spring Batch、Broadleaf、y3、petclinic、shopizer で、直す前と結果を比べた。画面の表示はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 6 項目とも再現し、次のものを直した（`ObjectValuesTest`、`HeldValuesTest`）
  - 渡した SQL を使わないメソッドでオーバーライドしていると、`sub.find("...")` を呼ぶ所が、実際に動く文の呼び出し元に出なかった。どのクラスのメソッドが動くか決まらない呼び出しには「実装不明」の印を付ける
  - `holder.sql = "..."` と `holder.setSql("...")` で入れ直しても、初期値の SQL を注意なしで出していた。`new Query().from("a").where("b")`、オブジェクトを渡したメソッドの中の代入、同じオブジェクトを入れた別の変数、`if` とループの中の入れ直しも、動く順に読む
  - `new Task("delete ...").go()` のように、使うクラスの外で `new` に渡す SQL と、レコードの中の `sql()` と `this.sql()` を読めなかった（警告には出ていた）
  - 自分のクラスのメソッドの参照（`sqls.forEach(own::executeQuery)`）を、JDBC の呼び出しにしていた。メソッド参照では、変数の名前が型の名前として読まれるため
  - 型の分からないものの `s.execute(q)` と `sqls.forEach(s::execute)` は、値が分からないと警告にも出なかった。型か変数の名前から SQL を渡していると分かるものを警告に出し、引数で受け取るものは呼ぶ所で読む
  - `ImmutableList.of`、`Lists.newArrayList`、`Sets.newHashSet`、`ImmutableList.builder()`、`Collections.singletonList`、ローカル変数のリストの `get(0)`、`map(Sqls::wrap)`、`map(String::trim)`、`flatMap`、入れ子のリスト、2 次元の配列、`sqls.forEach(this::run)`、`Consumer<String> run = this::run`、`q.toUpperCase()` や `Optional`、`Supplier`、`Map` で受け取る SQL を読む
  - `list.set(0, "...")`、`map.put("a", "...")`、`map.clear()` のあとに、入れ直す前の SQL も出していた
  - 右側を括弧でつないだ長い文字列（`"a" + ("b" + ("c" + ...))`）が、途中から `${式}` になっていた
  - フィールドの文字列に自分のメソッドで足してから使うと、足した分を 2 回つないでいた。`m_tselect` のような実在しないテーブルが出ることがあった
  - ThingsBoard では、検索の中心になる文を含む 10 件の文が増えた。ほかのプロジェクトで減ったテーブルは無い
  - 同じ構文木を何度も調べ直していた所を覚えるようにした。54115fe と同時に動かして比べると、Fineract の読み込みは 71 秒から 61 秒になり、ThingsBoard は増えた文の分だけ長くなって 87 秒から 97 秒になった
  - 直さないもの: 動くメソッドが決まらない呼び出しにオブジェクトを渡すときの、その中の代入（値の分からない文字列を渡すこともあるという注意を付ける）。`Pair` の値、変えられるリストのフィールドに入れた SQL

## 2027-01-02 前回の変更のセルフレビューとデバッグ（1e6fd6f のあと）

- 観点: 1e6fd6f で読めるようにした書き方の、形を少し変えたもの（順番の変わるリスト、ループ、`try` と `catch`、オーバーロード、ほかの渡し方）で、何も出ない漏れと、注意なしの誤りが無いか
- 範囲: `ExprEvaluator`、`FieldValues`、`HeldValues`、`PassedSql`、`JdbcQueryReader`、`Loops`。約 80 個の小さなコードで、54115fe と 1e6fd6f の結果を比べた。実際のプロジェクトは前回と同じもの。画面の表示はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを直した（`ObjectValuesTest`、`HeldValuesTest`）
  - 1e6fd6f で警告から外れて、何も出ない漏れになっていたもの
    - 入れ子のリストの `all.get(0)` は、`if` の中の `add`、`remove(0)`、`add(0, x)`、`subList` で番号がずれていても、書いた順の要素だけを出していた。順番の決まらないリストではすべての要素を残す
    - `Consumer<String> run` は `run.accept("...")` で渡す値だけを読み、`sqls.forEach(run)` で渡す値を落としていた。読まない渡し方があれば注意に出す
    - `map(Task::new)` で渡す値を落とし、`new Task("...")` で渡す値だけを出していた。注意に出す
    - `if (x) q = new Query("...")` と、ループの中で使ったあとの `q = new Query("...")` は、片方のオブジェクトの値だけを出していた
    - `try` と `catch` の両方で入れ直すものや、`if` と `else` のあとにもう一度 `if` で入れ直すものは、途中の値を落とすことがあった。動く順に当てはめると、後ろの値に隠れた分かれ道の側も、読んだことになっていた。後ろの式から読むように変えた
  - 1e6fd6f で入った誤り。`set(int)` と `set(String)` のように引数の数が同じメソッドで、別のほうの値をつないでいた。`if` の中で入れ直した値を `else` の中で使うことにしていた。`flatMap` に渡したラムダの中の処理を読んでいなかった
  - 前からあった漏れと誤り
    - `t = "a"; for (...) { update("delete from " + t); t = "b"; }` の 1 回めの値（`a`）が注意も出ずに漏れていた
    - `sep = " where "; for (...) { sb.append(sep); sep = " and "; }` は、1 回めも `and` になり、構文解析できない SQL になっていた
    - `Stream.of("a").map(x -> wrap(x))` の `x` の型が分からず、`wrap(int)` の SQL も混ざっていた
  - 直さないもの: コンストラクターの参照に渡る値と、中で書き換えるコンパクトコンストラクターの成分（どちらも注意か警告に出る）。フィールドに入れる文字列の、ループの回ごとの区切り（構文解析できないと表示に出る）

## 2027-01-02 74b9d89 の検証への対応

- 観点: 外部の検証で見つかった残り 7 項目（ループの 1 回めの値、入れ子のリストの内側の変更、`Consumer` の渡し方、`mapMulti` と `flatMap`、呼ばれないオーバーロード、警告にだけ出る書き方）と、その形を少し変えたもの
- 範囲: `ExprEvaluator`、`HeldValues`、`FieldValues`、`Declarations`。関数に渡す値を `GivenValues` に、内側のリストの変更を `InnerLists` に分けた。約 110 個の小さなコードで、74b9d89 と結果を比べた。実際のプロジェクトは前回と同じもの。画面の表示はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 7 項目とも再現し、次のものを直した（`HeldValuesTest`）
  - ループの中で使ったあとに `t += "x"`、`t = t + "x"`、`sb.append("x")` で足すと、足す前の値が漏れていた。`for` 文の更新の式（`i++, t += "x"`）も同じ
  - `if` かループの中だけで `t += "_h"` と足すテーブル名は、足さないときの名前が漏れていた。名前のすぐ後ろに文字を足すときだけ、足さない側も読む
  - `all.get(0).set(0, "...")`、`for` 文の変数、別の変数、渡した先のメソッドで内側のリストを変えると、変える前の SQL だけを出していた
  - `sqls.forEach(run::accept)` で渡す値が漏れていた。別の変数に入れたもの、`andThen` でつないだもの、メソッドの引数に渡したものも読む
  - `mapMulti`、条件演算子か `return` で分かれる `flatMap`、リストを返すメソッド、`Stream.concat`、`Optional.ifPresent`、`map.keySet()` を読む（警告には出ていた）
  - `Stream.of(1).map(Sqls::wrap)` の要素の型が分からず、`wrap(long)` や `wrap(String)` の SQL も混ざっていた
  - 外側のリストの `Collections.reverse(all)` と `all = all.subList(1, 2)` はすべての要素を残して読む（警告には出ていた）
  - 直さないもの（どれも警告か注意に出る）: 3 重に入れ子にしたリスト、`new String[2][]` にあとから入れる配列、Map に入れた `Consumer`、自分で作った関数型のインターフェース、`Stream.iterate` と `Stream.generate`

## 2027-01-02 全体レビューへの対応（c4c166d のあと）

- 観点: 外部の全体レビュー（74b9d89）で見つかった、結果にも警告にも注意にも出ない漏れ。MyBatis-Plus、JPA と Hibernate、深い入れ子、`${...}` の値、影響範囲の入口
- 範囲: 挙がった項目を小さなコードで再現し、形を少し変えたものも c4c166d と比べた。ThingsBoard、Fineract、芋道、OpenMRS、Roller、Openfire、JForum、Spring Batch、Broadleaf、y3、petclinic、shopizer でも比べた。画面の表示はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを直した（`WholeReviewTest`、`WholeReviewJpaTest`、`WholeReviewMybatisPlusTest`）
  - MyBatis-Plus
    - 自分で書いた SQL の `${ew.customSqlSegment}` に、Wrapper の条件の列と副問い合わせのテーブルが入っていなかった
    - `Db.save(user)`、`SimpleQuery`、`user.insert()`（ActiveRecord）は、文にも警告にも出なかった。エンティティの mapper が無くても文を作る
    - SqlSession に渡した id の見つからない警告が、mapper の文が 1 つも無いプロジェクトでは出なかった
  - JPA と Hibernate
    - `@EntityGraph` などのエンティティグラフで読む関連のテーブルが出なかった
    - `@Subselect` のエンティティが実在しないテーブルになっていた
    - Envers の `@Audited` のエンティティを書き込むとき、履歴のテーブルが出なかった。OpenMRS で 68 件の文に履歴のテーブルが増えた
    - `byId`、`byNaturalId`、`byMultipleIds`、`lock`、`insertMultiple` などの呼び出しが何も出ずに漏れていた
    - `@TableGenerator` と `GenerationType.TABLE` の、主キーの値を作るテーブルが出なかった。shopizer で 125 件の文に増えた
    - `@SQLInsert`、`@SQLUpdate`、`@SQLSelect`、`@Loader` の SQL を読まず、エンティティのテーブルの SQL にしていた
    - `@TenantId` の条件、`AbstractAuditable` の列、Lombok の getter で決まる列、`@Access` を書いたクラスの親クラスの列が漏れていた。`@GeneratedColumn` の列に書き込むことにしていた
  - 括弧を 200 段ほど重ねたソースは、ファイルごと何も出ずに消えていた。スタックの大きいスレッドで読み、それでも読めなければ警告に出す
  - `org.jooq.DSLContext` のように import を書かずに使うと、SQL を読まないライブラリの警告が出なかった
  - コンストラクターとレコードの成分で渡した `${...}` の値、`<bind>` のつないだ文字列、条件演算子、クラスの定数を読む
  - `<foreach>` の `separator` に書いた SQL のテーブル、`SHOW COLUMNS FROM`、`OPTIMIZE TABLE` などのテーブルが漏れていた。`SHOW COLUMNS FROM users FROM mydb` の `mydb` をテーブルにしていた
  - `ORDER BY` の副問い合わせの中の列が SELECT の別名と同じ名前だと、列に出なかった
  - SimpleJdbcInsert の `withCatalogName` を読む。Spring Framework 6.2 から INSERT に入る（ソースで確かめた）
  - 影響範囲の入口に、JPA の `@PrePersist` など、Spring Security の `loadUserByUsername`、`ConstraintValidator` の `isValid`、Spring Batch のリスナーなどを足した
  - 直さないもの
    - `ORDER BY lower(code)` のような式の中の別名は SELECT の別名として読む。PostgreSQL と SQL Server ではテーブルの列になるが、MySQL と Oracle では別名になり、SQL だけでは決まらない
    - `@Async` のメソッドはコードから呼ばれるので入口にしない。呼び出し元までたどる
    - `<bind>` の式の中のメソッドの呼び出し（値が分からないことは、値の表示に出る）

## 2027-01-02 呼ぶ相手の書き方で漏れる SQL（7d79b85 のあと）

- 観点: 外部の検証（issue #24）で残っていた項目と、その形を変えたもの
- 範囲: `PassedSql`、`JdbcQueryReader`、`JavaSources`、`HeldValues`。実際のプロジェクトは前回と同じもの。画面の表示はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを直した（`ObjectValuesTest`、`WholeReviewTest`、`WholeReviewJpaTest`）
  - `(x ? sub : dao).find("...")` と、`<T extends Dao>` の変数で呼ぶ所が、文にも呼び出し元にも出なかった。どのメソッドが動くか決まらなければ「実装不明」の印を付ける
  - `Holder.SQL = "..."` のように、ほかのクラスから型の名前で入れ直す static のフィールドは、初期値だけを注意なしで出していた
  - `h.own::executeQuery` のように変数のフィールドのメソッドを参照すると、自分のクラスのメソッドも JDBC の呼び出しにしていた。`h.jdbc::execute` の SQL は読めず、警告に出していた
  - `List.of("...").forEach(statement::executeUpdate)` のように `Statement` のメソッドを参照すると、何も出なかった
  - 型の分からない変数の `execute` に、値の分からないメソッドの戻り値を渡すと、警告にも出なかった。条件演算子の片側に書いた SQL も読む
  - `Supplier<String> s = this::sql;` の `s.get()` を読む（警告には出ていた）
  - `GenerationType.TABLE` に、`@TableGenerator` の無い名前を書いたエンティティで、主キーの値を作るテーブルが出なかった
  - 直さないもの: `entrySet().iterator().next().getValue()`、`computeIfAbsent`、`IntStream.range(...).mapToObj(...)` で作る SQL（警告に出る）。`remove` のあとに残る古い要素と、ローカル変数に入れた無名クラスの「実装不明」の印（どちらも注意か印で分かる）

## 2027-01-02 気づけない漏れを見つける仕組み（98785bc のあと）

- 観点: 書き方を 1 つずつ足しても、知らない書き方は読む処理の中では気づけない。読む処理とは別に、ソースと結果を照らし合わせて残りを警告に出す
- 範囲: 新しい `Ledger` と `Leftovers`、`ExprEvaluator`、`HeldValues`。実際のプロジェクトは前回と同じ 12 個。画面の表示はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを足して直した（`LeftoversTest`、`CombinationTest`）
  - 読み込みの最後に、SQL の形をした文字列と、データベースのライブラリのメソッドの呼び出しをソースから集め、文にもほかの警告にも無いものを警告に出す。12 個のプロジェクトで、テストを除いて 30 か所ほど見つかった。OpenMRS の `outerSelect + ", " + innerQuery` のように `StringBuilder` をつないだ SQL、Flowable の `createNativeTaskQuery().sql(...)`、Cassandra の CQL、`@Formula` の SQL など。多くは実際に読めていない SQL で、使っていないものは少なかった
  - SQL を渡す呼び出し 18 通りと、値の書き方 100 通り余りのすべての組み合わせを、`CombinationTest` で確かめる
  - 組み合わせで見つかった読めない書き方を読む: 変数に入れながら渡す値（`update(last = "...")`）、`new String("...")`、`Objects.requireNonNull("...")`、commons-lang の `StringUtils.join`、`AtomicReference`、`ThreadLocal.withInitial`、`CompletableFuture.completedFuture`、`Map.entry`、ローカル変数の `Optional`、`findFirst()`、`String.lines()`、`if (o instanceof String sql)` の変数
  - switch 文の case ごとに `t += "_a"` のように足すと、すべての case の文字列をつないだテーブルの名前になっていた。case ごとに分けて読み、break の無い case は次の case も続けて動くものとして読む
  - 警告に書く場所を 3 か所から 10 か所に増やし、残りの数も書く
  - 直さないもの: あとで `set` する `AtomicReference` と、無名クラスから呼ぶインターフェースの default メソッドの値（どちらも警告に出る）

## 2027-01-03 検索結果をほかの形式で出力する機能（07b47e4 のあと）

- 観点: 検索結果をほかのツールで使える形式と、人が読みやすい HTML で出力する
- 範囲: 新しい `export` パッケージ、「出力」のメニュー、コマンドラインの `--out`。メニューからの保存は jsdom で動かして確かめた。見た目はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを足して直した（`StatementExportTest`、`WebServerTest`、`CliTest`）
  - SQL の一覧、CRUD 表、列の使われ方の表、影響範囲を、CSV のほかに JSON、Markdown、HTML でも出力する。CSV の中身は変えていない
  - 画面から保存した CSV に BOM が付いていなかった。サーバーは付けて返していたが、`fetch` の `text()` が取り除いていた。Excel で直接開くと文字化けするので、保存するときに付け直す
  - Markdown では、SQL に 3 つ続くバッククォートがあっても囲みが途中で閉じないように、囲みを長くする

## 2027-01-03 再検証で残った項目（f8da9ca のあと）

- 観点: 外部の再検証（7d79b85）で残った項目。動きの分からないものは、Spring Data JPA 3.4.1、Spring JDBC 6.2.1、Hibernate 6.6.4 のソースで確かめた
- 範囲: 新しい `TableCommands` と `LockModes`、`EntityGraphs`、`JpaEntities`、`SpringDataMethods`、`CallerFinder`、`WrapperColumns`。画面の表示はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを直した（`TableCommandsTest`、`WholeReviewJpaTest`、`WholeReviewMybatisPlusTest`）
  - `JdbcTemplate` などに渡した `SHOW COLUMNS FROM users` が、文にも警告にも出なかった。`DESCRIBE`、`EXPLAIN`、`VACUUM users`、`COPY users FROM` などは警告に出るだけだった。mapper のアノテーションでも、`VACUUM`、`REINDEX`、`CLUSTER`、`PRAGMA table_info`、`LOAD DATA` のテーブルが出ず、`COPY users FROM STDIN` は `STDIN` をテーブルにしていた
  - ロックを指定して読む `find`、`get`、`byId`、`refresh`、`setLockMode`、`@Lock` の SQL に `FOR UPDATE` が無かった
  - `@TenantId`、`@NaturalId`、`@Generated(event = EventType.INSERT)`、データベースの時刻で作る列を、UPDATE で書く列にしていた
  - `@ColumnTransformer` の式を SQL と注意に出していなかった
  - 1 つのメソッドで作った 2 つのエンティティグラフを、そのメソッドのすべてのクエリに付けていた
  - `@SQLInsert` がストアドプロシージャのとき、`save` の文の種類が SELECT になり、`persist` にも `@SQLUpdate` の SQL を並べていた
  - `SimpleQuery.group`、`keyMap`、`map` に渡した Wrapper の条件を読んでいなかった。`Db` と `SimpleQuery` を static import した呼び出しは、何も出なかった
  - `factory.openSession().selectList("...")` のように続けて呼ぶ `SqlSession` と、namespace を省いた id の、文の見つからない警告が出なかった
  - `SimpleJdbcCall` にカタログとスキーマの両方を渡したときの名前の順は、データベースで変わることを注意に出す
  - 直さないもの
    - `@EntityGraph(value = ..., attributePaths = ...)` は、`value` の名前のグラフがあれば `attributePaths` を使わない（`Jpa21Utils`）。アノテーションの説明には逆の動きが書いてあるので、使わないことを注意に出す
    - `@CreationTimestamp` の既定と、Spring Data の `@CreatedBy`、`@CreatedDate` の列は、Hibernate が UPDATE でも今の値を書くので、そのままにする
    - ラムダの引数に式を挟んだ呼び出し（`map(v -> wrap(v + 1))`）で、型の違うオーバーロードの両方を候補にすること。漏れにはならない

## 2027-01-03 照らし合わせの警告をすり抜けるもの（6755983 のあと）

- 観点: 外部の再検証（6755983）で残った項目と、その形を変えたもの。Hibernate の動きは 6.6.4 のソースで確かめた
- 範囲: 新しい `SqlShape` と `LooseCalls`、`Leftovers`、`Ledger`、`ExprEvaluator`、`JavaSources`、`SqlObjectCalls`、`CallerFinder`、`JpaEntities`、`Cli`。実際のプロジェクトは前回と同じ 12 個。画面の表示はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを直した（`LeftoversTest`、`WholeReviewTest`、`WholeReviewJpaTest`、`CliTest`）
  - 照らし合わせの警告
    - 2 つ以上のテーブルを使う DELETE と UPDATE、INTO の無い INSERT、`select*from`、`exists (select ...)`、`where id in (select ...)`、`from Entity` を、SQL の形として数えていなかった。yudao の Flowable のネイティブの SQL など、実際のプロジェクトでも読めていない SQL が見つかった
    - `createQuery`、`execute`、`update`、`query`、`addBatch` に変数の SQL を渡す所は、相手の型が分からないと何も出なかった
    - 読めた SQL と同じか、その一部の SQL をほかの所にも書いていると、そちらが読めていなくても出なかった。値を読んだ文字列の場所を控えて、所ごとに数える
    - ほかの警告に出した所と、ログ、例外の文言、比べるだけの文字列も数えていた
    - `SHOW TABLES` のように、テーブルの名前の無い SQL は何も出なかった
  - 値の読み方
    - `"n" + (x ? "_a" : "_b") + (y ? "_c" : "_d")` のように 2 つ以上の分かれ道で決まるテーブルの名前は、`n_a_c` と `n_b_d` だけを出し、注意には「すべてのテーブルと列を解析に含めています」と書いていた。名前を変える側のすべての組み合わせを読む
    - `String suffix = ""; if (x) suffix += "_old";` で、足さないときのテーブルが出なかった
    - 中に書いたクラス、フィールドのラムダ、子クラス（static のフィールド）からフィールドに入れ直す SQL が出ず、注意も無かった
    - switch の case の中で足した値をその case の中で使うと、ほかの case の値も混じっていた。途中の `if (x) break;` で抜けるときの値は漏れていた
    - `Holder.dao::execute` のように、型の名前で書いた static のフィールドを通すと、自分のメソッドの参照も JDBC の呼び出しにしていた
  - 呼び出し元
    - `(f ? a : b).update(1)` の `a` と `b` が、`SqlUpdate` を継承した抽象クラスか、インターフェースの型の変数だと、何も出なかった
    - mapper と違う名前のファイルに書いた mapper の、親のインターフェースの変数から呼ぶ所が出なかった
    - `IService<User>` 型の変数から呼ぶ所は型の決まらない呼び出しの警告に出す
  - JPA
    - `@SQLUpdate(table = "...")` のように、`@SecondaryTable` のテーブルのための SQL を読まず、`@SQLInserts` などに並べたものも読んでいなかった。`{ }` を付けない `call p(?)` を書くと、文の種類が SELECT になっていた
    - ネイティブのクエリに指定したロックが、何も出なかった
    - `String s = "";` と書いてあとからクエリを入れる変数を渡すと、空の文字列だけを見て、値の分からないクエリとして警告に出していた（OpenMRS で 1 件の文が増えた）
  - 出力
    - SQL に絵文字の半分だけの文字（対にならないサロゲート）があると、`--out` が例外で終わっていた。書けないファイルを指定したときも、理由を表示する
- 変わったこと: ThingsBoard の `queryForList("EXPLAIN " + sql)` は、テーブルが `${sql}` の文にせず、値の分からない SQL の警告に出す。Fineract の 2 つの文で減ったテーブル（`m_loan` など）は、switch のほかの case の値が混じっていたもの

## 2027-01-03 テーブルの名前の組み合わせと、照らし合わせの残り（e8210b5 のあと）

- 観点: 外部の再検証（e8210b5）で残った項目と、その形を変えたもの。利用者の依頼で、出力するファイルに書く設定と、条件を組み立てる画面の文言も直した。Hibernate の動きは 6.6.4 のソースで確かめた
- 範囲: `ExprEvaluator`、`HeldValues`、`Overloads`、`FieldValues`、`TableExtractor`、`SqlShape`、`Leftovers`、`LooseCalls`、`PassedSql`、`JpaEntities`、`SpringDataMethods`、`LockModes`、`ExportHead`。実際のプロジェクトは前回と同じ 12 個。画面の表示はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを直した（`LeftoversTest`、`WholeReviewTest`、`WholeReviewJpaTest`、`StatementExportTest`）
  - 値の読み方
    - enum の定数と Map の値をテーブルの名前の組み合わせに入れていなかった。`"n" + kind.suffix + (x ? "_1" : "_2")` は対角の 2 つだけを出し、注意には「すべてのテーブルと列を解析に含めています」と書いていた
    - `suffix(a) + suffix(b)` のように、同じメソッドを違う引数で 2 回呼ぶと、2 回とも同じ側だけを読んでいた
    - 側が 3 つ以上ある分かれ道で、はじめの 2 つの側が同じ名前だと、テーブルの名前を変える分かれ道とみなしていなかった
    - ループの中で名前を足し続けるときに、2 回目から後ろの名前が無いことを注意に出していなかった
    - 次の 3 つは、実際のプロジェクトとの比較で 1 つの文のテーブルが減ったので調べて見つけた。可変長の引数を取るコンストラクターで値を入れる enum の定数は読めないか、`this(...)` で別のコンストラクターの値になっていた。`import static java.lang.String.format` で取り込んだ `format` を読んでいなかった。構文解析できない `CREATE TABLE` からは、作るテーブルも `REFERENCES` のテーブルも推定していなかった。直したあとの ThingsBoard では、テーブルの名前を enum に書いた 7 つの文が新しく出た
  - 照らし合わせの警告
    - `analyze table`、`desc`、`TABLE` の無い `truncate`、`INTO` の無い `replace`、`grant`、`copy`、`vacuum`、`comment on`、トリガーなどの文と、`" and status = ?"`、`" set a = ?"`、`" order by a desc"` のような一部を数えていなかった
    - `sb.append("delete ").append("from users")` や `String.join(" ", "delete", "from users")` のように、どの 1 つも SQL の形をしていない文字列をつなぐものを数えていなかった
    - 変数か定数に入れた行と、渡した行が違うと、同じ SQL が 2 つの警告に出ていた
    - 分かれ道の側ごとの SQL と、呼び出し元が渡す値は照らし合わせに使っていなかったので、読めているのに警告に出るものがあった
    - 型の書いてある相手の `query(sql)`、ライブラリを継承した自分の型、`Db.builder().query(sql)` は、何も出なかった。検索、URL、スクリプトを受け取る型と分かる名前のときだけ除く
  - 呼び出し元と JPA
    - `(f ? p : q).run(sql)` の `q` が、渡した SQL を使わずに自分の SQL を実行するクラスの型だと、その文の呼び出し元に入らなかった
    - 書き換える列の無いテーブルの `@SQLUpdate` はどこにも出なかった。Hibernate 6.6 は実行しないので、文に入れたうえで、実行しないことがあると注意に書く。継承の JOINED の親に書いた `@SQLInsert` と `@SQLUpdate` を、子を保存するときに使っていなかった
    - `setHint("org.hibernate.lockMode", ...)` と `@QueryHint` で渡すロックを読んでいなかった
  - 出力と画面
    - HTML、Markdown、JSON の先頭に、探し方、大文字と小文字、単語単位、文の種類と書き方、`${...}` の値をたどるか、並び順を、既定のままでも書く
    - 条件を組み立てる画面の入力欄から、「空欄なら、どれかのテーブル」などの説明を除き、例だけにした
- 直さないもの: `listen` と `notify` のチャンネルの名前、`attach partition` だけの文字列（前に `alter table` を書いたものは読む）

## 2027-01-03 フィールドの組み合わせと、データベースのコマンドの見分け方（7ef8ddc のあと）

- 観点: 外部の再検証（7ef8ddc）で残った項目と、その形を変えたもの。Hibernate の動きは 6.6.4 を H2 で動かして確かめた
- 範囲: `ExprEvaluator`、`FieldValues`、`SqlShape`、`Leftovers`、`WarnedNames`、`JpaEntities`、`SpringDataMethods`、`LockModes`、`JpaQueryReader`、`WebServer`、`Html`。フィールドと分かれ道の書き方の組み合わせ 1,868 通りと、データベースのコマンド 76 種、同じ語で始まる英語の文言 87 種を試した。実際のプロジェクトは前回と同じ 12 個で、消えた文とテーブルは無い。画面の表示はブラウザーでは確かめていない
- モデル: Claude（エフォート: 不明）
- 結果: 次のものを直した（`WholeReviewTest`、`WholeReviewJpaTest`、`LeftoversTest`、`WebServerTest`、`StatementExportTest`）
  - 値の読み方
    - `String f = "_a";` のあとに `f = x ? "_a" : "_b";` と入れるように、初期値と同じ値を分かれ道の片方に書くと、テーブルの名前を変える分かれ道とみなさず、ほかの分かれ道と組み合わせていなかった。注意には「すべてのテーブルと列を解析に含めています」と書いていた
    - `String f = "";` のフィールドにほかのメソッドで値を入れるとき、空のままの側を読んでいなかった
  - 照らし合わせの警告
    - コマンドの書き方を 1 つずつ正規表現に足す方法では、`desc users name` や `truncate only users` のような変形が漏れ続けた。始まりの語と、後ろに並ぶ語が名前か SQL の語かで見分けるようにした
    - `StringBuilder` や `String.join` で組み立てる SQL は `select` や `delete` などで始まるものだけを数えていた
    - `switch` と `instanceof` のパターンの変数、ラムダの引数、`for` の変数で受け取った SQL は、同じ所が 2 つの警告に出ていた
  - JPA
    - 1 つのテーブルに `@SQLUpdate` を 2 つ書いたときの 2 つ目と、`SINGLE_TABLE` と `TABLE_PER_CLASS` の親に書いた `@SQLInsert`、`@SQLUpdate`、`@SQLDelete` は、どこにも出なかった。動かして確かめると、Hibernate は 2 つ目を実行せず、`table` を書いたものがあればそれを使い、親のものは子に使わない。文の SQL には入れず、注意に書くようにした
    - `@NamedQuery` の `lockMode` と `hints`、orm.xml の `lock-mode`、自分の定数で名前を書いたヒント、`buildLockRequest(...).lock(...)` を読んでいなかった。`createNamedQuery(...).setLockMode(...)` は注意に書くようにした
  - 出力と画面
    - CRUD 表と列の使われ方の表の出力の先頭に、並び順を書いていなかった
    - HTML の表のセルの改行を CSS だけで表示していたので、表計算ソフトなどに貼ると行がつながった。`<br>` にした
    - databaseId の入力欄の説明を、例だけにした
- 直さないもの: クエリをほかのメソッドに渡して、その中で指定するロック。`alter session set current_schema` と `create user` は、`runSql("...")` のように SQL を渡す名前の所に書いたときだけ警告に出す
