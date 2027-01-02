# 改修のルール

このツールの目的は、検索、呼び出し元、影響範囲、CRUD 表、列の使われ方の表で、調べ漏れを出さないことです。ここには、これまでのレビューとリファクタリング（[REVIEWS.md](REVIEWS.md)）で、守らないと漏れや食い違いが出たことを書きます。ここに書いていない書き方はまわりの既存のコードに合わせます。

## 調べ漏れは警告か注記に出す

- 読めない書き方、1 つに決められない型や値、上限で打ち切ったものは、結果から落とすだけにせず、読み込みの警告（`MapperScanner` などが `warnings` に足す）か、画面の注記（「ここに入っていません」、API の `truncated`、`${...}` の値の `open`）に出す
- 文の「注意」に書く漏れは、「列は入っていません」「入っていないことがあります」のように書き、テーブルの名前が分かれば書く。`search.Unread` がこの言葉と名前を探して、検索に一致しなかった文を「条件に合うかもしれない文」に数える。注意が詳細にしか出ないと、検索で外れた文の漏れに気づけない
- 件数の上限（`MAX_HITS`、`MAX_IMPACT_STATEMENTS` など）を足すときは、打ち切ったことが分かる値（`truncated` や全体の数）も API で返し、画面に出す
- SQL を読む処理の中で気づけない漏れは、読み込みの最後に `javasrc.Leftovers` が見つける。SQL の形をした文字列と、データベースのライブラリのメソッドの呼び出しをソースから集めて、文の SQL と `javasrc.Ledger`（読んだ SQL と、警告に出した所の控え）にあるものを引き、残りを警告に出す。SQL を読む処理を足すときは、読んだ SQL を `Ledger.sql` に、読まないと決めた所を `Ledger.place` に渡し、警告に書く場所は `Ledger.places` で作る。読めなかった値を `Ledger.sql` に渡すと、その SQL が警告から消える。同じ SQL を 2 か所に書いたときに片方だけを読めたことが分かるように、`ExprEvaluator` が値を読んだ文字列の場所を `Ledger.seen` に控える。`ExprEvaluator` を通さずに文字列のリテラルを読む処理（アノテーションを除く）を足すときは、`Ledger.seen` も呼ぶ
- 型が 1 つに決まらないときは、候補をすべて返すほうを選ぶ。誤った候補は画面で見て外せるが、漏れには気づけない。ただし、名指しの import がほかの型を指しているときのように、Java の規則で決まる候補は外す
- JavaParser は、想定していない値を渡すと `RuntimeException` ではなく `AssertionError` を投げる。1 か所の例外で読み込み全体が止まらないように、ソースを読む処理は `RuntimeException | StackOverflowError | AssertionError` を捕まえ、読めなかった所を警告に出す

## 同じ知識は 1 か所に書く

同じことを複数の場所に書くと、直すときに一部だけが変わり、場所によって結果が食い違います。次の表の知識は置き場所だけに書き、ほかの所からはそれを使います。

| 知識 | 置き場所 |
|---|---|
| ソースに書いた型の単純名を、import とパッケージから、パッケージ付きの名前にする | `javasrc.Imports`。`CompilationUnit.getImports()` を直接読まない |
| 変数と式の型の推定（宣言、`var`、`getBean(UserMapper.class)` や `<T> T bean(Class<T> type)` のような、引数に渡したクラスの型を返すメソッド、`<T> T getAopProxy(T invoker)` のような、渡した値の型を返すメソッド、`holder.new Inner()` の内部クラス） | `javasrc.Declarations`。呼び出し元の検索と呼び出しの木の両方から使う。`EntityManager` や `JdbcTemplate` のように SQL を実行する相手の型は、`withReceivers` を呼んで、宣言の見えないメソッドに渡したクラス、型変数の上限、パターンの変数も調べる |
| ほかのファイルに書いた型の、メソッドの戻り値、フィールド、レコードの成分の型（型引数を含む） | `javasrc.MemberTypes`。`Declarations` が使う。構文木を残さずに型の名前だけを覚えるので、多くのファイルから引いてよい |
| 引数の数の同じオーバーロードを、渡した値の型で絞る。コンストラクターは可変長の引数を取るものも含めて選ぶ | `javasrc.Overloads`。`Declarations` と `MemberTypes` の両方から使う |
| フィールドに入れて、あとで呼ぶ関数（ラムダ、メソッド参照、無名クラス）が、どのフィールドかどのメソッドの引数に入るか | `javasrc.Callbacks`。引数からフィールドへのつながりは `CallGraph.resolveFunctions` がたどる |
| 数と文字のリテラルを文字列につないだときの形（`10L` は `10`、`1e3` は `1000.0`） | `javasrc.Numbers`。`${...}` の値と、アノテーションと Provider の SQL の両方から使う |
| 要素を並べて書いたリストと配列（`List.of(...)`、`new String[] {...}`、フィールドに入れたもの）の要素と、あとから要素を変えるかの判定 | `javasrc.Elements`。`${...}` の値と Provider の SQL の両方から使う |
| Map、リスト、キュー、`Optional`、`Supplier` から取り出す文字列の値（`SQLS.get(key)`、`sqls.forEach(sql -> ...)` のラムダの引数、`orElse`） | `javasrc.HeldValues`。どれを取り出すか決まらなければ、入れた値のすべてを分かれ道の側にする。番号で 1 つに決めてよいのは並び順の変わらない `HeldValues.Ordered` のリストだけ |
| メソッド参照（`sqls.forEach(dao::run)`、`map(Sqls::wrap)`、`Consumer<String> run = dao::run`）に渡る値 | `javasrc.HeldValues.asCall` で、同じ所に書いたラムダの中の呼び出しにしてから読む。JDBC の呼び出し、引数で渡す SQL、`map` のどれからも使う |
| ラムダかメソッド参照を、変数、メソッドの引数、`run::accept`、`andThen` に渡してから呼ぶときの値 | `javasrc.GivenValues`。読まない渡し方を見つけたら `open` にして、値の分からないものも渡ることにする |
| 入れ子のリスト、Map の値のリスト、2 次元の配列の、内側のリストをあとから変える所（`all.get(0).set(0, "...")`、`for (List<String> x : all) x.add("...")`） | `javasrc.InnerLists`。外側のリストの要素の式は `HeldValues.items` |
| リストを返す式の分かれ道（条件演算子、ラムダとメソッドの `return`） | `javasrc.ExprEvaluator.oneList`。要素を選ぶ分かれ道の名前には `chosenLists()` を足す。足さないと、片方のリストで読んだ番号を、もう片方のリストでは読まない |
| ループの何回めかと、変数が空かで決まる条件（`if (i > 0)`、`if (!first)`、`if (it.hasNext())`、`if (sb.length() > 0)`）、使ったあとに入れ直すか足す変数（`sb.append(sep); sep = " AND ";`、`exec(t); t += "x";`）の 1 回めの値 | `javasrc.Loops`。要素の数だけ繰り返すのは `ExprEvaluator.eachTime`。決まらない条件は通るものとして読む |
| メソッドの引数に渡した値（可変長の引数、リストと配列の要素を含む） | `javasrc.ExprEvaluator.bind`。引数の番号と渡した値の番号は、可変長の引数があると一致しないので、`getParameter(i)` を直接使わない |
| `String.format` と `formatted` の書式（`%1$s`、`%-5s`、はじめの引数の `Locale`） | `javasrc.Formats`。`${...}` の値、Provider の SQL、文の id のどれからも使う |
| enum の定数のフィールドに入る値を書いた式（`Sort.NAME.column`、`Sort.NAME.getColumn()`） | `javasrc.EnumFields`。`${...}` の値と Provider の SQL の両方から使う |
| 継承するだけで文を作るライブラリ（MyBatis-Plus など） | `javasrc.Library`。ライブラリを足すときは 1 行足す |
| MyBatis-Plus がエンティティから作るテーブル名と列の名前（`@TableId`、`@TableField`、`@TableLogic`、`@Version`） | 規則は `javasrc.MybatisPlusTables`、設定ファイルの読み取りは `core.MybatisPlusConfig` |
| MyBatis-Plus の BaseMapper が作るメソッドと、その SQL | `javasrc.MybatisPlusMethods`。`javasrc.Library` の MyBatis-Plus の行も、ここのメソッドの名前を使う。サービス（`IService`、`ServiceImpl`）と `Db` のメソッドが使う mapper のメソッドも `SERVICE_METHODS` に、Wrapper を組み立てて実行するメソッド（`list`、`one` など）が使う mapper のメソッドは `CHAIN_ENDS` に書く |
| MyBatis-Plus の Wrapper に足した条件、並べ替え、更新の列 | `javasrc.WrapperColumns`。その列を付けた SQL は `MybatisPlusMethods.wrapperSqls` で作る。Wrapper に書いた SQL のテーブルを、文に関係なく集める警告と注記は `javasrc.WrapperSql` |
| JPA のエンティティのクラスとフィールドを、テーブルと列の名前にする（`@Table`、`@Column`、Spring Boot の命名の規則） | `javasrc.JpaEntities`。JPQL の書き換えと、メソッド名から作るクエリの両方から使う。Spring Data JDBC と R2DBC のエンティティ（Spring Data Relational の規則、集約の中のエンティティ）も `JpaEntities.relational` で読む |
| Hibernate がエンティティのテーブルにいつも付ける条件（`@SQLRestriction`、`@SoftDelete`、継承の子を見分ける列） | `javasrc.JpaEntities.condition`。JPQL の書き換えと、受け継ぐメソッドの SQL の両方から使う |
| 関連の外部キーの列と、その参照先の列（`@JoinColumn`、`@JoinColumns`、`referencedColumnName`、`@JoinTable`） | `javasrc.JpaEntities.foreignKey` と `JoinTable`。複合の外部キーでは 2 つ以上になるので、`Field.column` の 1 列だけで結合の条件を作らない |
| Spring Data のリポジトリがどのストア（JPA、JDBC、R2DBC、MongoDB など）のものか | `javasrc.SpringDataStores`。ストアのパッケージやインターフェースを足すときは、ここに足す |
| Spring Data のリポジトリが受け継ぐメソッド（`save`、`findById` など）と、その SQL | `javasrc.SpringDataMethods`。インターフェースを足すときは 1 行足す |
| `EntityManager` と Hibernate の `Session` の、エンティティを渡して読み書きするメソッド（`find`、`persist` など）と、渡したエンティティの型 | `javasrc.EntityOperations`。実行する SQL は `SpringDataMethods.operation` で、受け継ぐメソッドの SQL から選ぶ。渡した型がインターフェースのときのエンティティの候補は `JpaEntities.implementations` |
| `SimpleJdbcInsert` と `SimpleJdbcCall` に渡したテーブル、列、プロシージャの名前の式 | `javasrc.SimpleJdbc` |
| ほかのファイルに書いた `EntityManager` や `JdbcTemplate` を使うファイル（親クラスのフィールド、ほかのクラスのメソッドの戻り値）を、構文解析の前に選ぶ | `javasrc.Inheritors`。JPA と JDBC の読み取りで使う。ファイルにライブラリの名前があるかだけで選ぶと、使う側のファイルが漏れる |
| `JdbcTemplate` のほかの、SQL の文字列を受け取るライブラリの型とメソッド（`SqlUpdate`、`QueryRunner` など） | `javasrc.SqlReceivers` |
| `SqlUpdate` や `StoredProcedure` などの、文を実行するメソッド（`update`、`execute` など）と、それを呼ぶ所がどの文のオブジェクトを使うか | `javasrc.SqlObjectCalls` |
| 自分のクラスのメソッドの呼び出しで、子クラスがオーバーライドしたメソッドのうち実行時に動くかもしれないもの | SQL の文字列を返すメソッドと、SQL を足すメソッドは `javasrc.ExprEvaluator.withOverriders`（this のクラスが決まっている Provider では使わない）。`SqlUpdate` などを返すメソッドは `javasrc.SqlObjectCalls.makersOf`。どちらも、メソッドがオーバーライドかどうか（引数の型、package-private、ローカルクラス、無名クラス、enum の定数）は `javasrc.Overrides` で判定し、子クラスのファイルは `javasrc.Inheritors.subclassFiles` で探す |
| 宣言のあとで値の変わる、String と StringBuilder のフィールドの値（ほかのメソッドとコンストラクターで入れる値、`super(...)` と `this(...)` と `new` で渡す引数） | `javasrc.FieldValues`。同じ引数の数のコンストラクターは `Overloads` で絞る。値を変える式かどうかは `ExprEvaluator.changes` で決め、フィールドは `this.x` の形の名前で、同じ名前のローカル変数と分ける。ほかのオブジェクトのメソッドの呼び出しは `ExprEvaluator.ofInstance` で読む。時間がかかるので、`readInstances` を呼んだ読み取り（JDBC、JPA、Provider）だけで使う |
| `StringBuilder` の途中を書き換える位置（`sb.insert(sb.indexOf("where"), ...)` など）と、中身を読めない書き方で変えている所 | `javasrc.ExprEvaluator` の `index` と `unread`。ほかの変数やメソッドに渡して中身を変えるかは `leaks`、フィールドは `noteUnreadField` で調べる。消す書き換えを足すときは、消さない側も読むように `loses` と `mayNotRun` の判定を通す。読めなかった所は `takeUnread` で受け取って文の注意に足す。注意の始まりの文は `model.SqlStatement.UNREAD_BUILDER_NOTE` で、`search.Unread` もこれを使う |
| 作ってから使うまでに、ほかのオブジェクトのフィールドを変える式（`q.setSql("...")`、`q.sql = "..."`、`new Q().from("a").where("b")`、オブジェクトを渡したメソッドの中の式） | 集めるのは `javasrc.ExprEvaluator.uses`、動く順に当てはめるのは `javasrc.FieldValues.run`。後ろの式から読み、値を入れ直す式に着いたら前は読まない（前から読むと、後ろの値に隠れた分かれ道の側も読んだことになり、その値が漏れる）。すべて読めたと分かるとき（`Instance.traced`）だけ、ほかのメソッドが入れる値を候補から外す |
| 引数で受け取った SQL を `super(ds, sql)` で親クラスに渡すコンストラクターの、SQL の引数の番号（引数の数の同じコンストラクターが 2 つ以上あれば、2 つ以上になる） | `javasrc.MemberTypes.sqlParameters` |
| Wrapper に足した条件を、自分で書いた SQL の `${ew.customSqlSegment}` などに入れる | `javasrc.WrapperColumns` の `Segment` |
| `Db`、`SimpleQuery`、ActiveRecord のように、mapper を通さずにエンティティの文を実行する MyBatis-Plus のメソッド | `javasrc.DirectEntities`。エンティティは `javasrc.LibraryMappers` の `entities` と `directEntities` で探す |
| 文字列の形から、SQL か、その一部らしいかを見分ける正規表現と、書いてあるテーブルの名前 | `sql.SqlShape`。データベースのコマンドは書き方を 1 つずつ足さずに、始まりの語と後ろの語から `command` で見分ける。`Leftovers` と、テーブルの名前を変える分かれ道を選ぶ `ExprEvaluator.combineNames` が使う |
| `execute` や `update` のように、データベースを使わない型にも多い名前の呼び出しが、SQL を渡しているかもしれないか | `javasrc.LooseCalls` |
| SHOW、EXPLAIN、VACUUM、COPY などの、ふつうの SELECT と DML と DDL のほかの文のテーブルと、テーブルを使わない接続の設定の文（`SET`、`COMMIT`） | `sql.TableCommands`。`SqlAnalyzer` と `JdbcQueryReader` の両方から使う |
| エンティティとクエリの結果を読むときのロックの種類（`LockModeType`、`LockMode`、`LockOptions`、`@Lock`、ヒント、orm.xml の `lock-mode`） | `javasrc.LockModes` |
| INSERT と UPDATE で書かない列（`@Generated`、`@TenantId`、`@NaturalId` など） | `javasrc.JpaEntities` の `put` と `generated`。Hibernate の `EntityMetamodel` と `PropertyBinder` に合わせる |
| エンティティグラフに書いた関連 | `javasrc.EntityGraphs`。関連を読む JPQL にして、`JpaQueryReader` が文の SQL に足す |
| Hibernate Envers の履歴のテーブルと列 | `javasrc.JpaEntities.audit`。書き込む SQL は `SpringDataMethods.audits` |
| 主キーの値を作るテーブルと、エンティティに書いた SQL（`@SQLInsert`、`@Loader` など） | `javasrc.JpaEntities` の `idTable` と `customSql` |
| `new SearchForm("name")` のように、コンストラクターとレコードの成分に渡した値が入るフィールド | `javasrc.ConstructorValues`。`${...}` の値で使う。SQL を組み立てるオブジェクトのフィールドは `FieldValues` が読む |
| `<bind>` の value の式を、つないだ項と条件演算子の両側に分ける | `javasrc.BindExpressions` |
| フレームワークが呼ぶメソッド（影響範囲の入口） | `javasrc.CallGraph`。アノテーションは `LISTENERS` などの集合に、型とメソッドの名前で見分けるものは `FRAMEWORK_METHODS` に 1 行足す |
| 入れ子の深いソースを読むためのスタックの大きさ | `javasrc.DeepStack`。ソースを読む入口の `MapperScanner.load` と `CallGraph.build` を、この中で動かす |
| データベースを使うが、SQL を読まないライブラリ（jOOQ、Doma など） | `javasrc.UnreadLibrary`。ライブラリを足すときは 1 行足し、読めるようにしたら消す |
| SQL の全体か一部を引数で受け取って実行するメソッドと、それを呼ぶ所で渡す値 | `javasrc.PassedSql`。`JdbcQueryReader` と `JpaQueryReader` の両方から使う。オーバーライドしたメソッドが渡した SQL を使わないときの呼び出し元は `linkOthers` で足す |
| 共通の DAO（`class BaseDao<T>`）の `T` に、子クラスと変数の宣言で書いた型 | `javasrc.TypeBindings` |
| 設定ファイルから入れる値（`@Value`、`@ConfigurationProperties`、`getProperty`、Spring の XML の `property` と `constructor-arg`）が、どのフィールド、引数、式に入るか | `javasrc.InjectedSettings`。`${...}` の値（`VariableTracer`）と SQL の文字列（`ExprEvaluator`）の両方から使う。設定ファイルの中身は `core.SettingValues` が引く |
| YAML の設定ファイルを `a.b.c` の形のキーにして読む | `core.YamlFile` |
| JPQL を SQL に書き換える | `javasrc.Jpql`。メソッド名から作るクエリ（`javasrc.DerivedQuery`）も、JPQL にしてからここで書き換える |
| ライブラリの型と、SQL の見つからない呼び出しの警告の文 | `core.LibraryReport` |
| `${...}` に呼び出し元が渡す値を入れた SQL のテーブルと列 | `core.MapperScanner.valueSqls`。読み込みで構文解析して文の解析の結果に足すので、検索の条件、CRUD 表、列の使われ方の表、条件を組み立てる画面の候補はその結果を使う。表示や検索のときに名前の `${...}` を値に置き換えない |
| 「テーブル.列」の名前を、テーブルと列に分ける（`${...}` の中の「.」では分けない） | `model.SqlAnalysis.columnDot`。画面は `app.js` の `columnDot` に同じ決まりを書く |
| 警告に出した呼び出しに渡している変数と定数（宣言の行を、SQL らしい文字列の警告にも出さないために使う） | `javasrc.WarnedNames` |
| 書き出すファイルの先頭に書く、検索の条件と、結果に影響する設定 | `export.ExportHead.of`。検索の指定や読み込みの設定を足したら、ここにも足す |
| 画面の「ここに入っていません」の注記で数えるもの | `search.Gaps` |
| 絞り込みの条件の名前（`table:`、`cond:` など） | `search.SearchQuery`。サーバーが画面のページに埋め込み、`app.js` は `SYNTAX` から読む。検索欄の語が条件かどうかを見分けるための名前の一覧を、`app.js` に書かない（条件ごとの表示の文言は `app.js` に書く） |
| 文の書き方（`MyBatis XML`、`JPA` など）と、「書き方」のボタンでのまとめ方 | `model.SqlStatement.Source` と `SourceGroup`。サーバーが画面のページに埋め込み、`app.js` は `SYNTAX.sourceGroups` から読む |
| CSV の 1 行（引用符、改行、数式として扱われる文字の対策） | `export.Csv.row` |
| 出力するファイルの形式（CSV、JSON、Markdown、HTML）と、その中の書き方 | 形式は `export.ExportFormat`、先頭に書く条件と注記は `export.ExportHead`、文の一覧は `export.StatementExport`、行と列だけの表は `export.Sheet`。表を足すときは `Sheet` を作れば、どの形式でも出力できる。値を HTML と Markdown に書くときは、`Html.text` か `Markdown.text` を通す |

## 呼び出しと値を読む処理は 3 つある

Java のソースから呼び出しと `${...}` の値を読む処理は、使う所ごとに 3 つに分かれています。型の決め方や読める書き方を 1 つの処理で直したら、ほかの処理でも同じ書き方を試し、それぞれの処理を確かめるテストを書きます。

| クラス | 使う所 |
|---|---|
| `CallerFinder` | 文の呼び出し元。詳細の「呼び出し元」と、`called:` の絞り込み |
| `CallGraph` | 呼び出しの木。影響範囲と呼び出しの流れと、呼び出し元の検索で見つからなかった呼び出し |
| `VariableTracer`、`ExprEvaluator` | `${...}` に入る値。呼び出し元の式と定数から読む |

JPA の `EntityManager` の `createQuery` などを呼んだ場所は `JpaQueryReader` が、JDBC の `prepareStatement` や `JdbcTemplate` の `query` などを呼んだ場所は `JdbcQueryReader` が読み、その文の呼び出し元に足します。この文の namespace は呼んだクラスで mapper ではないので、`CallerFinder` には渡しません。

## サーバーと画面

- 呼び出しが文を呼ぶとは限らない印（`model.Caller` の `NAMESPACE_UNKNOWN` など）を足すときは、`app.js` の `IMPACT_NOTES` に説明も足す
- `WebServer` には HTTP の受け付けと API の振り分けだけを書く。JSON の組み立ては `GraphJson`（呼び出しの木と `${...}` の値）と `ImpactJson`（影響範囲）に、呼び出しの木の作り置きは `CallGraphCache` に書く
- API は `/api/` の下に足す。`WebServer` は `/api/` の下の要求を振り分ける前に、合言葉（X-Token ヘッダー）と Host を確かめる。API ごとに確かめる処理は書かない
- ファイルの中身を返す API は読み込みで読んだファイルだけを返す（README の「安全のための作り」）
- `app.js` はビルドの手順を通さずにそのまま配る。いまは ES2020 までの書き方だけを使っているので、それより新しい書き方（`Object.hasOwn`、`??=`、`Array.prototype.at` など）は使わない。CI は acorn で ES2020 の構文として読めるかを確かめる（`Object.hasOwn` のようなメソッドは確かめられない）

## Java

- jar に含めるライブラリを足すか、バージョンを上げるときは、`src/main/resources/META-INF/licenses/THIRD-PARTY.txt` も直す（`ThirdPartyTest` がバージョンを確かめる）
- JDK 17 でビルドする（`pom.xml` の `maven.compiler.release`。CI は Java 17 と 21 でビルドしてテストする）。Java 18 以降の書き方（switch のパターンマッチングなど）は使えない
- `Boot.java` は、古い Java で起動したときに案内を出すため、Java 8 でコンパイルする。Java 9 以降の API を使わない（`BootClassVersionTest` がクラスファイルのバージョンを確かめる）
- `build.bat`、`start.bat`、`cli.bat`、`stop.bat` は、どれも `:pick` の同じ手順で Java のバージョンを調べる。1 つを直したら 4 つとも直す

## テスト

- 呼び出し元、型の決め方、`${...}` の値の読み方を変えたら、`@TempDir` に小さな Java と XML を書いて `MapperScanner.load` で読み込むテストを足す（例: `ImportPrecedenceTest`）。呼び出しの木も変わるときは、`CallGraph.build` の結果も確かめる
- SQL の展開を変えたら、実際の MyBatis で組み立てた SQL と比べるテスト（`RealMyBatisTest`、`MyBatisCompatTest`）で確かめる
- `samples/` は、画面で動作を確かめるためのサンプルの mapper と Java のコード。`samples/README.md` に書いた件数と経路は、`SamplesTest` でも確かめる。サンプルを足したときや結果が変わったときは、README とテストの両方を直す

- SQL の値の書き方（`ExprEvaluator`、`HeldValues` など）を読めるようにしたら、`src/test/resources/combinations/values.txt` に 1 行足す。SQL を渡すメソッドを足したら `calls.txt` に 1 行足す。`CombinationTest` が、すべての組み合わせで文になることと、読めない書き方が警告に出ることを確かめる

## コメントと文言

- コメント、警告、画面の文言は日本語で書く。機能の呼び名は README に合わせる（SQL の一覧、呼び出し元、影響範囲、CRUD 表、列の使われ方の表）
- メソッドを足したり動かしたりしたら、ドキュメントのコメントがそのメソッドの真上にあるかを確かめる。前のメソッドのコメントが新しく足したメソッドの上に残った例がある
