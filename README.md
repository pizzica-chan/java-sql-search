# Java SQL Search

フォルダの下にある Java のプロジェクトから、MyBatis の mapper（XML とアノテーション）、JPA と Spring Data のリポジトリ、JDBC と JdbcTemplate に渡した SQL を読み込み、各文（select / insert / update / delete）を SQL に展開して、SQL の内容で検索する Windows 向けのアプリです。展開した SQL を構文解析して、文が使うテーブルと、テーブルに対する操作（作る・読む・更新する・削除する）も表示します。画面はブラウザに表示します。

## できること

- フォルダの下の mapper XML（ルート要素が `<mapper>` のファイル）と、MyBatis のアノテーションで SQL を書いた Java のソースを読み込む
- 動的 SQL のすべての分岐を残して SQL に展開し、どの部分がどんなときに SQL に入るかを、色と「name != null のとき」のような札で示す
- 展開した SQL を構文解析し、文が使うテーブルと操作（C / R / U / D）、参照する列と、列を書いた句（WHERE や JOIN など）を取り出す
- テーブルごとに、そのテーブルを作る・読む・更新する・削除する文の数を表にする（CRUD 表）
- 列ごとに、その列を WHERE・JOIN・SELECT などのどこで使う文が何件あるかを表にする
- `update:users` や `cond:users.email` のような条件で、構文解析の結果から文を絞り込む。条件は画面で選んで作ることもできる
- 元の XML や Java の記述を、ファイルの行番号付きで表示する。読み込んだファイルを左端に一覧にし（SQL を書いたファイルは印で見分けられる）、ファイルの全体も表示する
- 文を呼び出している Java のコードを探し、呼び出しの見つからない文を絞り込む。呼び出し元を API やスケジュールなどの入口までさかのぼり、影響範囲を表示する。呼び出し元のソースを画面に表示し、語が出てくる行やメソッドの定義をたどれる。文から入口まで、経路の上のメソッドのコードを順に並べて読める
- SQL に残った `${...}` に入る値を、呼び出し元のソースから読み取って表示する。呼び出し元が引数をそのまま渡しているときは、さらに上の呼び出し元へさかのぼる
- 検索結果、CRUD 表、列の使われ方の表、影響範囲を、CSV、JSON、Markdown、HTML のファイルに出力する（[ファイルに出力](#ファイルに出力)）
- Spring Data JPA のリポジトリの `@Query`、メソッド名から作るクエリ、`save` などの受け継ぐメソッド、名前付きクエリも、テーブルと列の名前の SQL にして同じように扱う（[対応する JPA の書き方](#対応する-jpa-の書き方)）。Spring Data JDBC と R2DBC のリポジトリも読む（[Spring Data JDBC と R2DBC](#spring-data-jdbc-と-r2dbc)）
- JDBC の `prepareStatement` や Spring の `JdbcTemplate` に渡した SQL も、文にして同じように扱う（[対応する JDBC の書き方](#対応する-jdbc-の書き方)）

## 対応する MyBatis の書き方

### mapper XML

| 書き方 | 扱い |
|---|---|
| `<include>` | 参照先の `<sql>` に置き換える。別の mapper の `<sql>`、入れ子の include、`<property>` による `${...}` の置き換えにも対応する。`${...}` は MyBatis と同じく、参照先の中の要素の属性（`<trim prefix="${kw}">` や `<foreach open="${open}">` など）でも置き換える。入れ子の include の refid も MyBatis と同じく文のある mapper の namespace で探す。参照元の `<sql>` の namespace でしか見つからないときは、SQL を表示したうえで警告する（MyBatis では実行するとエラーになる） |
| `<if>`、`<choose>` / `<when>` / `<otherwise>` | すべての分岐を残す。`<choose>` の外に書いた `<when>` と `<otherwise>` は mapper XML では警告する（MyBatis は mapper XML を DTD で検証するので、実行するとエラーになる）。`<script>` の中では MyBatis と同じく、`<when>` を `<if>` と同じに扱う |
| `<where>`、`<set>`、`<trim>` | `<where>` は先頭の `AND` / `OR` を、`<set>` は先頭と末尾の `,` を、`<trim>` は `prefixOverrides` と `suffixOverrides` に書いたものを、MyBatis と同じ規則で取り除く。`AND(` のように後ろに空白の無い `AND` は MyBatis でも取り除かれないので、警告する。MyBatis はこの中の部品（テキストや `<if>` の中身）を空白を入れずにつなげるので、`<if test="a">x = 1</if><if test="b">AND y = 2</if>` は `x = 1AND y = 2` になる。このように語がつながるところは、MyBatis と同じに展開して警告する |
| `<foreach>` | 中身を 1 回分だけ展開し、`open` と `close` を付ける |
| `<bind>`、`<selectKey>` | 条件と同じ札で表示する。`<selectKey>` の SQL も検索の対象にし、そのテーブルと列を文のテーブルと列に含める |
| `<![CDATA[ ]]>`、`&lt;` などの文字参照 | 元の文字に戻す |
| DOCTYPE で定義したエンティティ（`<!ENTITY cols "id, name">` の `&cols;`） | 定義した文字に置き換え、警告する。MyBatis 3.5.17 以降は置き換えずに取り除くので、実行する SQL ではこの部分が空になる。ほかのファイルを指すエンティティ（`SYSTEM` や `PUBLIC`）はファイルを読まずに空にして、別の文で警告する。コメントと CDATA の中の `&cols;` は置き換えないので、警告しない |
| `databaseId` | 同じ id の文を databaseId ごとに別の文として読む。include の参照先も、MyBatis と同じく、文と同じ databaseId の `<sql>`、databaseId の無い `<sql>` の順に選ぶ |
| `lang` 属性、`statementType="CALLABLE"` | 文の注意として表示する。JDBC の書き方の `{call proc(?)}` と `{? = call fn(?)}` も構文解析する。プロシージャの中で使うテーブルは分からない |
| ストアドプロシージャと、FROM や JOIN に書いた関数（`CALL p(?)`、`EXEC p ?`、`TABLE(f(?))`、`FROM f(?)`） | 呼んでいるプロシージャと関数の名前を、文の注意として表示する。その中で使うテーブルと列は分からない。配列や JSON、連番を行にする組み込みの関数（`unnest`、`json_table`、`generate_series` など）は、ほかのテーブルを読まないので表示しない |
| 上のどれでもない要素（`<b>` など） | 要素の中の文字だけを SQL に使い、警告する（MyBatis では実行するとエラーになる） |

### `${...}` の値

MyBatis と同じく、次の値で `${...}` を置き換えます。値の分からない `${...}` はそのまま残します。

- mybatis-config.xml の `<properties>`。子の `<property>` を読んだあと、`resource` か `url` で指定したファイルを読む。実行時のクラスパスは分からないので、ファイルは読み込むフォルダの中から、パスの末尾が一致するものを探す。別のモジュールにも同じ名前のファイルがあって 2 つ以上見つかったときは、先に見つけたファイルの値を `${...}` に入れて表示し、ほかのファイルの違う値を入れた SQL のテーブルと列も、テーブルと列の条件の検索、CRUD 表、列の使われ方の表に含める。2 つ以上見つかったことは警告に出す
- Spring Boot の application.properties と application.yml（application-dev.yml なども含む）の `mybatis.configuration-properties.*`。`configurationProperties` のような書き方の違いも Spring と同じく同じ名前として読む。YAML は入れ子のマップと、1 行か、字下げした続きの行に書いた値だけを読み、リストの中や、`|` で複数行に書いた値、`{ }` で 1 行に書いたマップは読まない（`mybatis.configuration-properties` をこれらの書き方で書いたときは警告に出す）
- Spring の XML の設定ファイルで、`SqlSessionFactoryBean` の `configurationProperties` に `<props>`、`<map>`、`<value>` で書いた値
- Spring で渡した値（上の 2 つ）と mybatis-config.xml の値で同じ名前があるときは、MyBatis と同じく Spring で渡した値を使う
- application.yml と application-prod.yml のように、設定ファイルや `---` で区切ったプロファイルによって値が違うときは、どの値を使うかは起動のしかたで決まる。`${...}` にはプロファイルの付かないファイルの値を入れて表示し、ほかの値を入れた SQL のテーブルと列も、テーブルと列の条件の検索、CRUD 表、列の使われ方の表に含める。値が違うことは警告に出す。SQL の文字の検索では表示した値だけを探す
- include の `<property>`
- `org.apache.ibatis.parsing.PropertyParser.enable-default-value` が `true` のときは、`${名前:既定値}` の既定値

### Java のアノテーション

`org.apache.ibatis.annotations` を import しているか、そのアノテーションを `@org.apache.ibatis.annotations.Select` のように完全な名前で書いた Java のソースを読みます。namespace はインターフェースの完全な名前、id はメソッド名になります。クラスの中に書いたインターフェースの namespace は、MyBatis と同じく `com.example.Outer$InnerMapper` のように `$` でつないだ名前になります。

| 書き方 | 扱い |
|---|---|
| `@Select` / `@Insert` / `@Update` / `@Delete` | 値の配列は MyBatis と同じく空白でつなぐ。文字列の連結、テキストブロック、同じクラスやほかのクラスの定数、static import した定数の値を使う |
| `<script>` で始まる値 | mapper XML と同じ動的 SQL として展開する。`<include>` は MyBatis では使えない（実行するとエラーになる）ので、参照先を展開して表示したうえで警告する |
| `databaseId`、`@Select.List` など | databaseId ごとに別の文として読む |
| `@SelectKey` | 条件と同じ札で表示する。`<selectKey>` と同じく、その SQL も検索とテーブルと列の対象にする |
| `@SelectProvider` などの Provider | Provider クラスのメソッドのソースから SQL を推定する（次の節） |

### Provider の SQL の推定

Provider のメソッドは実行しないで、ソースを読んで SQL を組み立てます。メソッドは MyBatis と同じく、`method` で指定した名前、指定が無ければ `provideSql`（Provider が `ProviderMethodResolver` を実装していれば mapper のメソッドと同じ名前）で、Provider の親クラスから受け継いだメソッドも含めて探します。`method` を指定せず `provideSql` も無いときは、mapper のメソッドと同じ名前のメソッドがあれば、そのメソッドから推定した SQL を表示し、MyBatis では実行するとエラーになることを「注意」に表示します。

- SQL ビルダー（`new SQL() {{ SELECT(...); FROM(...); }}` や `new SQL().SELECT(...).FROM(...)`）は、呼び出しを書いた順に集めて、MyBatis と同じ形の SQL にする
- 副問い合わせを別の `new SQL()` で組み立てて引数に渡した SQL も、MyBatis と同じ形にする（変数に入れてから渡したものを含む）。SQL ビルダーを引数に渡すメソッド（`addConditions(sql, p)` のような、共通の条件を足すメソッド）の中の呼び出しも、呼んだ位置に入れる。SQL ビルダーを返すメソッド（`SqlParts.base("users").WHERE(...)` の `base`）の中の呼び出しも、同じように入れる
- 文字列の組み立ては、`+` による連結、`+=`、`StringBuilder#append`、`StringJoiner#add`、`String.join`（`List.of` や `Arrays.asList` で並べた値を含む）、`list.stream().collect(Collectors.joining(...))`（途中の `map` を含む）、`addAll`、拡張 for 文、`String.format` と `formatted`（書式の `%s` と `%d`。`%1$s` のような引数の番号と、幅の指定を含む）、メソッドの戻り値を追う。メソッドに渡した値（`build("users")` の `"users"`）は、そのメソッドの引数の値として使う
- 追うメソッドは同じクラスと外側のクラス、親クラスのメソッド、static import したメソッド、`SqlUtils.where(...)` のように型の名前で呼ぶほかのクラスの static メソッド。変数に入れたオブジェクトのメソッド（`mapper.schema()`）は、変数の型のクラスのメソッドを読む。`new Mapper("users")` で作った所が分かれば、渡した値も使う。作ってから使うまでに呼んだメソッド（`query.setSql("...")`、`new Query().from("users").where("...")`）と、フィールドへの代入（`query.sql = "..."`）で入れる値も、動く順に読む。インターフェースの型の変数なら、実装したクラスのメソッドをすべて読む。`${...}` に入る値と文の id では、オブジェクトのメソッドを追わない。StringBuilder を渡したメソッド（`addConditions(sb)`）の中で足す文字列も、呼んだ位置に入れる。`insert`、`replace`、`delete`、`deleteCharAt`、`setLength`、`setCharAt` は、位置を数、`sb.length()`、`sb.indexOf("where")` などで書いていれば、その位置で書き換える。`if`、ループ、`switch`、`try` の中で文字列を消すときは、消した SQL と消さない SQL の両方を読む。`insert` の位置がテーブルの名前の途中になるときは、名前のすぐ後ろに入れた SQL として読む。`append(文字列, 開始, 終了)` の範囲が決まらないときは、文字列の全体を足した SQL として読む。どちらも文の「注意」に表示する。位置が決まらない書き換えは、SQL に入れずに文の「注意」に表示する。StringBuilder をほかの変数や配列に入れて（`StringBuilder x = sb`）足した文字列、メソッド参照（`list.forEach(sb::append)`）や可変長の引数（`where(StringBuilder... sb)`）で足した文字列も同じ。フィールドの StringBuilder には、コンストラクター、フィールドを使うメソッド、ほかのメソッドで足した文字列を入れ、ほかのメソッドで足す所は「注意」にも表示する。親クラスのメソッドの中で呼ぶ `table()` のようなメソッドは、Java と同じく、Provider に指定したクラスで上書きしたものを使う
- `if` の中で足す句もすべて含める。`if` と `else`（`else if` を含む）で別の句を足すときは、すべてつなげると文にならないので、分かれ道の側ごとに SQL を作り、そのすべてのテーブルと列を解析に含める。条件演算子（`条件 ? a : b`）、switch、2 つ以上の `return`、拡張 for 文の要素、`if` の中で変数に別の値を入れ直す書き方も、同じように側ごとに SQL を作る。どの側も 1 回は通るように作る。`"log_" + kind + "_" + period` のように、テーブルの名前が分かれ道で変わるときは、名前を変える側のすべての組み合わせと、テーブルごとにほかの分かれ道の側も作る（64 通りまで。残りがあれば「注意」に表示する）。enum の定数と Map の値も組み合わせるが、`kind.table` と `kind.column` のように、同じ変数から取り出す値は同じ定数のものにする。ループの中で名前の続きを足し続けるときは、2 回目から後ろでできる名前は読まず、「注意」に表示する。表示するのは、それぞれの分かれ道の最初の側（`return` では最後の `return`、入れ直しでは最後に入れた値）の SQL。64 通りまで作り、通っていない側が残ったときは「注意」に表示する
- `sb.setLength(0)` と `list.clear()` で空にしたものは、空にしたあとの文字列だけを使う。`sb.setLength(sb.length() - 2)` のように末尾を削る書き方も読む
- リストと配列では、`add` などで足した要素のほかに、`replaceAll` や `Arrays.fill` で置き換えた要素と、同じリストを入れた別の変数で足した要素も読む。リストをほかのメソッドに渡したときのように、ほかの要素が入るかもしれないときは、分かる要素に `${変数名}` を足して「注意」に表示する
- 引数の数が同じオーバーロードは、渡した値の型で選ぶ。型で 1 つに決まらないときは、`if` と `else` と同じように、メソッドごとに SQL を作る
- enum の定数の `name()` と `final` のフィールド（`Sort.NAME.column`、`Sort.NAME.getColumn()`）は、[`${...}` に入る値](#-に入る値)と同じ規則で値を読む。enum の定数を入れたローカル変数（`Sort sort = Sort.NAME;` の `sort.column`。`var` で宣言したものを含む）も読む。値を 1 つに決めるので、あとで別の値を入れる変数は `${式}` の形で残す
- メソッドの引数のように、ソースから値が決まらない部分は `${式}` の形で残す

### MyBatis-Plus の BaseMapper から受け継ぐメソッド

MyBatis-Plus の `BaseMapper` を継承した mapper の `selectById`、`insert`、`updateById` などは、MyBatis-Plus が起動時に SQL を作るので、ソースに SQL がありません。このツールは、型引数のエンティティのテーブルと列から MyBatis-Plus が実行する SQL を推定して、文にします。一覧では `source:mybatisplus`（`source:mp`）で絞り込めます。すべての mapper に同じメソッドが並ばないように、Java のコードに呼び出し元が見つかったものと、resultMap のネストした `select` で実行するものだけを一覧に出します。

| 書き方 | 扱い |
|---|---|
| テーブルの名前 | 下の「[警告](#警告)」に書いた規則で、`@TableName` か、クラス名と `table-prefix` から決める。テーブルを推定できないとき（`table-prefix` が設定ファイルによって違うときなど）は、文を作らない |
| 列の名前 | `@TableId` と `@TableField` の名前か、無ければフィールドの名前を `user_name` のように小文字とアンダースコアにした名前（`map-underscore-to-camel-case` が `false` なら、フィールドの名前のまま）。親クラスのフィールドも読む。`static` と `transient` のフィールドと、`@TableField(exist = false)` は列にしない。アノテーションの値は、定数とその連結（`@TableField(Cols.NAME)`）でも読む。`column-format` を設定したときは、列の名前が分からないので文を作らない |
| 主キー | `@TableId` を書いたフィールド。無ければ `id` という名前のフィールド。主キーの無いエンティティでは、`selectById` などの主キーで探すメソッドの文を作らない |
| `@TableField(select = false)` | SELECT の列に入れない |
| `@TableLogic` と `logic-delete-field` | 削除するメソッドは論理削除の列を更新する UPDATE にし、読む・更新する・削除するメソッドの条件に「論理削除されていない」条件を足す。値は `@TableLogic` の `value` と `delval`、`logic-delete-value` と `logic-not-delete-value` から読む |
| `@Version` | `updateById` と、エンティティを渡す `update` の条件に足す（`OptimisticLockerInnerInterceptor` を設定したときだけ付く条件なので、「注意」に書く） |
| `@TableName` の `excludeProperty`、`@TableField` の `insertStrategy` と `updateStrategy` | `excludeProperty` に書いたフィールドは列にしない。`FieldStrategy.NEVER` を書いた列は、INSERT か UPDATE の SET に入れない |
| `@TableField` の `fill` と `update` | 論理削除をする `deleteById` と `deleteByIds` では、`fill` で更新のときに値を入れる列も SET に入れる。`update = "%s + 1"` は `cnt = cnt + 1` にする |
| `@OrderBy` | `selectList` などの、主キーで探さない SELECT の ORDER BY に入れる。Wrapper で並べ替えを書くと付かないので、「注意」に書く |
| `ServiceImpl` の `baseMapper` と `getBaseMapper()` | 型引数の mapper の呼び出しとして、呼び出し元に出す |
| `IService` と `ServiceImpl` から受け継ぐメソッド | `userService.getById(id)` のように、サービスが受け継ぐメソッド（`getById`、`list`、`saveBatch` など）を呼んだ所を、実装のクラスの型引数の mapper の文（`selectById`、`selectList`、`insert` など）の呼び出し元にする。`IUserService` のようなインターフェースの型の変数、実装のクラスの中の `getById(id)` と `super.updateById(u)`、自前の共通の `BaseServiceImpl<M, T>` を挟んだクラスも同じにする。実装のクラスが同じメソッドを書き直したときは、そのメソッドの呼び出しにする。`lambdaQuery()` や `query()` で条件を組み立てて実行する呼び出しは、下の「Wrapper を組み立てて実行する呼び出し」と同じにする |
| Wrapper を組み立てて実行する呼び出し | `userService.lambdaQuery().eq(...).list()`、`ChainWrappers.lambdaQueryChain(userMapper).one()`、`new LambdaUpdateChainWrapper<>(userMapper).set(...).update()` のように、条件を組み立ててから最後のメソッドで実行する所を、組み立てを始めたサービスか mapper の文（`list` は `selectList`、`one` は `selectOne`、`count` は `selectCount`、`update` は `update`、`remove` は `delete` など）の呼び出し元にする。ローカル変数に入れた Wrapper も、その変数の初期値からたどる。共通の mapper の default メソッドが返す自前の `XxxChainWrapper`（`userMapper.lambda().exists()` など）は、そのクラスのメソッドの中で mapper のフィールドから呼ぶメソッドの文にする。組み立てた Wrapper をほかのメソッドに渡して実行するときは、「SQL の見つからない mapper の呼び出し」の警告に出す |
| mapper に書いたメソッド | XML かアノテーションに SQL を書いたメソッドは、その文を使う。`@Sharding` などを付けるために `User selectById(Long id);` と書き直しただけのメソッドは、MyBatis-Plus が作る文のままなので推定する |
| 自前の共通の mapper | `interface BaseMapperPlus<T, V> extends BaseMapper<T>` のように、型引数を持つ共通の mapper を間に挟んだ `interface UserMapper extends BaseMapperPlus<User, UserVo>` も、型引数からエンティティを決めて推定する。mybatis-plus-join の `MPJBaseMapper` を継承した mapper と、`interface BaseMapperX<T> extends MPJBaseMapper<T>` のような共通の mapper を挟んだ mapper も、`BaseMapper` を継承するので同じに推定する。共通の mapper に `selectList()` のような同じ名前の default メソッドを書いても、MyBatis-Plus が作る文はそのまま推定する |
| mapper を通さない呼び出し | `Db.save(user)`、`Db.lambdaQuery(User.class)`、`SimpleQuery.list(...)`、`l.forEach(Db::save)` と、`Model` を継承したエンティティの `user.insert()`（ActiveRecord）は、そのエンティティの mapper の文の呼び出し元にする。エンティティの mapper が無ければ、エンティティの名前を namespace にした文を作る |
| `${ew.customSqlSegment}`、`${ew.sqlSegment}`、`${ew.sqlSet}`、`${ew.sqlSelect}` | mapper に自分で書いた SQL のこれらの所に、呼び出し元で組み立てている Wrapper の条件、更新の列、選ぶ列を入れた SQL も読む。表示と対象は、下の `selectList` などと同じ |
| 共通の mapper の default メソッド | `selectVoById(id)` のように、共通の mapper の default メソッドの中から `selectById` などを呼ぶとき、default メソッドを呼んだ所を、それを呼んだ mapper の文の呼び出し元にする。default メソッドの中で `Db.saveBatch(list)` のように MyBatis-Plus の `Db` を呼ぶときは、`Db` のメソッドが使う mapper のメソッド（`saveBatch` なら `insert`）の呼び出し元にする |

Wrapper を受け取るメソッド（`selectList`、`update` など）では、呼び出し元で組み立てている Wrapper から、条件（`eq`、`like`、`and(w -> ...)` など）、並べ替え、`groupBy`、`select`、`set` の列を読み、その列を付けた SQL も検索、CRUD 表、列の使われ方の表の対象にします。読んだ SQL は、詳細の「Wrapper の条件」に呼び出し元ごとに表示します。行を押すと、「ソース」のタブでその呼び出しを表示します。`if` や真偽値の引数（`eq(name != null, User::getName, name)`）で付いたり付かなかったりする条件は、すべて付くものとします。変数に入れた Wrapper では、文を実行したあとに足した条件と、別の Wrapper を入れ直す前の条件を除きます。次の書き方を読みます。

- 引数に書いた式（`new LambdaQueryWrapper<User>().eq(User::getName, name)`、`Wrappers.lambdaQuery()`、`userService.lambdaQuery().eq(...).list()`）と、自前の Wrapper の `eqIfPresent` のようなメソッド
- 同じメソッドのローカル変数に入れて条件を足した Wrapper（ほかのクラスの static のメソッドに渡して足した条件を含む）と、`buildQueryWrapper(bo)` のような同じクラスのメソッドが返す Wrapper
- `userMapper.lambda().eq(...).voList()` のように、mapper から作る自前の Wrapper と、そこに書いた実行のメソッド
- 共通の mapper の `selectOne(User::getName, name)` のように、列を直接渡すメソッド
- `apply`、`inSql`、`having`、`setSql` などに書いた SQL（文字列と定数で決まるもの）。`apply(MyUtils.findInSet("tag_ids"), id)` のように関数で作る SQL は読めないが、渡している列の名前は入れる

引数で受け取った Wrapper は、そのメソッドを呼んでいる所を探して、渡している Wrapper を読みます（3 つ前の呼び出しまで）。「Wrapper の条件」には、渡している所を表示します。呼んでいる所が見つからないときと、`allEq(map)`、エンティティを渡した `new QueryWrapper<>(user)`、値の決まらない列の名前、`first` に書いた SQL（ヒントを除く）は読めません。渡している所の変数の型が分からず、ほかのクラスの同じ名前のメソッドかもしれないときは、エンティティにある列だけを読み、読み切れないものとします。読み切れない呼び出しがあれば、その場所を文の「注意」に表示し、「Wrapper の条件」の行に「読み切れない条件あり」と付けます。呼び出しの木で見つけた呼び出し元（影響範囲と同じ木から、読み込みのあとに足すもの）の Wrapper は読まないので、その数を「Wrapper の条件」に表示します。Map で渡す条件の列（`selectByMap` など）も文に入りません。値が null のフィールドの列を SQL から外すことも、文の「注意」に書きます。サービスから直接呼んだ `Db` のメソッド、`userMapper.lambda().eq(...).exists()` のように mapper から作る Wrapper のメソッドの呼び出し、`SqlInjector` で足したメソッド、MyBatis-Plus 以外のライブラリ（mybatis-plus-join など）が作る文は、まだ文にしません。これらは警告に出します。

## 対応する JPA の書き方

Spring Data JPA のリポジトリと、JPA の名前付きクエリも読み込みます。JPQL はエンティティのクラスとフィールドの名前で書くので、エンティティのアノテーションからテーブルと列の名前を読み、SQL に書き換えてから構文解析します。一覧では `source:jpa` で絞り込めます。namespace はリポジトリのインターフェースの完全な名前、id はメソッド名になるので、MyBatis の mapper と同じく呼び出し元を探せます。

| 書き方 | 扱い |
|---|---|
| `@Entity`、`@Table`、`@Column`、`@JoinColumn`、`@JoinTable` | テーブルと列の名前を読む。`@MappedSuperclass` と、継承の親クラスのフィールドも読む。`JOINED` の継承では、親のクラスに書いたフィールドを親のテーブルの列にし、そのテーブルを主キーで結合する。`@SecondaryTable` と `@Column(table = ...)` の列も同じく、そのテーブルの列にする。`JOINED` の親のエンティティを読むときは、子のエンティティのテーブルも外部結合で読む。`JOINED` の継承か `@SecondaryTable` のあるエンティティの DELETE では、親と子と二次のテーブルの行も削除するものとし、UPDATE では、列を書き換えるテーブルだけを更新するものとする。`TABLE_PER_CLASS` の親のエンティティでは、子のテーブルに置き換えた SQL も文に入れる（親が abstract なら親のテーブルは無いので、子のテーブルの SQL だけにする）。`@Embedded` と `@Embeddable` のフィールドは、埋め込んだエンティティの列にする。`@AttributeOverride` に書いた列の名前と、`@IdClass` の複合の主キーも読む。`insertable = false` と `updatable = false` の列は、`save` の INSERT と UPDATE に入れない。複合の外部キー（`@JoinColumns`）、`referencedColumnName`、`@MapsId`、子のエンティティの `@PrimaryKeyJoinColumn`（複合の `@PrimaryKeyJoinColumns` も）に書いた列でも結合する。外部キーの列の名前を書いていなければ、JPA の既定の「フィールド名_参照先の列」（参照先は `referencedColumnName` の列か、関連先の主キーの列）にする。`@Formula` の SQL は読まず、「注意」に表示する。エンティティを読むとすぐに読む関連（`fetch = FetchType.LAZY` を書かない `@ManyToOne` と `@OneToOne`、`FetchType.EAGER` を書いたコレクションなど）のテーブルは、JOIN していなければ文に入れず、「注意」に表示する。関連先のエンティティがすぐに読む関連と、埋め込みのクラスの中の関連も表示する。`@Transient` と `static` のフィールドは列にしない。JPA の規則と同じく、`@Id` を getter に書いたエンティティ（と `@Access(AccessType.PROPERTY)` のクラス）は、`getTitle()` や `isActive()` の getter のアノテーションで列を決める。Lombok が作る getter の列も読む。親クラスは、`@Id` を書いた所で決まる既定に従う。Spring Data の `AbstractPersistable` と `AbstractAuditable` を継承したときは、そのフィールドの列も入れる。データベースが値を作る `@GeneratedColumn` と `@Generated` の列は、INSERT と UPDATE に入れない。`@Subselect` のエンティティは、そこに書いた SQL のテーブルを読むだけのものにする |
| Hibernate の `@SQLRestriction`（`@Where`）、`@SoftDelete`、`@SQLDelete` と、1 つのテーブルにまとめる継承 | `@SQLRestriction` と `@SoftDelete` の条件と、子のエンティティを見分ける列（`@DiscriminatorColumn` の列。既定は `dtype`）の条件を、JPQL、メソッド名から作るクエリ、受け継ぐメソッドの SQL に足す。`@SoftDelete` のエンティティの削除は UPDATE にする。`@SQLDelete` の SQL は、`deleteById` や `deleteByName` のように 1 件ずつ削除するメソッドで使う。JPQL の `DELETE` と `deleteAllInBatch` では、Hibernate が `@SQLDelete` を使わないので DELETE のままにする。`@MappedSuperclass` に書いた `@SQLRestriction` と `@SQLDelete` も、Hibernate 6.6 が使わないので足さない。関連のフィールドに書いた `@SQLRestriction` と `@SQLJoinTableRestriction` は、その関連を結合するときの条件に足す。コレクションに書いた `@SoftDelete` は、中間のテーブルか要素のコレクションのテーブルの列として読み、行の削除を UPDATE にする。`@TenantId` の列の条件も足す。エンティティに書いた `@SQLInsert`、`@SQLUpdate`、`@SQLSelect`、`@Loader`（`@NamedNativeQuery` の SQL）は、INSERT、UPDATE、主キーで読む SELECT の代わりにする。同じテーブルの 2 つ目の `@SQLUpdate` と、`SINGLE_TABLE` と `TABLE_PER_CLASS` の親に書いて子を保存するときの `@SQLUpdate` は、Hibernate 6.6 が実行しないので、SQL には入れず、注意に書く。`@Filter`、`@JoinFormula`、`@AssociationOverride`、`@Any` などは読まず、「注意」に表示する |
| テーブルと列の名前を書かないとき | 読み込むフォルダに Spring Boot の設定ファイル（application.properties や application.yml）があれば、Spring Boot の既定の規則で `userName` を `user_name` にする。設定ファイルに `PhysicalNamingStrategyStandardImpl` を書いたときと、設定ファイルが無いときは、クラスとフィールドの名前のままにする。テーブルの名前をこの規則で決めたときは、どちらの規則を使ったかを「注意」に表示する |
| `@Query` の JPQL | エンティティをテーブルに、`u.name` のようなフィールドを列に書き換える。`u.department.name` のように関連をたどる式は、JPA の決まりのとおり、関連のテーブルを INNER JOIN でつなぐ（メソッドの名前から作るクエリでは LEFT JOIN でつなぐ。Spring Data JPA は、null にできる関連を LEFT JOIN でつなぐ）。`JOIN u.roles r` のような関連の JOIN は、`@JoinColumn` の列か、`@ManyToMany` の中間のテーブルでつなぐ。`mappedBy` を書かない `@OneToMany` に `@JoinColumn` を書いたときは、関連先のテーブルのその列でつなぐ。中間のテーブルの名前を書いていなければ、Spring Boot の規則では「テーブル_フィールド」（`owners_clubs`）、そうでなければ「テーブル_テーブル」にする。`JOIN FETCH` の `FETCH`、`SELECT new Dto(...)` のクラス名は取り除く。Hibernate で書ける埋め込みのフィールドの結合（`LEFT JOIN FETCH c.billing cb`）は取り除き、`cb.country` のような式は元のテーブルの列でつなぐ。`Order` のように JPQL のキーワードと同じ名前のエンティティも読む。値が 1 つの埋め込みのクラスと比べる式（`o.customer = ?1`）は、その列と比べる。`JOIN i.tags t` のような `@ElementCollection` の結合は、値のテーブルの結合にする。`TREAT(p AS Card).brand` は、書いた子のエンティティの列にする。`INSERT INTO` に `JOINED` の子のエンティティか `@SecondaryTable` のあるエンティティを書いたときは、列の入るテーブルごとに INSERT を分ける。`a.tags IS EMPTY`、`SIZE(a.tags)`、`t MEMBER OF a.tags` は、中間のテーブルか関連先のテーブルを読む副問い合わせにする。UPDATE と DELETE で関連をたどる式（`e.dept.name = 'x'`）も、関連先のテーブルを読む副問い合わせにする。どのテーブルか分からないときは、`IS EMPTY` を `IS NULL` に、`MEMBER OF` を `=` に書き換えて、「注意」に表示する。`DELETE` では、中間のテーブルと `@ElementCollection` の値のテーブルの行も削除するものとする。`like %:name%` のように Spring Data が値に % を付けて渡す書き方は、% を外して構文解析する |
| `@Query(nativeQuery = true)` と `@NativeQuery` | SQL をそのまま使う。Hibernate の `{h-schema}` は外す。`countQuery` に書いた SQL も、同じ文の SQL として検索とテーブルの対象にする |
| `#{#entityName}`、`:#{...}` | `#{#entityName}` はエンティティの名前（ネイティブの SQL ではテーブルの名前）に、SpEL の `:#{...}` と `?#{...}` は `?` にする |
| `findByEmailAndActiveTrue` のようなメソッド名 | Spring Data と同じ規則で JPQL にして、上と同じく書き換える。`find`、`read`、`get`、`query`、`search`、`stream`、`count`、`exists`、`delete`、`remove` で始まる名前と、`And`、`Or`、`Between`、`LessThan`、`Like`、`In`、`IsNull`、`True`、`IgnoreCase`、`OrderBy`、`First`、`Top10`、`Distinct` などを読む。Spring Data JPA 4 のベクトル検索の `Near` と `Within` は、`vector_distance` という関数の条件にする（実際の関数はデータベースで決まる） |
| `save`、`findById`、`findAll`、`deleteById` など、`JpaRepository` や `CrudRepository` から受け継ぐメソッド | エンティティのテーブルと列から、Spring Data JPA が実行する SQL を推定して文にする。`save` は INSERT と UPDATE、削除するメソッドは削除の前に読む SELECT も含め、多対多の関連の結合のテーブルにも書き込む。`@ElementCollection` の値のテーブル（`@CollectionTable` の名前か、既定の「エンティティ名_フィールド名」）は、`save` で書き込み、削除で削除し、`findById` や `findAll` で読む文に入れる。すべてのリポジトリに同じメソッドが並ばないように、Java のコードに呼び出し元が見つかったものだけを一覧に出す。`Repository` だけを継承して `findAll()` や `save` を書いたリポジトリでも、同じ SQL にする。Example、Specification、Querydsl で条件を渡す呼び出しの条件の列は入らない。Specification を渡す `update`（Spring Data JPA 4）は、主キーのほかのすべての列を更新する列の候補にする。Spring Data Envers の `findRevisions` などは、既定の名前の履歴のテーブル（「テーブル_AUD」と REVINFO）を読む文にする |
| エンティティグラフ（`@EntityGraph`、`@NamedEntityGraph`、`em.createEntityGraph`） | グラフに書いた関連のテーブルを LEFT JOIN で読む SQL も、文の解析に足す。関連が分からなければ「注意」に表示する。1 つのメソッドで 2 つ以上のグラフを作るときは、渡したクエリだけに足す。`@EntityGraph` に `value` と `attributePaths` の両方を書いたときは、Spring Data と同じく、その名前の `@NamedEntityGraph` があればそちらだけを使う |
| ロックの指定（`@Lock`、`em.find(..., LockModeType.PESSIMISTIC_WRITE)`、`setLockMode`、`byId(...).with(LockOptions.UPGRADE)`、`@NamedQuery` の `lockMode`、orm.xml の `lock-mode`、`org.hibernate.lockMode` のヒント） | 悲観的なロックなら、表示する SQL に `FOR UPDATE` を付ける。`FORCE_INCREMENT` なら、バージョンの列の UPDATE も足す。名前付きクエリを `createNamedQuery(...).setLockMode(...)` で実行する所は、SQL を変えずに注意に書く。ネイティブのクエリに `setLockMode` か `@Lock` で指定したものは、Hibernate で例外になるので、`FOR UPDATE` を付けずに注意に出す |
| UPDATE で書かない列 | `updatable = false` のほか、`@TenantId`、`@NaturalId`、`@Generated`、データベースの時刻で作る `@CurrentTimestamp` と `@CreationTimestamp(source = SourceType.DB)` の列は、Hibernate と同じく UPDATE に入れない。`@CreationTimestamp` の既定と Spring Data の `@CreatedDate` の列は、UPDATE でも今の値を書くので入れる。`@ColumnTransformer` の書く式は SQL に入れ、読む式は「注意」に表示する |
| Hibernate Envers（`@Audited`） | エンティティの書き込みと削除で、履歴のテーブル（`@AuditTable` の名前か「テーブル_AUD」）と REVINFO（か `@RevisionEntity` のテーブル）にも行を足すものとする。設定ファイルに書いた履歴のテーブルの接頭辞と接尾辞も使う |
| 主キーの値を作るテーブル（`@TableGenerator`、`GenerationType.TABLE`） | 保存する文に、そのテーブルを読み書きする SQL を足す。`@SequenceGenerator` のシーケンスはテーブルではないので入れない |
| 共通のリポジトリ（`@NoRepositoryBean` を付けた `BaseRepository<T, ID>` など） | そこに書いた `@Query` やメソッドの名前のクエリは、継承したリポジトリごとに、そのエンティティのクエリとして読む。これも呼び出し元が見つかったものだけを一覧に出す |
| リポジトリの部品（`UserRepositoryCustom` と、それを実装する `UserRepositoryImpl`） | 部品のインターフェースのメソッドは、メソッドの名前のクエリにしない。SQL は実装のクラスの `EntityManager` の呼び出しから読み、そのメソッドの呼び出しを「SQL の見つからない呼び出し」に数えない |
| `EntityManager` と Hibernate の `Session` の `createQuery`、`createNativeQuery`（Hibernate 6 の `createSelectionQuery`、`createMutationQuery`、`createNativeMutationQuery`、Spring の `HibernateTemplate` の `find`、`bulkUpdate` なども） | 渡した文字列を、Provider の SQL と同じ規則で読む（定数、連結、`StringBuilder` など）。`if` と `else` か、条件演算子で文字列が分かれるときは、分かれ道の側ごとに SQL を作り、そのすべてのテーブルと列を解析に含める。子クラスでオーバーライドしたメソッドが返す文字列も、分かれ道の側として読む。テストで Mockito の `anyString()` などを渡して置き換える式（`when(em.createNativeQuery(anyString()))`）は数えない。文の namespace は呼んだクラス、id は `byMail@42` のように「メソッドの名前@行」になり、呼んだメソッドが呼び出し元になる。`createNamedQuery` を呼んだ所は、その名前付きクエリの文の呼び出し元にする |
| `EntityManager` の `find`、`getReference`、`persist`、`merge`、`remove`、`refresh` と、Hibernate の `Session`、Spring の `HibernateTemplate` の `get`、`save`、`update`、`delete` など | SQL もクエリも書かないので、渡したエンティティのテーブルと列から、実行する SQL を推定する。文の namespace と id は `createQuery` などと同じ。エンティティは `User.class` か、渡した変数の型で決める。変数をインターフェースで書いていれば、それを実装するエンティティのすべての SQL を並べる（8 個まで）。`em.persist(b ? user : role)` のように渡す値が分かれるときも、候補のエンティティのすべての SQL を並べ、分からない候補があれば警告にも出す。親のエンティティの型で渡すときは、子のエンティティのテーブルと列も入れる。`EntityManager` は、親クラスのフィールドでも、`JpaUtil.em()` や `ctx.getBean(EntityManager.class)` のようにほかのクラスから受け取ったものでもよい。`em.find(entityClass, id)` のようにクラスの分からない `find` は、結果を受ける変数などの型で決める。共通の DAO（`class BaseDao<T>`）の `T` で受け取る値は、`extends BaseDao<User>` や `BaseDao<User> dao` のように `T` に書いた型をすべて探し、そのエンティティの SQL を並べる。見つからなければ、`<T extends User>` の `User` にする。`<T> void save(T value)` のようなメソッドの型引数など、エンティティが決まらない呼び出しは警告に出す |
| `@NamedQuery`、`@NamedNativeQuery` | `UserRepository.findByEmail` のように、リポジトリのメソッドに対応する名前のクエリは、そのメソッドの文として読む。対応するメソッドの無いクエリは、エンティティのクラスを namespace にした文として読む。いくつものアプリを 1 つのフォルダに置いて、同じ名前のエンティティや名前付きクエリがいくつもあるときは、リポジトリのエンティティか、クエリを書いたファイルに近いフォルダのエンティティのものにする |
| `@Procedure`、`@NamedStoredProcedureQuery`、`EntityManager` の `createStoredProcedureQuery` | ストアドプロシージャを呼ぶ文（`{call plus1inout(?)}`）にする。プロシージャの名前で検索できる。プロシージャの中で使うテーブルは分からない。`createNamedStoredProcedureQuery` を呼んだ所は、名前付きのストアドプロシージャの文の呼び出し元にする |
| `orm.xml` の `named-query`、`named-native-query`、`named-stored-procedure-query` | ルートの要素が `entity-mappings` の XML を、ファイルの名前にかかわらず読む。エンティティは、`entity` 要素の `class` か、名前の最後の「.」の前（`User.byCity` なら `User`）で決める。決まらないときは、名前の最後の「.」の前を namespace にした文として読む。リポジトリのメソッドとの対応は `@NamedQuery` と同じ |

次のものはまだ読みません。

- `JpaRepository<User, Long>` のように、Spring Data の型の変数から呼んだメソッド。リポジトリの型が分からないので、呼び出し元に出ない
- `cascade` を書いた関連のエンティティを、`save` や削除で一緒に書き込むこと
- 取り出したエンティティの値を変えるだけで、`save` や `merge` を呼ばずに実行される UPDATE。`findById` や `find` の呼び出し元で、エンティティの値を変えていないかを確かめる
- Criteria API で組み立てたクエリと、`EntityManager` に渡した値の分からない文字列。呼んでいる所を警告に出す
- `orm.xml` に書いたテーブルと列の対応（`table`、`column` など）。名前付きクエリは読む。`createNamedQuery` に渡した名前の名前付きクエリが見つからないときは、警告に出す

## Spring Data JDBC と R2DBC

Spring Data JDBC と Spring Data R2DBC のリポジトリも、JPA のリポジトリと同じように読み込みます。一覧では `source:datajdbc` と `source:r2dbc` で絞り込めます。MongoDB、Cassandra、Redis、Elasticsearch、LDAP など、SQL を使わないストアのリポジトリは読みません。

リポジトリがどのストアのものかは、次の順に決めます。

1. リポジトリのファイルの import（`org.springframework.data.mongodb` などは SQL を使わないストア）
2. 型引数のクラスが JPA のエンティティ（`@Entity`）なら JPA
3. リポジトリか、型引数のクラスのファイルの import（`org.springframework.data.r2dbc` なら R2DBC、`org.springframework.data.jdbc` と `org.springframework.data.relational` なら JDBC）
4. 継承したインターフェース（`MongoRepository`、`R2dbcRepository`、`ReactiveCrudRepository` など）
5. リポジトリのファイルのフォルダから上にたどった `pom.xml` と `build.gradle` に書いた依存（`spring-boot-starter-data-jdbc` など）

| 書き方 | 扱い |
|---|---|
| エンティティのクラス | Spring Data Relational の規則で読む。テーブルは `@Table`、無ければクラスの名前を `user_name` のようにした名前、列は `@Column`、無ければフィールドの名前を同じようにした名前にする。record のエンティティも読む。Immutables の `@Value.Immutable` か AutoValue の `@AutoValue` を付けたインターフェースと抽象クラスは、`String getModel();` のような抽象メソッドをプロパティにする。`@Transient` と `transient` と `static` のフィールドは列にしない |
| ほかのクラスの型のフィールドと、そのリストや Map | 集約の中のエンティティにして、そのクラスのテーブルに書き込む。親の主キーを入れる列は `@MappedCollection` の `idColumn`、無ければ親のテーブルの名前にする。リストと Map の位置の列は `keyColumn`、無ければ「親のテーブル_key」にする。3 段の深さまで読む |
| `@Embedded` のフィールドと、主キーのクラス（`@Id EmployeeId id`） | そのクラスのフィールドの列にする。`@Embedded` の `prefix` も付ける |
| `@Query` | いつもデータベースの SQL として読む。エンティティを返すときに Spring Data JDBC が別の SQL で読む、集約の中のエンティティのテーブルは、「注意」に表示する |
| `jdbc-named-queries.properties` の名前付きクエリ | 「エンティティのクラスの単純名.メソッド名」（`LegoSet.findOld`）のキーの SQL を、そのメソッドの文として読む。Spring Data JDBC だけが読むファイル |
| メソッドの名前のクエリ | JPA と同じ規則で SQL にする。Spring Data JDBC では、集約の中のエンティティのテーブルを読むか削除する SQL も入れる |
| `save`、`findById`、`deleteById` などの受け継ぐメソッド | Spring Data JDBC は、`save` で集約の中のエンティティのテーブルの行を消して入れ直し、`findById` などで集約の中のエンティティのテーブルも読む。削除は、集約の中のエンティティのテーブルを先に消す。`@Version` の列は `save` の UPDATE と `delete` の条件に入れ、`@ReadOnlyProperty` の列は書き込まず、`@InsertOnlyProperty` の列は UPDATE に入れない。R2DBC は集約の中のエンティティを扱わないので、そのことを「注意」に表示する |

次のものはまだ読みません。

- `pom.xml` も `build.gradle` も無く、import からストアが決まらないリポジトリ。JPA のリポジトリとして扱うので、JPA のエンティティが 1 つも無ければ読まない
- 主キーのクラスの値を渡すメソッドの名前のクエリ（`findById(EmployeeId id)`）。主キーのクラスの列には分けない

## 対応する JDBC の書き方

mapper も JPA も使わず、JDBC や Spring の `JdbcTemplate` に SQL を渡すコードも読み込みます。一覧では `source:jdbc` で絞り込めます。文の namespace は呼んだクラス、id は `findAll@42` のように「メソッドの名前@行」（同じ行の 2 つめからは `findAll@42#2`）になり、SQL を渡したメソッドが呼び出し元になります。そこから影響範囲もたどれます。

| 書き方 | 扱い |
|---|---|
| `java.sql` の `Connection` の `prepareStatement`、`prepareCall` と、`Statement` の `executeQuery`、`executeUpdate`、`execute`、`addBatch` | 渡した文字列を SQL にする。`ps.executeQuery()` のように引数の無い呼び出しは、`prepareStatement` で読んだので数えない |
| Spring の `JdbcTemplate`、`NamedParameterJdbcTemplate` の `query`、`queryForObject`、`queryForList`、`update`、`batchUpdate`、`execute` など | 最初の引数の文字列を SQL にする。`:name` のパラメーターもそのまま読む。`JdbcDaoSupport` の `getJdbcTemplate()` から呼んだものも読む。`batchUpdate("DELETE ...", "UPDATE ...")` のように並べた SQL は 1 つずつ文にする。2 つめから先に、SQL か SQL の引数か分からない値を渡しているときは、1 つめだけを文にして警告に出す |
| Spring の `JdbcClient` の `sql`、R2DBC の `DatabaseClient` の `sql` | 渡した文字列を SQL にする |
| `SHOW COLUMNS FROM`、`DESCRIBE`、`EXPLAIN`、`VACUUM`、`COPY`、`LOAD DATA` などの文 | テーブルの名前を書いた文は、そのテーブルを読む文（`COPY ... FROM` と `LOAD DATA` は書き込む文）にする。`SET`、`COMMIT`、`SHOW TABLES` のように、テーブルの名前を書かない文は一覧に入れない |
| Spring の `SimpleJdbcInsert` と `SimpleJdbcCall` の `execute`、`executeAndReturnKey` など | SQL を書かないので、`withTableName`、`withSchemaName`、`withCatalogName`、`usingColumns`、`withProcedureName` などに渡した名前から、Spring が作る SQL を推定する。変数に入れずに `new SimpleJdbcInsert(ds).withTableName("users").execute(...)` と続けて書いたものと、変数に入れたところ（フィールドの初期値か、コンストラクターなどでの代入）や、あとから変数で呼んだものを読む。条件演算子などで設定が 2 通り以上に分かれるときは、それぞれの SQL を解析に含める。`usingColumns` が無ければ、INSERT の列は実行するときに決まるので入らない（「注意」に表示する）。テーブルの名前が分からないときは警告に出す。`withCatalogName` の名前は、SimpleJdbcInsert では Spring Framework 6.2 から SQL に入るので、テーブルの名前に付けて「注意」に表示する |
| Spring の `MappingSqlQuery`、`SqlUpdate` など（`org.springframework.jdbc.object`） | `new SqlUpdate(dataSource, sql)`、継承したクラスの `super(dataSource, sql)`、`setSql` に渡した文字列を SQL にする。`StoredProcedure` と `SqlCall` では、渡した名前のストアドプロシージャを呼ぶ文にする。呼び出し元には、SQL か名前を渡した所と、そのオブジェクトの `execute` や `update` などを呼ぶ所を出す。どの文のオブジェクトかが 1 つに決まらない呼び出しは、候補の文すべてに「オブジェクト不明」の印を付けて出す |
| Spring Batch の `JdbcCursorItemReader`、`JdbcBatchItemWriter` | `setSql` か、`Builder` の `sql` に渡した文字列を SQL にする |
| Commons DbUtils の `QueryRunner` の `query`、`update`、`insert`、`batch`、`execute` | 渡した文字列を SQL にする。はじめに `Connection` を渡す形も読む |
| `jdbcTemplate.update(con -> con.prepareStatement(sql, ...), keyHolder)` | 型を書かないラムダの引数を `Connection` として、`prepareStatement` に渡した SQL を読む |
| 渡す文字列 | `EntityManager` の `createNativeQuery` と同じく、定数、`+` でつないだ文字列、`StringBuilder` の `append` から読む。`final` でないフィールドは、使うメソッドの中で先に入れた値があればその値を、無ければ初期値、コンストラクターで入れる値、ほかのメソッドで入れる値のすべてを読む。コンストラクターの引数を入れたフィールドには、`new UserDao("users")`、`this("users")`、子クラスの `super("users")` で渡す値を入れる。使うクラスの外で作るもの（`new DeleteTask("users").run()`）も、30 か所までは `new` で渡す値をすべて読む。渡す値が見つからない引数は `${式}` の形で残す。`if` と `else` か、条件演算子（`条件 ? a : b`）で文字列が分かれるときは、分かれ道の側ごとに SQL を作る。`update(sql())` の `sql()` のように、自分のクラスのメソッドを子クラスでオーバーライドしていれば、子クラスのメソッドが返す SQL も分かれ道の側として読む（抽象メソッドとインターフェースのメソッドを実装したもの、enum、レコード、ローカルクラス、無名クラス、enum の定数の `{ ... }` に書いたものを含む。中身を書いたメソッドが見つからなければ、`${式}` の形で残して「注意」に表示する）。`CREATE TABLE` などのテーブルを作る SQL は、mapper XML の `<update>` と同じく UPDATE の文にする。Map、リスト、enum の定数、`Optional`、`Supplier` から取り出す文字列も読み、どれを取り出すか決まらなければすべての値を読む。リストと Map には、Guava の `ImmutableList`、`Lists`、`Sets`、`ImmutableMap` で作ったもの、入れ子のリスト、2 次元の配列を含む。`list.get(0)` のように番号が決まり、並び順の変わらないリストなら、その要素だけを読む。`sqls.forEach(jdbcTemplate::execute)` と `Consumer<String> run = jdbcTemplate::execute` のように、要素か変数を通して渡すメソッド参照も読む。メソッドの引数に渡すもの（`each(jdbcTemplate::execute)`）は、渡した先のメソッドで呼ぶときの値を読む。リストの要素を 1 つずつ足すループは、要素の数だけ繰り返す（数が分からず、2 回めから「,」などを足すループは 2 回） |
| 引数で受け取る SQL | 共通の DAO の `find(String sql) { return jdbcTemplate.queryForList(sql); }` のように、引数で受け取った SQL を実行するメソッドは、それを呼ぶ所（`userDao.find("select ...")`）で SQL を読み、呼ぶ所を文にする。受け取った SQL をさらにほかのメソッドに渡すときは、5 段までたどる。`"select * from " + table` のように SQL の一部だけを受け取るメソッドは、実行する所を文にし、呼ぶ所で渡す値を入れた SQL（64 通りまで）のテーブルと列を解析に含める。子クラスか実装したクラスが、受け取った SQL を使わないメソッドでオーバーライドしていれば、呼ぶ所をオーバーライドしたメソッドの文の呼び出し元にする。どのクラスのメソッドが動くか決まらなければ「実装不明」の印を付ける。呼ぶ相手の型が分からない呼び出しがあれば、実行している所を警告に出す。`EntityManager` の `createQuery` などに渡すクエリも同じに読む |
| 設定ファイルに書いた SQL とテーブルの名前 | `@Value("${app.sql.find}")` を付けたフィールドと引数、`@ConfigurationProperties` のクラスの値（`props.getSql().getFind()`）、`env.getProperty("app.sql.find")`、`ResourceBundle` の `getString`（自分で書いたクラスの、同じ名前のメソッドは除く）、Quarkus の `@ConfigProperty` は、フォルダの下の .properties と application.yml の値を入れる。Spring の XML の `<property name="findSql" value="...">` と `<constructor-arg value="...">`、`p:` と `c:` の属性、`parent` に書いた Bean から受け継ぐ文字列も読む。設定ファイル、プロファイル、Bean によって値が違うときは、すべての値の SQL を並べる。設定ファイルに無い値、`#{...}` の式、YAML のリスト、`{ }`、`<<:` の中の値は読まない。mapper の `${...}` に渡す値と、JPA の `createNativeQuery` に渡す文字列も同じに読む。環境変数や起動時の引数で変えた値は分からない |
| 呼んだ変数の型 | 変数やフィールドの宣言から決める。Liquibase の `JdbcConnection` のようなライブラリの接続の型か、型の分からないものでも、`prepareStatement` や `executeQuery` に SQL を渡していれば JDBC の呼び出しとする。`execute` はほかの型にも多い名前なので、渡した値が SQL の文だと分かるときだけにする。値が分からなくても、`Statement` や `sql` のように、型か変数の名前から SQL を渡していると分かるときは警告に出す。親クラスのフィールドと、`Db.connection()` のようなほかのクラスのメソッドの戻り値は、そのクラスのソースから決める。リスト、配列、Map から取り出したものと、`ctx.getBean(JdbcTemplate.class)` のように型を渡して受け取ったものも読む。`<T extends JdbcTemplate>` の型変数は、型引数が分からなければ `JdbcTemplate` とする。ソースが見つからないときは、`jdbcTemplate` のような名前から決める。`JdbcTemplate` や `QueryRunner` を継承した自分のクラスは、継承した型として読む。`new JdbcTemplate(dataSource).update(...)` のように、変数に入れずに呼んだものも読む |
| SQL を渡さない呼び出し | `execute((StatementCallback<T>) stmt -> ...)` のようにコールバックを渡す呼び出し、`SET search_path TO public` のようなテーブルを使わない文、テストで Mockito の `anyString()` などを渡して置き換える式（`when(jdbcTemplate.query(anyString(), ...))`）は、文にせず、警告にも出さない |

次のものはまだ読みません。

- `.sql` のファイルから読んだ SQL や、呼ぶ所の見つからないメソッドが引数で受け取った SQL のように、ソースと設定ファイルから値の分からない文字列。実行している所を警告に出す
- `each(jdbcTemplate::execute)` のように、ほかのメソッドに渡したメソッド参照に渡る SQL。書いている所を警告に出す
- jOOQ、Doma、S2JDBC、Jdbi、Querydsl、Spring Data の `JdbcAggregateTemplate` と `R2dbcEntityTemplate`、Spring Batch の `JdbcPagingItemReader` などのライブラリ。import から見分けて、使っているファイルがあることを警告に出す（見分けるライブラリの一覧は `UnreadLibrary` にある）

## 起動と終了

Java 17 以降が必要です。

### 起動する

`start.bat` をダブルクリックすると、既定のブラウザで画面が開きます。タスクトレイにもアイコンが出ます。

- `start.bat` は、環境変数 `JAVA_HOME` の Java、PATH の上の Java の順に探し、バージョンが 17 以降の最初の Java で起動する。`JAVA_HOME` が Java 8 を指していても、PATH に Java 17 以降があれば起動できる
- 前回読み込んだフォルダは起動時に自動で読み込む
- すでに起動しているときに `start.bat` をもう一度実行すると、新しくは起動せず、動いているアプリの画面を開く
- ブラウザのタブを閉じても、アプリは終了しない。画面を開き直すときは、タスクトレイのアイコンをダブルクリックするか、`start.bat` をもう一度実行する

jar を直接起動することもできます。`start.bat` と jar のどちらも引数にフォルダを渡すと、そのフォルダを読み込んで画面を開きます。

```powershell
javaw -jar java-sql-search.jar C:\work\app
```

Java 17 より古い Java で jar を起動すると、必要な Java のバージョンを知らせるダイアログを出して終了します。

### 終了する

画面右上の「終了」を押すか、タスクトレイのアイコンを右クリックして「終了」を選びます。

`stop.bat` を実行しても、画面の「終了」と同じ手順で終了します。アプリのプロセスが終わるまで待ってから戻るので、続けて `build.bat` を実行しても jar を上書きできます。起動していなければ、そのことを表示して何もしません。Java を探す順は `start.bat` と同じです。

## 使い方

1. 上の欄に、プロジェクトのフォルダ（mapper XML や Java のソースがあるフォルダ）のパスを入れて「読み込み」を押す。「参照…」を押すと、フォルダを選ぶダイアログが開く。エクスプローラーの「パスのコピー」で付く前後の `"` は、付けたままでよい
2. 検索欄に語を入力すると、入力に合わせて一覧が絞り込まれる。一覧には文の id と mapper のクラス名、SQL の中で一致した箇所の前後、文が使うテーブルと操作を表示する。一致する文が無いときは、文の種類や書き方の絞り込み、「単語単位」のように、変えると見つかるかもしれない指定と、それを変えて探すボタンを表示する
3. 一覧で文を選ぶと、右に展開した SQL を表示し、一致した箇所に色を付ける。右上の ▲ ▼ で一致した箇所を順に移動できる

画面のボタンやチェックボックスにマウスを乗せてしばらく待つと、その説明を表示します。タッチ操作では表示しません。

### 右クリックのメニューと操作の表示

押せる所にマウスを乗せると、画面の下の帯に「クリック: この文の SQL を表示する ／ ダブルクリック: ファイルを開く ／ 右クリック: 文 UserMapper.findById のメニュー」のように、その場所でできる操作を表示します。

テーブル、列、文、呼び出し元、メソッド、`${...}` の値、ファイル、フォルダ、コードの語を右クリックすると、押した物に合わせた操作のメニューを出します。左クリックと同じ操作は太字にして「クリック」と添えます。絞り込みの項目には検索欄に足す条件（`update:users` など）を添えます。詳細のテーブルと列の名前は、左クリックでも同じメニューを出します。文のメニューは、一覧の行にマウスを乗せると出る「…」と、詳細の右上の「…」からも開けます。

| 右クリックした所 | おもな操作 |
|---|---|
| テーブル（一覧と詳細の札、CRUD 表） | そのテーブルを使う文、読む文、更新する文などに絞り込む。その文を除く。列の使われ方の表や CRUD 表で見る。名前をコピーする |
| 列（詳細のテーブルの下に並ぶ列、列の使われ方の表） | その列を使う文、句ごとにその列を書いた文に絞り込む。その文を除く。列の使われ方の表で見る。名前をコピーする |
| 文（一覧の行、影響範囲の文） | SQL かファイルの全体を表示する。エディタかエクスプローラーで開く。同じファイルの文に絞り込む。namespace.id をコピーする |
| 呼び出し元、影響範囲のメソッド | 「ソース」のタブに表示する。エディタで開く。名前か、パスと行をコピーする |
| `${...}` の値（一覧の札、詳細の「${...} の値」の行） | 呼び出し元ごとの値を表示する。呼び出しの行を「ソース」のタブに表示する。値、名前、渡している式をコピーする |
| ファイルとフォルダ（左端の一覧） | 表示する。エディタで開く。その下の文に絞り込む。その文を除く。パスをコピーする |
| 「ソース」のタブの語 | 語に色を付ける。定義に移る。その語を含む文を検索する。語をコピーする |
| 「SQL」のタブの語 | 詳細のテーブルや列の名前なら、そのテーブルや列のメニューを出す。ほかの語では、その語を含む文を検索するか、語をコピーする |

文字を選んでから右クリックすると、選んだ文字のコピーと検索をメニューの先頭に並べます。入力欄の上と、Shift を押しながら右クリックしたときは、ブラウザのメニューを出します。

### 並べ方と大きく表示

右上の、枠を区切った絵のボタンを押すと、画面の並べ方と表示する欄を選べます。選んだ内容はこのブラウザで次に開いたときも使います。

- 自動: 画面の大きさに合わせて、次の 3 つのどれかにする。幅が 1000px 以上なら左右、それより狭ければ上下、高さも 760px より低ければ 1 つずつにする。はじめはこれを使う
- 左右: SQL の一覧を左に、詳細（「SQL」「呼び出しの流れ」「ソース」のタブ）を右に並べる
- 上下: 一覧を上に、詳細を下に並べる。下の欄の幅が広ければ、文の詳細は図を左、SQL を右に並べる
- 1 つずつ: 一覧と詳細のどちらかを画面いっぱいに表示する。一覧で文を押すか、↑ ↓ で選んで Enter を押すと詳細に移り、詳細の左上の「一覧」か Esc で一覧に戻る
- ファイルの一覧: 左端のファイルの一覧を表示するか。幅が 900px 以下の画面では、ほかの欄の手前に重ねて出し、ファイルを開くと閉じる
- 検索の指定: 検索欄の下の行（検索語の探し方、文の種類と書き方）を表示するか。検索欄のそばの、つまみの絵のボタンでも切り替えられる。選ぶまでは、幅が 900px 以下か高さが 600px より低い画面でだけ隠す。隠しているあいだも指定した内容で検索し、既定から変えた指定を検索欄の下に表示する

この説明の「右の欄」は、上下に並べているときは下の欄、1 つずつ表示しているときは詳細のことです。

欄のあいだの線をドラッグすると、それぞれの大きさを変えられます。線をダブルクリックすると、はじめの大きさに戻ります。並べ方を選ぶ欄の「欄の大きさを元に戻す」を押すと、すべての欄をまとめて戻します。一覧の上の「↔」の絵のボタンを押すと、影響範囲の経路や表が折り返さずに読めるように、一覧の欄を広げます（詳細の欄は狭くなります）。もう一度押すか、あいだの線をドラッグすると、広げるのをやめます。

詳細のタブの右端にある斜めの矢印のボタンを押すと、詳細を画面の手前に大きく表示します。語の色付け、定義に移る操作、右クリックのメニューは、大きく表示しているときも使えます。× か Esc を押すと、元の場所に戻ります（「ソース」のタブで語に色を付けているときは、Esc で色付けだけをやめます）。テーブルや列で絞り込む操作をすると、絞り込んだ一覧が見えるように閉じます。ファイル、文、呼び出し元、メソッドの右クリックのメニューにも、大きく表示する項目があります。

### 検索の書き方

| 入力の例 | 探す文 |
|---|---|
| `users email` | `users` と `email` の両方を含む文 |
| `"order by u.id"` | 空白を含む語句 `order by u.id` を含む文。閉じていない `"` は無いものとして探す |
| `users -delete` | `users` を含み、`delete` を含まない文 |
| `a.id=b.id` | `a.id=b.id` を含む文。`a.id = b.id` のように記号の前後に空白がある文も見つかる |

SQL の中の改行や連続する空白は 1 つの空白として扱うので、改行をまたぐ語句も見つかります。検索の対象は条件の札を除いた SQL です。

検索語は語の一部にも一致するので、`sys_user` で探すと `sys_user_role` を使う文も見つかります。検索語がテーブルの名前と同じで、名前にその語を含むほかのテーブルもあるときは、検索欄の下に「sys_user を使う文だけにする（table:sys_user）」を出します。押すと、検索語を `table:` の条件に置き換えます。

### 絞り込みの条件

「名前:値」の形の語で、構文解析の結果から文を絞り込みます。検索語と組み合わせられ、先頭に `-` を付けると条件に合わない文を探します。値の中の `*` と `?` はワイルドカードで、`|` は「または」の区切りです。正規表現の検索では入力の全体を正規表現として扱うので、この条件は使えません。

条件を 2 つ以上書くと、すべての条件に合う文だけを残します。「すべての語」と「いずれかの語」の切り替えで変わるのは、検索語の組み合わせ方だけです。

条件の名前を `tabel:users` のように書き間違えると、条件ではなくただの語として探します。そのときは検索欄の下に、近い名前に直すボタン（「table:users にする」）を出します。

| 入力の例 | 探す文 |
|---|---|
| `table:users` | テーブル `users` を使う文。`sales.users` のようにスキーマを付けた名前も含む。`FROM ${table}` のようにテーブル名を `${...}` で受け取る文は、呼び出し元が `${...}` に渡す値（[`${...}` に入る値](#-に入る値)）のテーブルを使う文としても探す。`select:` などの操作を付けた条件と CRUD 表も同じ |
| `select:users`、`insert:users`、`update:users`、`delete:users` | `users` を読む・行を作る・更新する・削除する文。副問い合わせで読む文も `select:` に含む。`ON DUPLICATE KEY UPDATE` や `ON CONFLICT ... DO UPDATE` を書いた INSERT は `update:` にも含む。MERGE は WHEN に書いた操作（UPDATE、INSERT、DELETE）で数える。`SELECT ... INTO new_t` と `CREATE TABLE ... AS SELECT` で作るテーブルは `insert:`、`TRUNCATE`、`DROP TABLE`、`DROP VIEW` のテーブルは `delete:` に含む。テーブルの定義を変える `ALTER TABLE` と、索引を作る `CREATE INDEX ... ON t` のテーブルは `update:` に含む。`DROP INDEX` の索引の名前はテーブルにしない |
| `col:email`、`col:users.email` | 列 `email` を参照する文。`col:users.*` は `users` のどれかの列を参照する文。`users.email` のようにテーブルを書くと、`SELECT *` や列を書かない `INSERT` で `users` のすべての列を読み書きする文も含む。テーブル名や列を `${...}` で受け取る文（`FROM ${table}`、`ORDER BY ${orderBy}`）は、呼び出し元が渡す値の列を使う文としても探す（`col:sales.amount`、`order:customers.name`。[`${...}` に入る値](#-に入る値)）。`where:` などの句を付けた列の条件、列の使われ方の表、「条件を組み立てる」の列の候補も同じ |
| `where:users.email`、`join:orders.user_id` | WHERE に `users.email` を書いた文、JOIN の ON か USING に `orders.user_id` を書いた文 |
| `cond:users.email` | WHERE・JOIN・HAVING のどれかに `users.email` を書いた文 |
| `selcol:`、`group:`、`having:`、`order:`、`set:`、`value:` | SELECT の列の並び、GROUP BY、HAVING、ORDER BY、値を書き込む列（UPDATE の SET の左辺と INSERT の列の並び）、書き込む値の式（SET の右辺と VALUES）に列を書いた文 |
| `col@where,order:users.id` | WHERE か ORDER BY に `users.id` を書いた文。`@` のあとに句の名前を `,` で区切って並べる |
| `table:users\|accounts` | `users` か `accounts` を使う文 |
| `source:mybatis` | MyBatis で実行する文。mapper XML、アノテーション、Provider の文と、MyBatis-Plus が作る文。`-source:mybatis` で、JPA や JDBC などの MyBatis でない文に絞り込める |
| `source:xml`、`source:annotation`、`source:provider`、`source:java`、`source:jpa`、`source:datajdbc`、`source:r2dbc`、`source:jdbc`、`source:mybatisplus` | MyBatis の mapper XML の文、MyBatis のアノテーションの文、MyBatis の Provider の文、Java に書いたすべての文、JPA のクエリ、Spring Data JDBC のリポジトリの文、Spring Data R2DBC のリポジトリの文、JDBC と JdbcTemplate に渡した SQL、MyBatis-Plus の BaseMapper から受け継ぐメソッドの文（`source:mp` でもよい）。一覧と詳細の文の書き方の札（「MyBatis XML」や「JPA」など）を押しても、その書き方の文に絞り込める |
| `db:mysql`、`db:none` | databaseId が `mysql` の文、databaseId の無い文 |
| `parse:ok`、`parse:ng` | 構文解析できた文、構文解析できなかった文 |
| `called:no`、`called:yes` | Java のコードに呼び出し元が見つからない文、見つかった文 |
| `file:com/example/UserMapper.xml`、`file:com/example` | そのファイルの文、そのフォルダの下のファイルの文。読み込んだフォルダからのパスで書く。`file:*User*` のように `*` も使える |

### 検索欄のまわりの項目

検索欄に絞り込みの条件があると、検索欄のすぐ下に「users テーブルを更新する文」のような説明を条件ごとに並べます。説明を押すと「条件を組み立てる」が開き、× を押すと検索欄からその条件を消します。

その下の行の左側は検索語の探し方、右側は一覧に出す文の種類と書き方の指定です。

- すべての語 / いずれかの語 / 正規表現: 正規表現は Java の書き方で書く。`(.*a){12}$` のように繰り返しを重ねた正規表現で、一致を調べるのに 5 秒より長くかかるときは、検索を打ち切ってそのことを表示する
- 大文字・小文字を区別: 既定では区別しない
- 単語単位: `users` で探したとき、`app_users` や `user_roles` には一致させない
- ID・ファイル名も検索: SQL に加えて、`namespace.id` とファイルのパスも検索の対象にする
- SELECT / INSERT / UPDATE / DELETE: クリックで種類ごとに含めるかを切り替える。Ctrl を押しながらクリックすると、その種類だけにする。数字は種類で絞り込む前の一致件数を表す
- MyBatis / JPA / Spring Data JDBC / Spring Data R2DBC / JDBC: 種類のボタンと同じ操作で、書き方ごとに含めるかを切り替える。数字は書き方で絞り込む前の一致件数を表す。読み込んだフォルダにある書き方だけを並べ、1 つしか無いときは出さない。「MyBatis」には mapper XML、アノテーション、Provider の文と MyBatis-Plus が作る文が入る。その中の 1 つに絞り込むには、一覧の書き方の札を押すか、`source:xml` のように書く

検索の条件は URL の `#` 以降に入るので、ブラウザのブックマークに登録しておくと、同じ条件ですぐに検索できます。

検索欄の左の「履歴」を押すか、検索欄で `Alt+↓` を押すと、前に検索した条件を新しい順に 30 件まで表示します。選ぶと、検索語と検索の指定（「いずれかの語」「単語単位」、文の種類、書き方など）をその時のものに戻して検索します。履歴には Enter を押したときか、検索してから 2 秒のあいだ条件を変えなかったときに残します。続けて語を書き足したときは、前の分を置き換えます。履歴の行で Delete キーを押すと、その 1 件を消します。履歴はこのブラウザの中（localStorage）に残し、ほかの PC には送りません。

### テーブル（CRUD）の表

一覧の上の「テーブル（CRUD）」を押すと、検索に一致した文が使うテーブルの表に切り替わります。C / R / U / D の列はそのテーブルを作る・読む・更新する・削除する文の数です。数を押すと `update:users` のような条件を検索欄に足して、SQL の一覧に戻ります。列の見出しを押すと並び順が変わります。

MySQL の `UPDATE users u JOIN orders o ON ... SET total = 1` のように、SET の列にテーブルの名前を付けていない文は、どのテーブルを更新するかが SQL だけでは決まりません。調べ漏れを出さないように、この文は UPDATE の後ろに書いたテーブルのどれもが更新する候補として `update:` の検索と CRUD 表の U に数えます。`-update:orders` のように除く条件にしたときは、候補として数えた文も除きます。更新しないテーブルは結合して読むので、R にも数えます。一覧と詳細の札では、候補の操作を枠だけの「U?」で表示し、CRUD 表では、確定した文の数と候補として数えた文の数を分け、`9+1?` のように候補の数のあとに「?」を付けます（すべて候補なら `1?`）。CSV では CRUD 表に候補として数えた文の数の列を足し、SQL の一覧のテーブルの欄に `orders(RU?)` のように「?」を付けて書きます（JSON では `uncertainOperations` に分けます）。SET に書いた列もどのテーブルの列かが決まらないので、列の使われ方の表には `?.total` の行として数えます。`set:users.total` のようにテーブルを付けた条件では見つからないので、`set:total` のようにテーブルを付けずに探してください。`set:?.total` と書くと、どのテーブルの列かが決まらない total の列だけを探します（列の使われ方の表の行を押したときと同じです）。

`${table}` のように `${...}` で受け取る名前の行には「変数」の札を付けます。実際のテーブルの名前ではありません。呼び出し元が渡す値の分かった文は、その値のテーブルの行にも数えます（[`${...}` に入る値](#-に入る値)）。列の使われ方の表の `${...}` の名前の行も同じです。

### 列の使われ方の表

一覧の上の「列の使われ方」を押すと、検索に一致した文が使う列の表に切り替わります。SELECT・JOIN・WHERE などの列の数字は、その句にその列を書いた文の数です。数を押すと `where:users.email` のような条件を検索欄に足して、SQL の一覧に戻ります。

- 表の上の欄にテーブルの名前を入れると、そのテーブルの列だけを表示する
- 「?.列」は、どのテーブルの列かが決まらない列（FROM と JOIN にテーブルなどを 2 つ以上書いた SELECT で、テーブルを付けずに書いた列など）
- 「テーブル.*」は、`SELECT *` や列を書かない `INSERT` で、テーブルのすべての列を読み書きすることを表す。JOIN した文の `SELECT *` はテーブルごとに数え、`COUNT(*)` と EXISTS の中の `SELECT *` は数えない。この行の数を押して足す `selcol:users.*` のような条件は、そのテーブルの列を名前で書いた文にも一致するので、一覧の件数が表の数より多くなることがある
- 見出しの GROUP は GROUP BY、ORDER は ORDER BY のこと
- ORDER BY と GROUP BY に SELECT で付けた別名（`SELECT u.name AS n ... ORDER BY n`）や項目の番号（`ORDER BY 2`）を書いたときは、その項目に書いた列（`users.name`）を ORDER BY や GROUP BY の列として数える。UNION などの最後の ORDER BY は、最初の SELECT の項目の名前や別名、番号で何番目の項目かを決め、それぞれの SELECT の同じ番目の項目の列として数える
- ウィンドウ関数の `OVER (PARTITION BY ... ORDER BY ...)`、`WINDOW w AS (...)`、`STRING_AGG(x, ',' ORDER BY y)` や `WITHIN GROUP (ORDER BY ...)` のような集計関数の中の ORDER BY、`FILTER (WHERE ...)` に書いた列は、その関数を書いた句（多くは SELECT）の列として数える
- `JOIN ... USING (user_id)` の列は結合する両方のテーブルの列（`users.user_id` と `orders.user_id`）として数える。左に FROM と JOIN でテーブルを 2 つ以上書いたときは、右のテーブルの列と「?.列」にする

たとえば、検索欄を空にしてテーブルの欄に `users` を入れると、`users` のどの列が、いくつの文の WHERE や JOIN に出てくるかが分かります。

### ファイルに出力

一覧の上の「出力」を押して形式を選ぶと、表示している一覧をファイルに保存します。

| 形式 | 使いみち |
|---|---|
| HTML | ブラウザーで読む、印刷する。一覧と、色を付けた SQL、呼び出し元、`${...}` に入る値、注意を 1 つのファイルにまとめる。ほかのファイルやインターネットを読みに行かないので、そのまま人に渡せる |
| CSV | Excel で開く（UTF-8、BOM 付き） |
| JSON | スクリプトやほかのツールで使う。文ごとに `tables`（テーブルと操作）、`columns`（列と句）、`callers`（呼び出し元）、`variables`（`${...}` に入る値）、`sql` などを持つ |
| Markdown | Issue や Wiki に貼る。内容は HTML とほぼ同じ |

CSV のほかの形式では、先頭に検索の条件と件数のほか、「ここに入っていません」の注記も書きます。フォルダは名前だけを書き、パスは書きません。

SQL の一覧では検索に一致した文を、一覧の並び順で出力します。CRUD 表と列の使われ方の表では、表の上の欄での絞り込みと、見出しで選んだ並び順のまま、表の行をすべて出力します。影響範囲ではまず入口から文までの呼び出しの経路ごとに 1 行を出力し（区分「入口からの経路」）、そのあとに「文から呼び出し元へ」の木の節ごとに 1 行を出力します（区分「文から呼び出し元へ」）。木の行には文から何段目の呼び出し元か、そのメソッドで呼び出している行、そのメソッドから文までの経路を書きます。「行」の列は、経路の行ではメソッドを宣言した行、木の行では呼び出している行です。

CSV では、`=`、`+`、`-`、`@` で始まる値は Excel で開いたときに数式として扱われないように、先頭に `'` を付けます。

### 呼び出し元

文の詳細の図の左側に、その文を呼び出している Java のコード（ファイル、行、メソッド）を表示します。呼び出し元を押すと、右の欄の「ソース」のタブにそのファイルを色付けして表示し、呼び出している行に移ります（[ソースのタブ](#ソースのタブ)）。検索欄に `called:no` と書くと、呼び出しの見つからない文に絞り込めます。絞り込むと、一覧の上に、使われていないとは限らないことの注意を表示します。

見つけるのは、次の 2 つの書き方です。

- mapper インターフェースの型の変数、フィールド、引数からのメソッド呼び出しとメソッド参照（`userMapper.findById(id)`、`session.getMapper(UserMapper.class).findById(id)`、`ids.stream().map(userMapper::findById)`）。次の式が返す mapper からの呼び出しも含む
  - 同じクラスか親クラスのメソッドとフィールド（`getUserMapper().findById(id)`、`super.userMapper.findById(id)`）
  - 引数に渡したクラスの型を返すメソッド。`getMapper` と Spring の `getBean` のほか、読み込んだフォルダの中で `<T> T bean(Class<T> type)` のように書いたメソッドも読む（`SpringUtils.getBean(UserMapper.class).findById(id)`、`Beans.get(UserMapper.class).findById(id)`）
  - 渡した値と同じ型を返すメソッド。読み込んだフォルダの中で `<T> T getAopProxy(T invoker)` のように書いたメソッドの戻り値は、渡した値の型にする（RuoYi の `SpringUtils.getAopProxy(this).selectUserList(user)`）
  - ほかのクラスのフィールド、メソッド、レコードの成分、static のメソッドと定数（`holder.userMapper.findById(id)`、`deps.userMapper().findById(id)`、`Mappers.user().findById(id)`）。メソッドの戻り値をつないだ式（`Bootstrap.getInstance().getUserMapper().findById(id)`）も、それぞれのメソッドを宣言した戻り値の型でたどる
  - `List<UserMapper>` の `get(0)` や、`Optional<UserMapper>` の `orElseThrow()` のように、入れ物から取り出した要素
  - mapper インターフェースの default メソッドから、同じ mapper の文を呼ぶ呼び出しとメソッド参照（`update(m)`、`this.insert(m)`、MyBatis Dynamic SQL の `MyBatis3Utils.selectList(this::selectMany, ...)`）
- リフレクションで mapper のメソッドを探す呼び出し（`UserMapper.class.getMethod("insert", User.class)`、`dao.getClass().getMethod("insertList", List.class)`）。探したメソッドを `invoke` で呼ぶものとして、`getMethod` を書いた行を呼び出し元にする。`dao` が `Object` の型の引数なら、同じクラスの中でそのメソッドを呼んだ所で渡した値の型（`relateAndInsertList(skuStockDao, list)` の `skuStockDao` の型）から mapper を決める。決まらなければ警告に出す
- SqlSession のメソッドに文の id を文字列で渡す呼び出し（`session.selectList("com.example.UserMapper.findAll")`）。定数や、宣言で値を入れたローカル変数を `+` でつないだ文の id（`NS + "findAll"`）も読む。`UserMapper.class.getName() + ".findAll"`、`String.format("%s.findAll", NS)`、`String.join`、`StringBuilder` で組み立てた id も読む。`getName()` と `getTypeName()` は、MyBatis の namespace と同じく、クラスの中のインターフェースを `$` でつないだ名前（`com.example.Outer$InnerMapper`）にする。条件演算子で選ぶ id は、id の一部を選ぶもの（`NS + (admin ? "findAll" : "findMine")`）も含めて、どちらの id も呼び出すものとする。namespace を省いた id（`session.selectList("findAll")`）は、MyBatis と同じく、その id の文が読み込んだ mapper の中に 1 つだけのときに結び付ける
  - 引数の文字列を文の id として SqlSession に渡すメソッド（`public List<?> list(String id, Object p) { return session.selectList(id, p); }` のような共通の DAO）を呼ぶ呼び出しも、SqlSession の呼び出しと同じに読む（`commonDao.list("com.example.UserMapper.findAll", p)`）。そのメソッドをさらに包んだメソッドも 5 段まで読む
  - id の前に namespace を付けて渡す DAO（`session.selectList(namespace + "." + id, p)`）では、呼び出した DAO の型から namespace の値を探し、その mapper の文の呼び出しにする（`orderDao.list("findByUser", p)` なら `OrderMapper.findByUser`）。namespace の値として読むのは、フィールドの初期値、子クラスが `super(session, "com.example.OrderMapper")` や `super(session, OrderMapper.class.getName())` で渡す値、子クラスが `super(OrderMapper.class)` で渡した型を親クラスが `mapper.getName()` で namespace にする値、子クラスのメソッドが返す値（`protected String namespace() { return "com.example.OrderMapper"; }`）、定数。id を組み立てる同じクラスのメソッド（`session.selectList(statement(id), p)` の `statement(id)` が `namespace() + "." + id` を返す）も読む。`JdbcTemplate` や Hibernate の `Session` のように、import から MyBatis ではないと分かる型の同じ名前のメソッド（`update` など）に渡すメソッドは、共通の DAO としない
  - namespace の値が決まらないとき（親クラスの型の変数 `BaseDao dao` からの呼び出しや、setter や設定ファイルで namespace を入れる DAO）は、漏れを防ぐため、その id で終わる文をすべて呼び出し先の候補にし、「namespace 不明」の印を付ける。印の付いた呼び出しはその文を呼ぶとは限らない。`called:no` の絞り込みでは印の付いた呼び出しも呼び出しとして数える
- Spring の `SqlUpdate`、`MappingSqlQuery`、`StoredProcedure` などのオブジェクトの、`update`、`execute`、`findObject` などの呼び出し。変数に入れた `new` と `setSql` からどの文のオブジェクトかを決め、決まらなければ変数の型から決める。文が 2 つ以上残れば（`SqlUpdate` 型の引数で受け取ったときなど）、すべての文の呼び出し元にして「オブジェクト不明」の印を付ける。ほかの変数やメソッドに渡したオブジェクトは、渡した先で SQL が変わることがあるので、ほかの所の `setSql` の文も候補に入れる。`insert().update()` のように自分のクラスのメソッドが返すオブジェクトでは、子クラスでオーバーライドしたメソッドが返すものも候補に入れる。子クラスが `update` などをオーバーライドしていて、実行時に文を実行するとは限らない呼び出しにも、同じ印を付ける。`new` で渡した SQL を読めなかったときは、同じクラスのほかの文を候補にして印を付ける。変数の型だけから決めて文が 50 を超えるときは、呼び出し元に入れず、読み込みの警告に出す
- SQL を渡して呼ぶメソッド（`dao.find("select ...")`）が、子クラスか実装したクラスで、渡した SQL を使わずに自分の SQL を実行しているときの、呼ぶ所。オーバーライドしたメソッドが動くと決まらなければ「実装不明」の印を付ける

型を厳密には調べず、変数を宣言した型の名前と import から mapper を決めます。同じ単純名の型がいくつもあるときは、Java と同じく、名指しの import（`import a.UserMapper;`）、同じパッケージ、`*` の import の順に探して決めます。static import も名指しのものを `*` のものより先に見ます。`var` で宣言した変数の型は、`getMapper(UserMapper.class)`、Spring の `getBean(UserMapper.class)`、引数に渡したクラスの型を返すメソッドの引数から決めます。`Registry.<UserMapper>bean()` のように型引数を書いた呼び出しは、宣言が見えなければ、書いた型を返すものとします。`var m = userMapper;` のようにほかの変数やフィールドを入れた変数はその変数の宣言の型にし、`for (var m : mappers)` の `m` は `mappers` の型引数か配列の要素の型にします。`var m = holder.mapper();` のように、メソッドの戻り値などのほかの式を入れた変数は、その式の型にします。`o instanceof UserMapper m` や `case UserMapper m ->` のパターンの変数は書いた型にし、配列の要素（`mappers[0]`）は配列の要素の型にします。`List`、`Map`、`Optional`、`CompletableFuture` から取り出した値（`mappers.get(0)`、`entry.getValue()`、`mappers.stream().findFirst().get()`）は、型引数の型にします。`collect(Collectors.toMap(...))` や `groupingBy` で集めた Map、`new ArrayList<>(mappers)` と `List.copyOf(mappers)` で写したもの、`names.stream().map(byName::get)` のように変数のメソッドの参照で取り出したものも同じです。レコードの成分は、`map(Holder::mapper)` や `case Holder(var mapper)` で取り出したものもその型にします。`holder.getAll().get(0)` のように、ほかのファイルに書いたクラスのメソッドやフィールドから取り出した値も同じです。Lombok などが作る getter は、同じ名前のフィールドの型を返すものとします。条件演算子（`(admin ? adminMapper : userMapper)`）と switch 式は、値になりうるすべての式の型の呼び出しとして数えます。ほかのクラスのメソッドの戻り値（`holder.mapper(key)`）は、引数の数が同じオーバーロードが違う型を返せば、そのすべての型の呼び出しとして数えます。渡した値の型が分かり、呼べるオーバーロードが 1 つに決まるときは、その戻り値の型だけにします。兄弟のブロックで同じ名前の変数を宣言し直したときは、呼び出しを書いたブロックの宣言の型にします。型を書かないラムダの引数（`(var m) ->` を含む）は、`mappers.forEach(m -> m.findById(1))` の `List<UserMapper> mappers` のように、変数の型引数の型にします。`Consumer<UserMapper> c = m -> ...` のように関数型の変数に入れるラムダと、`execute(UserMapper.class, m -> ...)` のように型の `.class` と一緒にメソッドに渡すラムダも、その型にします。MyBatis-Plus の `ServiceImpl<UserMapper, User>` のように、親クラスの型引数に mapper を 1 つ書いたクラスでは、宣言の見えない `baseMapper` や `getBaseMapper()` からの呼び出しを、その mapper の呼び出しとします。mapper と同じ名前のほかのクラス（MapStruct の `UserMapper` など）を import しているファイルと、そのクラスと同じパッケージのファイルの呼び出しは数えません。mapper インターフェースを継承したインターフェース（`interface UserMapper extends BaseMapper<User>`）からの呼び出しは、MyBatis と同じく継承元の文を呼ぶものとして数えます。逆に、継承元のインターフェースの型の変数（`BaseMapper<?> m` の `m.findById(id)`）や継承元の default メソッドからの呼び出しは、MyBatis が実行時の mapper の namespace から文を探すので、継承元を継承した mapper のうち同じ id の文を持つものすべての呼び出しとして数えます。型変数で宣言した変数（`class AbstractCrudService<M extends BaseMapper<T>, T>` の `M mapper`、`<M extends BaseMapper<?>> void f(M m)` の `m`）も同じに数え、子クラスが型引数を書いていれば（`class ItemService extends AbstractCrudService<ItemMapper, Item>`）、その型引数の mapper だけの呼び出しにします。親クラスで宣言したフィールドは親クラスの宣言から型を決めます。親クラスが読み込んだフォルダの外にあるときは、`userMapper` のような名前から `UserMapper` と推定します。メソッドの戻り値から id を組み立てて渡す呼び出し（`session.selectList(idOf(type))`）は見つけられないので、`called:no` の文が使われていないとは限りません。SqlSession に渡した id の値が決まらない呼び出しと、型が決まらない式から文の id と同じ名前のメソッドを呼んでいる所は、警告に出します（[警告](#警告)）。

呼び出し元が見つからない文の詳細には、「見つかりません　未使用とは限りません」と表示します。マウスを乗せると、見つけられない呼び出し（リフレクション、メソッドの戻り値から組み立てた文の id、Kotlin のソースからの呼び出し）の説明を出します。「呼び出しの流れ」のタブと、影響範囲の「文から呼び出し元へ」には、呼び出し元が見つからないときに同じ説明を表示します。

mapper の型の変数から、読み込んだ文に無いメソッドを呼んでいる所（MyBatis-Plus の `BaseMapper` を継承した `userMapper.selectById(id)` など）と、SqlSession に渡した文字列の id で、読み込んだ文に無いものは、「SQL の見つからない mapper の呼び出し」として警告に出します（[警告](#警告)）。MyBatis-Plus の `ServiceImpl<UserMapper, User>` を継承したクラスの `baseMapper.selectById(id)` と `getBaseMapper().selectList(null)`、MyBatis Dynamic SQL の mapper の default メソッドに書いた `this::count`（`CommonCountMapper` の文）も含みます。mapper インターフェースの default メソッド、MyBatis の `@Flush` を付けたメソッド、`toString` のような Object のメソッドの呼び出しは除きます。

resultMap に書いたネストした select（`<association select="...">`、`<collection select="...">`、`<discriminator>` の `<case select="...">`、`<constructor>` の `<arg select="...">`、Java の `@One(select = ...)`、`@Many(select = ...)`、`@Arg(select = ...)`）で実行する文には、その resultMap を使う文の呼び出し元も表示します。`extends` で継承した resultMap と、`<association resultMap="...">` や Java の `@Many(resultMap = ...)` のように入れ子にした resultMap の中の select も読みます。resultMap を使う文とは、`resultMap` 属性か Java の `@ResultMap` でその resultMap を指定した文のことです（Java の `@Results(id = "...")` で名前を付けた resultMap を含む）。この呼び出し元には、コードが呼ぶ文を「UserMapper.findUserWithRoles（resultMap）」のような印で添えます。`called:no` の絞り込みでも、この呼び出し元を数えます。

ここまでの書き方で見つけた呼び出しに加えて、影響範囲と同じ呼び出しの木で見つけた呼び出しも表示します。呼び出し元の検索と呼び出しの木は型の決め方が少し違うので、呼び出しの木だけが見つける呼び出しもあります。そのため、詳細の呼び出し元は「呼び出しの流れ」のタブや影響範囲の「文から呼び出し元へ」の 1 段目と同じになります。文を選んだときに呼び出しの木ができていなければ作り始め、作り終えたら呼び出し元に足します。`called:no` の絞り込みでは呼び出しの木で見つけた呼び出しを数えません。

### 呼び出しの流れ

右の欄の「呼び出しの流れ」のタブでは、一覧で選んだ文を呼び出しているメソッドのコードを表示します。その下に、そのメソッドの呼び出し元のコード、さらにその呼び出し元のコードと、呼び出し元をさかのぼりながら並べます。影響範囲の画面はメソッドの名前で経路をたどるのに対して、このタブでは経路の上のメソッドのコードを続けて読めます。詳細の「呼び出し元」の横の「さかのぼる」からも開けます。このタブを開いたまま一覧で別の文を選ぶと、その文について表示し直します。

- 上に、文を呼び出している所を並べる。押した所から、呼び出し元をさかのぼる
- いちばん上の行に、開いた段を入口から文までの順に「CrudController.show → AbstractCrudService.get → UserMapper.findById」のように並べる。この行はスクロールしても上に残り、名前を押すとその段に移る。さらに上に呼び出し元があって開いていないときは、行の先頭に「…」を出す
- 段ごとに、メソッドの全体を色付けして表示し、上の段のメソッド（1 段目では文）を呼んでいる行に印を付け、呼んでいるメソッドや文の名前に色を付ける。文を直接呼んでいる行（Service から mapper のメソッドを呼ぶ行など）は、どの段でも行番号の横に橙色の線を引き、文の名前に色を付ける。300 行を超えるメソッドは呼び出しの行の前後だけを表示し、表示していない所にも文を呼んでいる行があれば、その行数を書く
- 段の下に呼び出し元の候補を並べる。押した候補のメソッドを、次の段に表示する。呼び出し元が 1 つだけのときは、続けて次の段を開く（20 段まで）。すでに開いたメソッドの候補には「（くり返し）」と書く
- API などの入口のメソッドでは入口の種類とパスを表示する。呼び出し元の見つからない private のメソッドには、影響範囲と同じ「private」の印を付ける
- メソッドの名前を押すと、右の欄の「ソース」のタブにそのメソッドを表示する。右上のファイル名と行を押すと、その行を表示する

呼び出し元は影響範囲と同じ解析で探すので、実装が複数あるインターフェースからの呼び出しには「実装 2 個」のような印を付けます。はじめて開くときは、Java のソースの解析に時間がかかります。1 つのメソッドについて並べる呼び出し元の候補は 100 個までです。

### `${...}` に入る値

SQL に `${...}` が残った文では、mapper のメソッドの呼び出し元が渡す値をソースから読み取り、文の一覧と詳細の欄に表示します。テーブル名や並べ替えの列を `${...}` で受け取る mapper で、どの値が入るかを調べるときに使います。

- 文の一覧: 行の下に `${table} = sales | sales_archive` のような札を出す。札を押すと、詳細の欄の「${...} の値」に移る。値の決まらない呼び出し元もあるときは「不明あり」を添え、どの呼び出し元でも値が決まらなければ「不明」と出す
- 詳細の欄の「${...} の値」: 変数ごとに、値を受け取る mapper のメソッドの引数と、呼び出し元ごとの値を並べる。行を押すと、ソースのタブでその呼び出しを表示する。定数を渡している行には定数を宣言した行に移るボタンを出す。値が決まらない行にはその理由を出す
- 呼び出し元をさかのぼる: 呼び出し元のメソッドが自分の引数をそのまま渡しているときは、「呼び出し元をさかのぼる」を押すと、そのメソッドの呼び出し元が渡す値を表示する。`if (sort == null) { sort = "id"; }` のように引数を途中で入れ直しているときは、入れ直す値（`id`）も並べ、検索の対象にも入れる。1 行にいくつものメソッドを書いたファイルでは、さかのぼらない。押すたびに 1 段ずつさかのぼる。呼び出し元の無いメソッドが API などの入口なら、そのことを表示する
- 文の一覧の札には 6 段までさかのぼって見つけた値も含める。さかのぼるときは影響範囲と同じ呼び出しの木を使う。木を作り終えるまでは札の横に「さかのぼり中…」と出す
- `<select>${sql}</select>` のように SQL の全体を `${...}` で受け取る文は、呼び出し元が渡す SQL（文字列や定数で値が決まるもの）から、文のテーブルと列を取り出す。検索とテーブルの絞り込みもその SQL で行い、そのことを詳細の「注意」に書く。値の決まらない呼び出し元が渡す SQL は含まない。呼び出し元が渡す SQL が 50 通りより多いときは、先頭の 50 通りだけを使い、そのことも「注意」に書く
- テーブル名や列を `${...}` で受け取る文は、呼び出し元が渡す値（文字列や定数で値が決まるもの）を `${...}` に入れた SQL も構文解析し、そのテーブルと列を文のテーブルと列に足す。MyBatis が実行する SQL と同じように解析するので、`ORDER BY ${orderBy}` に `c.name` を渡すと、別名 `c` のテーブル `customers` の列になる。`${table}` のような元の名前も残すので、値の決まらない呼び出し元の分は元の名前で探せる。値の組み合わせは 1 つの文につき 64 通りまで解析し（それを超えるときは、どの値も 1 回ずつ入れた SQL を解析し）、打ち切ったときと構文解析できなかったときは、そのことを詳細の「注意」に書く

`${名前}` と mapper のメソッドの引数は MyBatis と同じ規則で結び付けます。

- `@Param` を付けた引数は `@Param` の名前で、付けない引数は引数名（`-parameters` を付けてコンパイルしたときの名前）で結び付ける。`param1`、`param2` … の名前でも結び付ける
- `@Param` を付けない引数が 1 つだけで、その型が `String` や数のような値の型なら、`${...}` の名前に関係なくその引数の値を使う。SqlSession のメソッドに文の id と一緒に渡す値も同じ
- Provider の文で、Provider のメソッドの引数が `${式}` として残ったものは、Provider のメソッドの引数の名前（`@Param` の名前か引数名）で、mapper のメソッドの引数に結び付ける
- MyBatis と同じく、`<bind>` で作る名前は引数より先に探す。`value` が文字列だけ（`'users'`）ならその値に、引数の名前かそのプロパティだけ（`table`、`cond.table`）ならその引数の値にする。`'log_' + year` のようにつないだ式、`flag ? 'a' : 'b'` の両側、数、クラスの定数（`@com.example.Tables@USERS`）、ほかの `<bind>` の名前も値にする。メソッドの呼び出しなど、ほかの式は値をたどらない。同じ名前の `<bind>` が `<choose>` の分岐ごとにあるときは、すべての `value` を値の候補にする。`<if>` の中にだけある `<bind>` は、`<if>` が偽のときに使う同じ名前の引数の値も候補にする。`<foreach>` の中だけで使う item と index の名前は collection の要素なので、値をたどらない
- `${_parameter.x}` は引数の `x` と同じ値としてたどる。`${_parameter}` は、引数が 1 つで文字列や数の型ならその値をたどり、ほかの型と複数の引数ではたどらない。`${_databaseId}` はデータベースの種類の名前なので、値をたどらない

値として読むのは、次の式です。推測はしないので、ここに無い式は「値が決まらない」と表示します。

- 文字列、数、真偽値のリテラル。`null` は、MyBatis と同じく空の文字列になる（`"a" + null` のように文字列につなぐと `null` の文字になる）。`(char) 98` や `double` の変数に入れた `3` のように、数や文字の型が変わるものは値が決まらないとする
- `final` のフィールドの定数（同じクラス、ほかのクラス、static import、インターフェースの定数）と、enum の定数。初期値を書かない `final` のフィールドは、コンストラクターで代入した値を使う（`this.column = byAge ? "age" : "name";`）。引数を代入したもの（`this.column = column;`）は値が決まらないとする
- それらを `+` でつないだ式、`toUpperCase()` などの文字列のメソッド、`String.format` と `formatted`（書式の `%s` と `%d`。`%1$s` のような引数の番号と、幅の指定を含む）、enum の `name()`。enum の型の変数の `kind.name()` はその enum のすべての定数を値の候補にする
- enum の定数の `final` のフィールド（`Sort.NAME.column`）と、フィールドを返すだけのメソッド（`Sort.NAME.getColumn()`。Lombok の `@Getter` が作るものを含む）。値はフィールドの初期値か、コンストラクターでフィールドに入れる引数に定数が渡す値（`NAME("name")` の `"name"`）を使う。enum の型の変数（`sort.getColumn()`）は、すべての定数の値を候補にする。`var sort = Sort.NAME;` のように型を書かない変数も初期値の enum の型の変数として読む。定数ごとにメソッドを上書きしているものは、値が決まらないとする
- 条件演算子（`条件 ? a : b`）と switch 式。すべての値が決まるときは、すべてを値の候補にする
- ローカル変数。呼び出しの前に必ず通るところで最後に入れた値を使い、そのあとに `if` などの中で入れた値も候補にする（`if` と `else` で入れたなら両方）。`+=` などで値を足す変数は値が決まらないとする
- 拡張 for 文と `forEach(t -> ...)` の変数。`List.of("a", "b")` や `new String[] {...}` のように要素を並べて書いたものと、それを入れた変数と `final` のフィールドなら、すべての要素を値の候補にする。要素をあとから変えるかもしれないものは値が決まらないとする
- 設定ファイルの値を入れるフィールドと引数（`@Value("${app.table}")` など）と、`env.getProperty("app.table")` のような呼び出し。設定ファイルやプロファイルによって値が違えば、すべてを値の候補にする
- 同じクラスの `private`、`static`、`final` のメソッドの戻り値。`return` に書いた値がすべて決まるときは、すべてを値の候補にする

Map や Entity を渡すときは、`${orderBy}` に Map のキー `orderBy` の値を、`${sortColumn}` や `${cond.sortColumn}` に Entity のプロパティ `sortColumn` の値を使います。値は mapper を呼ぶメソッドの中で入れたものを読みます。

- `Map.of("orderBy", "name")`、`Map.ofEntries(...)`、`Collections.singletonMap(...)` で作った Map
- builder で作った Entity（`Cond.builder().sortColumn("name").build()`）
- `new` で作った Entity とレコードに、コンストラクターで渡した値（`new Cond("name")`）。`this(...)`、`super(...)`、Lombok の作るコンストラクターも読む
- ローカル変数か引数の Map や Entity に、mapper を呼ぶ前に `put` や setter（`setSortColumn("name")`）で入れた値。mapper の呼び出しを囲むブロックの中で入れた値は、最後に入れたものを使い、そのあとに `if` やループの中で入れた値も候補にする。ループの中で mapper を呼ぶときは、呼び出しのあとで同じループの中で入れた値も候補にする。ラムダ式の中で入れた値は、いつ動くか分からないので、いつも候補に含める
- 囲むブロックの中で 1 度も入れていなければ、入れなかったときの値も候補にする。入れなかったときの値は、`new HashMap<>()` なら空の文字列、`new Cond()` ならそのクラスのフィールドの初期値（初期値を書いていなければ空の文字列）

次のときは、値が決まらないとします。

- その変数をほかのメソッドやコンストラクターに渡している。変数に値を入れ直している
- その変数の値をほかの変数、フィールド、配列にも入れている（`Map<String, Object> other = params;`）。そこから値を変えられるため
- Entity の、setter でないメソッド（`cond.reset()` など）がそのプロパティの値を変えるかもしれない
- `putAll` や `remove`、`keySet().removeIf(...)` などで Map を変えている。キーが変数の `put` を使っている
- Entity の getter がフィールドの値をそのまま返さない。setter が引数をそのままフィールドに入れない（MyBatis は値を getter で読むので、getter で値を変えると SQL に入る値も変わる）
- 入れなかったときの値を使うのに、そのクラスか親のクラスに、初期化ブロックか、`if` の中などで値を入れるコンストラクターがある

キーやプロパティの中の、さらに中の値（`${address.city}`、`${cond.address.city}`）は値をたどりません。

ほかのクラスのメソッドと、子クラスで上書きできるメソッドの戻り値、`final` でないフィールド、メソッド参照での呼び出しは、値をたどりません。

### 影響範囲

一覧の上の「影響範囲」を押すと、検索に一致した文を呼び出している Java のメソッドから、呼び出し元を入口までさかのぼった結果を表示します。テーブルや列を変えるときに、影響する API や処理を調べるのに使います。たとえば検索欄に `update:users` と書くと、`users` を更新する文から、その文を使う API までの経路が分かります。

- 入口は次のメソッド。テストは「テストも入口にする」を選んだときだけ表示する
  - API: `@GetMapping` などを付けたメソッド（クラスの `@RequestMapping` のパスとつないで表示する）、JAX-RS の `@GET` などを付けたメソッド（クラスとメソッドの `@Path` をつなぐ）、Micronaut の `@Get("/users")` などを付けたメソッド、サーブレットの `doGet` など。Spring for GraphQL の `@QueryMapping` など、`@ExceptionHandler`、フィルターの `doFilter` と `doFilterInternal`、`HandlerInterceptor` の `preHandle`、Spring Security の `loadUserByUsername`、`ConstraintValidator` の `isValid` などもここに入れる。パスに書いた定数は値にし、値が決まらなければ式のまま表示する
  - 定期実行: `@Scheduled`、XXL-JOB の `@XxlJob`、Quartz のジョブの `execute(JobExecutionContext)`
  - バッチ: Spring Batch の `Tasklet` の `execute`、`ItemReader`、`ItemProcessor`、`ItemWriter` の `read`、`process`、`write`、`@BeforeStep` や `JobExecutionListener` の `afterJob` など
  - イベント: `@EventListener`、`@KafkaListener` など。`MessageListener` や RocketMQ の `RocketMQListener` を実装したクラスの `onMessage`。JPA がエンティティを読み書きするときに呼ぶ `@PrePersist`、`@PostLoad` などのメソッドもここに入れる
  - 起動時: `@PostConstruct`、`CommandLineRunner` と `ApplicationRunner` の `run`、`InitializingBean` の `afterPropertiesSet`
  - AOP: `@Aspect` を付けたクラスの `@Around`、`@Before`、`@After`、`@AfterReturning`、`@AfterThrowing` のメソッドと、`MethodInterceptor` の `invoke`。対象のメソッドを絞る式（`@annotation(log)` など）を表示する。対象のメソッドを呼ぶ API までは、フィルターと同じくたどらない
  - `main`、テスト（`@Test` など）
- 入口を開くと、入口から文までの呼び出しの経路を表示する。経路は文ごとにいちばん短いものを 1 つ表示する。メソッドを押すと、右の欄の「ソース」のタブにそのファイルを表示する。文を押すと、その文を右の欄の「SQL」のタブに表示する
- 経路の右の「コードを読む」を押すと、その経路のメソッドのコードを、右の欄の「呼び出しの流れ」のタブに、文に近いメソッドから順に並べる。呼び出し元が 2 つ以上あるメソッドでも、経路のメソッドを選んで開く
- 「呼び出し元が見つからないメソッド」には、さかのぼった先で呼び出し元が見つからないメソッドを表示する。JSP やほかのモジュールから呼ぶメソッド、リフレクションで呼ぶメソッドなどがここに入る
- 「呼び出し元が見つからないメソッド」のうち、private のメソッドには「private」の印を付け、見出しに「うち private 2」のようにその数を書く。private のメソッドは同じクラスの中からしか呼べないので、呼び出し元が見つからなければ、使われていない可能性が高い。ただし、直列化の `readObject` のように JVM が呼ぶメソッドや、フレームワークがアノテーションを見てリフレクションで呼ぶメソッドは、コードに呼び出しが無くても呼ばれる。Markdown ではメソッドの名前のあとに、CSV では入口の種類の列に「private」と書く（CSV の「文から呼び出し元へ」の行では、印の列に書く）
- 「文から呼び出し元へ」では文から 1 段ずつ呼び出し元を開いてたどれる
- 「Markdown をコピー」を押すと、入口と経路を Markdown でコピーする。「文から呼び出し元へ」の木も入れ子のリストにして入れる。Issue やレビューのコメントに貼れる。呼び出し元が見つからない文の注意と、経路に入っていない呼び出しがあることの注記（[警告](#警告)）も、末尾に「※」で入れる
- Markdown と CSV の「文から呼び出し元へ」では、1 つの文の木に同じメソッドが 2 回目に出てきたときは、そのメソッドの呼び出し元を書かずに「呼び出し元は上と同じ」と書く。行の数は Markdown では 3,000 行まで、CSV では 100,000 行までにする

呼び出し先は「呼び出し元」と同じく、型を厳密には調べず、変数を宣言した型の名前と import から決めます。そのうえで、次のようにたどります。

- インターフェースや親クラスの型の変数からの呼び出しを、実装したクラスや子クラスのメソッドの呼び出しにも数える（`UserService` の変数から `UserServiceImpl` のメソッドへ）。子クラスが親クラスから受け継いだメソッドも数える（`class ItemService extends AbstractCrudService implements CrudService` なら、`CrudService` の変数から `AbstractCrudService` のメソッドへ）。Java と同じく、親クラスのメソッドはインターフェースの default メソッドより先に動き、default メソッドが複数あるときは、ほかの候補のインターフェースを継承した、より具体的なインターフェースのものが動くものとする
- 親クラスで宣言したフィールドの型と、親クラスのメソッドもたどる
- static import したメソッドの呼び出し（`import static com.example.Util.touch;` のあとの `touch(...)`）は、Java と同じく、呼び出したクラスとその親クラスに同じ名前のメソッドが無いときに、import したクラスのメソッドの呼び出しにする
- Spring が Bean を入れるフィールドからの呼び出しは、Spring と同じ順に Bean を選び、その Bean のクラスで動くメソッドだけを呼ぶものとして数える。Bean を入れるフィールドとして見るのは、`@Autowired`、`@Inject`、`@Resource` を付けたフィールドと、Bean のクラスの、static でなく初期値を書いていないフィールド（コンストラクターで受け取るフィールドなど）。コンストラクターの引数を `this.target = mailNotifier;` のように別の名前のフィールドに入れるときは、引数に付けた `@Qualifier` と引数の名前を、そのフィールドの Bean を選ぶのに使う。`@Autowired` などを付けた setter で受け取るフィールドも同じに扱う。Bean ではないクラスのフィールドには、Bean ではない実装も入りうるので、すべての実装を数える
- Bean を選ぶ順は `@Qualifier`、`@Named`、`@Resource` に書いた名前、型の Bean が 1 つだけのときのその Bean、`@Primary` の Bean、フィールドの名前と同じ名前の Bean。名前を書かない `@Resource` はフィールドの名前と同じ名前の Bean を選び、その名前の Bean が無ければ型で選ぶ。Bean として見るのは、次のクラス。型の Bean が 1 つも見つからないときは、すべての実装を数える
  - `@Service` や `@Component` などを付けたクラスと、それらを付けたアノテーション（`@Service` を付けた `@UseCase` など）を付けたクラス
  - `@Bean` のメソッドが返すクラス（戻り値の型と、`return` で返す `new` のクラス）。`@Bean` のメソッドに付けた `@Primary` と `@Qualifier` も読む
  - Spring の XML の設定ファイル（ルート要素が `<beans>` のファイル）の `<bean class="...">` で登録したクラス。`<property name="printer" ref="inkPrinter"/>` で入れる Bean は、そのプロパティの setter が値を入れるフィールドの `@Qualifier` と同じに扱う
- `NotifyService s = new SmsNotifyService()` のように、`new` で作ったクラスが分かる変数からの呼び出しは、宣言の型ではなくそのクラスのメソッドの呼び出しにする。ただし、あとで別のものを代入する変数は宣言の型にする。フィールドで `new` のクラスを使うのは、final か、private でクラスの中で代入しないフィールドだけ。`holder.new Inner()` のように外側のオブジェクトから作る内部クラスは、外側の変数の型の中のクラス（`Holder.Inner`）にする
- `new` で作った Runnable、Callable、Thread、TimerTask のクラスは、作った場所から `run()` や `call()` を呼ぶものとする（`executor.execute(new ExportTask())` など）。フォルダの外の型（`Comparator`、`Function`、`Iterator` など）のメソッドを `@Override` で上書きしたクラスも、`new` で作った場所からそのメソッドを呼ぶものとする。渡した先で実際に呼ばれるかは調べない。作っただけで、どこにも渡さないものは除く。Spring の `TransactionCallback` と `TransactionCallbackWithoutResult` のクラスも、作った場所から `doInTransaction(...)` や `doInTransactionWithoutResult(...)` を呼ぶものとする
- メソッドの戻り値からの呼び出し（`getService().find()`、`UserDao.getInstance().find()`、`dao().repo().load()`）は、呼んだメソッドを宣言した戻り値の型で呼び出し先を決める。戻り値の型がフォルダの外の型や型引数（`T`）のときはたどらない。ただし、引数に渡したクラスの型を返すメソッド（`getMapper`、Spring の `getBean`、フォルダの中で `<T> T bean(Class<T> type)` のように書いたメソッド）は、戻り値の型を引数のクラスにする（`Beans.get(UserService.class).find()` なら `UserService` の `find` を呼ぶものとする）。フォルダの中で `<T> T getAopProxy(T invoker)` のように書いた、渡した値と同じ型を返すメソッドは、戻り値の型を渡した値の型にする（`SpringUtils.getAopProxy(this).find()` なら、書いたクラスの `find` を呼ぶものとする）
- resultMap のネストした select で実行する文は、その resultMap を使う文と同じ経路でたどり、経路に「UserMapper.findUserWithRoles（resultMap）」のような印を付ける。Markdown と CSV の経路では文の手前に「→ コードが呼ぶ文の id（resultMap）」を書く
- `publishEvent(new OrderCreated())` のように発行したイベントは、そのクラスか親クラスを受け取るメソッド（`@EventListener`、`@TransactionalEventListener`、`ApplicationListener` の `onApplicationEvent`）を、発行した場所から呼ぶものとする。イベントを受け取るメソッドは入口としても表示する。イベントのクラスがフォルダの中に無いときと、変数の型からイベントのクラスが分からないときは、受け取るメソッドを呼ぶものとはしない
- インターフェースや親クラスの型からの呼び出しのうち、実際に動くメソッドの候補が 2 個以上あるものには「実装 2 個」のような印を付ける。印の付いた呼び出しは、そのメソッドを呼ぶとは限らない。Markdown と CSV の経路には「→（実装 2 個）」と書く
- 呼び出し元の検索で「namespace 不明」、「オブジェクト不明」、「実装不明」の印を付けた呼び出し（[呼び出し元](#呼び出し元)）は、経路と「文から呼び出し元へ」にも同じ印を付ける。Markdown と CSV の経路には「→（namespace 不明）」と書く
- ラムダや無名クラスの中の呼び出しは、それを書いたメソッドからの呼び出しにする。型を書かないラムダの引数は、`notifiers.forEach(n -> n.send())` の `List<NotifyService> notifiers` のように、変数の型引数から型を決める（`stream()` や `filter(...)` をつないだ式と、Map の `forEach((k, v) -> ...)`、`values()`、`keySet()` を含む）。型が分からない引数からの呼び出しはたどらない
- フィールドに入れたラムダ、メソッド参照、無名クラスの中の呼び出しは、それを書いた場所のほかに、そのフィールドを使う場所からも呼ぶものとする。`actions.put("save", this::save)` のように Map や List に入れたもの、`registry.register("save", this::save)` や `new Button(this::click)` のように渡した先のクラスがフィールドに入れるもの、enum の定数の引数（`SAVE(() -> ...)`）、レコードの成分を読む。どの関数を呼ぶかはキーなどで決まるので、同じフィールドに入れた関数をすべて呼ぶものとし、2 個以上あれば「実装 2 個」のような印を付ける。`return actions;` のようにフィールドを返すだけのメソッドは、それを呼んで値を使う場所から呼ぶものとする
- 関数型（`Function`、`Supplier` など）の Bean を入れるフィールドからの呼び出しは、その型を実装した Bean のクラスと、ラムダなどを返す `@Bean` のメソッドを呼ぶものとする
- コードに書いていないが Java が呼ぶメソッドのうち、try-with-resources の `close()`、拡張 for 文と `forEach` の `iterator()`、文字列につないだ値と、`String.valueOf`、`append`、ログの出力などに渡した値の `toString()` を読む（`result.error(data)` のような、フォルダの中のクラスが自分で宣言したメソッドに渡した値は除く。ライブラリのクラスから受け継いだ `error(...)` は読む）
- `new` で書いたコンストラクターの呼び出しと、`this(...)`、`super(...)` もたどる。`super.find()` は親クラスのメソッドだけを呼ぶものとして数える
- インターフェースのメソッドに付けたマッピング（OpenAPI Generator で作るインターフェースなど）は、実装したメソッドの入口にする。`@FeignClient` を付けたインターフェースのマッピングは入口にしない。Retrofit の `@GET("users")` のように値を書いた `@GET` も、API を呼ぶ側のものなので入口にしない
- API のパスの先頭にはメソッドを動かすコントローラーの `@RequestMapping`（JAX-RS では `@Path`）のパスを付ける。共通のコントローラーの抽象クラスに書いたマッピングは、それを継承したコントローラーごとのパスを並べる（`GET /items/{id}, /orders/{id}`）
- 呼び出し先のメソッドは名前と引数の数で決める。引数の数が同じオーバーロードは区別しない
- 型変数で宣言した変数（`class BaseCtl<S extends Svc>` の `S service`）からの呼び出しは、子クラスが書いた型引数（`class ACtl extends BaseCtl<ASvc>` の `ASvc`）のメソッドの呼び出しにする。型引数を書いた子クラスが無い型変数と、メソッドの型変数（`<T extends Svc> void f(T t)`）は、上限の型（`Svc`）の変数と同じにたどる
- フィールドの初期値と初期化ブロックの中の呼び出しもたどる。static でないものは `new` でそのクラスを作る呼び出しから呼ぶものとする。static のものは「クラスの名前（static の初期化）」という名前の、呼び出し元の無いメソッドにする。enum の定数の引数の中の呼び出し（`DO_NOTHING(I18nUtil.getString("..."))`）と、定数を作るときのコンストラクターの呼び出しも、この static の初期化から呼ぶものとする（引数に書いたラムダの中の呼び出しは、そのラムダを入れるフィールドを使う場所からも呼ぶものとする）。ラムダかメソッド参照を入れたフィールド（`Runnable task = () -> ...;`）は「クラス.フィールド（フィールドのラムダ）」というメソッドにし、同じクラスかその外側のクラスでそのフィールドを書いたところ（`task.run()`、`executor.submit(task)`、`return task;`）から呼ぶものとする。そのフィールドを書いたところが同じファイルに無ければ、ほかのフィールドの初期値と同じく `new` から呼ぶものとする。呼び出し元の一覧ではフィールドの初期値の中の呼び出しを「クラス.フィールド」と表示する。レコードのコンパクトコンストラクターと、enum の定数ごとに書いたメソッドの中の呼び出しもたどる
- AOP の設定で差し替えた実装はたどらない。`@Profile` や `@Conditional` で切り替える Bean はどれも Bean として数える。型引数（`Repository<User>` と `Repository<Order>`）では Bean を区別しない

はじめて影響範囲を表示するときに、読み込んだフォルダの Java のソースをすべて解析します。Java のファイルが 3,600 個のプロジェクトで試したときは、5 秒ほどかかりました。調べる文はファイルの順に 500 件までです。打ち切ったときは画面と出力したファイルにそのことと全体の件数を出します。さかのぼる深さは 15 段までで、1 つの文からたどるメソッドは 20,000 個までです。

### 条件を組み立てる

検索欄の左の「条件を組み立てる」を押すと、絞り込みの条件を選んで作るダイアログが開きます。条件を 1 行ずつ並べ、すべての条件に合う文を探します。検索欄にすでに絞り込みの条件があれば、その条件を 1 行ずつ読み込んで開くので、そのまま直せます。

1. 条件の行で、列で絞り込むか、テーブルで絞り込むか、「そのほか」の条件（文の書き方、構文解析、呼び出し元、databaseId、ファイル）で絞り込むかを選ぶ
2. 列とテーブルの条件では、テーブルと列を入れる。入力欄には読み込んだ文に出てくるテーブルと列が候補として出る。列を空欄にすると、そのテーブルのどれかの列を探す。読み込んだ文に出てこない名前を入れると、そのことを知らせる
3. 列なら、列を書いた句（WHERE、SELECT、SET など）を選ぶ。2 つ以上選ぶと、そのどれかに書いた文を探す。選ばなければ、どこに書いた列でも探す。テーブルなら、操作（SELECT・INSERT・UPDATE・DELETE）を選ぶ。SELECT には副問い合わせで読む文も、UPDATE には `ON DUPLICATE KEY UPDATE` や `ON CONFLICT ... DO UPDATE` を書いた INSERT も、DELETE には TRUNCATE も含む。MERGE は WHEN に書いた操作で数える。「そのほか」なら、条件の種類を選び、文の書き方（`source:`）、構文解析（`parse:`）、呼び出し元（`called:`）は当てはまるものを選ぶ。文の書き方は 2 つ以上選ぶと、そのどれかの文を探す。databaseId（`db:`）とファイル（`file:`）は名前を入れる
4. その条件に合う文を結果から除くときは、「合う文を除く」を選ぶ
5. 条件を増やすときは「＋ 条件を足す」を押す。行ごとに、その条件の説明と、その条件だけで当てはまる文の数が出る。ダイアログの下には、すべての条件に合う文の数が出る
6. 「この条件で検索」を押す。検索欄の絞り込みの条件を、組み立てた条件に置き換えて探す。検索語は検索欄に残す

テーブルを決めずに、操作や句だけで絞り込むこともできます。テーブルの条件で操作（UPDATE など）を選んでテーブルを空欄にすると、どれかのテーブルを更新する文（`update:*`）を探します。列の条件で句（JOIN など）を選んでテーブルと列を空欄にすると、その句にどれかの列を書いた文（`join:*`）を探します。JOIN の ON や USING に列を書かない結合（CROSS JOIN、NATURAL JOIN、`FROM a, b` のようにカンマで並べた結合）は `join:*` に入りません。`update:*` には、行を更新する INSERT（`ON DUPLICATE KEY UPDATE` など）と MERGE も入ります。UPDATE 文だけに絞り込むときは、検索欄の下の SELECT・INSERT・UPDATE・DELETE のボタンで UPDATE だけを選びます（Ctrl を押しながらクリック）。

異なる条件のどれかに合う文（「users を更新する文」または「orders を読む文」）は探せません。1 つの条件の中では、テーブルや列の名前を `users|accounts` のように `|` で区切ると、どれかの名前に合う文を探せます。

次の条件は 1 行の条件にできないので、検索欄にあれば、組み立てた条件と合わせてそのまま残します。

- 列の条件で、`|` で区切った名前がテーブルと列のすべての組み合わせになっていないもの（`col:users.id|orders.name`、`col:email|users.id`）
- `parse:ok|ng` や `called:yes|no` のように、1 つしか選べない条件に 2 つ以上の値を書いたもの
- 文の書き方、構文解析、呼び出し元の条件に、選べない値を書いたもの

### SQL の一覧

検索に一致した文を、並び順に合わせた見出しでまとめて表示します。「ファイルの順」ではファイル、「namespace.id の順」では namespace、「種類の順」では SELECT などの種類が見出しになります。見出しの右の数は、その下に並ぶ文の数です。見出しの下の文がすべて同じ書き方なら、「MyBatis XML」などの札は見出しにだけ付けます。

- ファイルの見出しの名前を押すと、「SQL」のタブにファイルの全体を表示する。じょうごの絵のボタンを押すと、そのファイルの文に絞り込む
- 文の行を押すと、右の欄に詳細を表示する。ダブルクリックか Enter でファイルを開く。行にマウスを乗せると、ファイルを開くボタンと、文のメニューを出す「…」が右上に出る。テーブルが多いときは「＋12」のようにまとめ、押すと残りも表示する

### ファイルの一覧

左端に、読み込みで読んだファイル（XML、Java のソース、properties）をフォルダごとに一覧にします。SQL を書いたファイルは色の付いた印と太字の名前で表示します。SQL の無いファイル（mapper ではない Java のクラスや、`<sql>` だけの mapper XML など）は、枠だけの印と薄い色の名前で表示します。ファイルの一覧の上の「隠す」を押すと一覧を隠し、SQL の一覧の上の「ファイル一覧」を押すと、また表示します。

- SQL を書いたファイルとフォルダの右の数は、検索に一致した文の数。一致した文の無いファイルは薄く表示する。「SQL のあるファイルだけ」を選ぶと SQL の無いファイルを隠し、「一致のあるファイルだけ」を選ぶと一致した文の無いファイルを隠す。それぞれの横の数は、当てはまるファイルの数
- SQL を書いたファイルを押すと、「SQL」のタブにファイルの全体を表示し、ファイルの中の検索に一致した最初の文を選ぶ。SQL の無いファイルを押すと、「ソース」のタブにファイルを表示する
- フォルダを押すたびに、開いた状態と閉じた状態が切り替わる。「すべて開く」と「すべて閉じる」で、すべてのフォルダをまとめて開け閉めする。中のファイルが無く、フォルダが 1 つだけのフォルダは、`com/example` のように 1 行にまとめる
- SQL を書いたファイルとフォルダの行にマウスを乗せると、文の数の代わりに、じょうごの形の絞り込むボタンが出る。押すと、そのファイルか、そのフォルダの下のファイルの文だけを一覧に出す（`file:` の条件を検索欄に足す）
- 上の入力欄にファイル名の一部を入れると、名前で絞り込む。絞り込んでいるあいだは、フォルダをすべて開いて表示し、開け閉めはできない
- キーボードでは ↑ ↓ で行を移り、→ ← でフォルダを開け閉めし、Enter で押したときと同じようにファイルを表示する

### 詳細の表示と操作

右の欄の「SQL」のタブに、一覧で選んだ文の詳細を表示します。CRUD 表、列の使われ方の表、影響範囲に切り替えても、詳細には SQL の一覧で選んだ 1 文を表示したままにします。そのあいだは、表が一致したすべての文を数えているのに対して、詳細はその 1 文だけのものです。この違いが分かるように、詳細のタブの右に「一覧で選んだ 1 文」と表示します。

- 図: 左から、呼び出し元、文の種類、文が使うテーブルを線でつないで並べる。呼び出し元を押すと、「ソース」のタブに呼び出している行を表示する。数が多いときは一部だけを並べ、残りの数を「＋12」のように出す。押すと残りも表示する。欄が狭いときは縦に並べる
- テーブル: 操作（C / R / U / D）と列の名前を表示する。列の名前は、その列を書いた句ごとに分ける。じょうごの絵のボタンを押すと、そのテーブルを使う文に絞り込む。テーブルか列の名前を押すと、操作や句ごとに絞り込むメニューを出す。どのテーブルの列か決まらない列は、「テーブルが決まらない列」にまとめる。`<choose>` のある文は分岐ごとに SQL を作って解析する
- ${...} の値: SQL に残った `${...}` に、呼び出し元が渡す値を表示する（[`${...}` に入る値](#-に入る値)）
- 注意: 構文解析できなかったこと、Provider から推定した SQL であること、`lang` 属性の指定などを、図の上に ⚠ の印を付けて表示する。1 行に収まらない分は「…」にし、押すと全文を表示する
- 展開した SQL / 元の XML（元の Java）: Provider の文では mapper のメソッドのあとに Provider のメソッドのソースを続けて、それぞれのファイルの行番号で表示する
- ファイル全体: 文を書いたファイルの全体を表示する。ファイルの中の文ごとに、先頭に種類と id を書いた行を入れ、押すとその文を選ぶ。選んでいる文の行には色を付ける。4 MB を超えるファイルは表示しない
- ファイルを開く: 文を書いたファイルを開く。既定では Windows でその拡張子に関連付けたアプリで開く。「設定」でエディタのコマンドを指定すると、そのエディタで文の開始行を開く
- フォルダの絵のボタン: エクスプローラーでファイルのあるフォルダを開き、ファイルを選んだ状態にする
- コピー: 表示している SQL かソースをコピーする
- 条件: 条件に当てはまるときだけ SQL に入る範囲に色を付け、その頭に「name != null のとき」のような札を表示する。`<choose>` は「どれか 1 つ」、`<foreach>` は「ids の数だけ繰り返す」、`<include>` は「共通の SQL」の札になる。札にマウスを乗せると説明を表示する。札はこのツールが付けた印で、実行する SQL には入らず、「コピー」を押しても、範囲を選んでコピーしても入らない。オフにすると色と札を消す。このときもすべての分岐の SQL が並ぶ。コマンドラインの `--annotated` では、条件を `/*IF name != null*/ ... /*END IF*/` のようなコメントで出力する
- 折り返す: 長い行を折り返して表示する。既定ではオン。折り返した続きはその行の字下げより 2 文字右から始める。外したときは横に動かして読む。横に動かしても行番号は見えたままになる

### ソースのタブ

呼び出し元か影響範囲のメソッドを押すと、右の欄の「ソース」のタブにそのファイルを色付けして表示し、その行に移ります。ファイルの一覧で SQL の無いファイルを押したときも、このタブに表示します。タブには表示しているファイルの名前を出します。このタブは一覧で選んだ文とは連動しないので、選んだ文とは別のファイルを表示していることがあります。Java のソースではキーワード、型、メソッドの宣言と呼び出し、定数、アノテーション、Javadoc のタグ、文字列の中のエスケープを色分けします。SQL を書いた文字列（大文字の SELECT や WHERE などを含む文字列）では、SQL の語と `#{...}`、`${...}` にも色を付けます。一覧で文を選ぶと「SQL」のタブ（「呼び出しの流れ」のタブを表示していれば、そのタブ）に切り替わり、「ソース」のタブを押すと、前に表示していたファイルの同じ場所に戻ります。

- Java のソースでは、文を呼んでいる行（Service から mapper のメソッドを呼ぶ行など）の行番号の横に橙色の線を引く。行番号を押すと、その文を「SQL」のタブに表示する。1 行で 2 つ以上の文を呼んでいるときは、文を選ぶメニューを出す。影響範囲や呼び出しの流れで呼び出しの木を作る前に開いたファイルでは、呼び出し元の検索で見つけた行にだけ線を引く
- 語を押すと、ファイルの中の同じ語に色を付け、下の欄にその語が出てくる行と定義の候補を並べる。行の一覧では、変数、引数、メソッドなどを宣言した行に「宣言」、値を代入した行に「代入」の印を付ける。行を押すと、その行に移る
- 定義の候補はメソッドの呼び出しなら呼び出し先のメソッド、クラスの名前ならそのクラスの宣言。インターフェースや親クラスの型の変数からの呼び出しでは、実装したクラスや子クラスのメソッドも並べる。呼び出し先が分からないときは、同じ名前のメソッドをすべて並べる（50 個より多いときは 50 個まで並べ、残りの数を書く）。mapper のメソッドには、そのメソッドの文も並べ、文を押すと「SQL」のタブにその文を表示する
- メソッドの宣言の名前を押すと、定義の候補の代わりに、そのメソッドの文（mapper のメソッドのとき）、そのメソッドが上書きした親クラスやインターフェースのメソッド（「親」）、そのメソッドを上書きした子クラスや実装したクラスのメソッド（「子」）と、呼び出し元を並べる。親と子のメソッドは 50 個、呼び出し元は 200 件まで並べ、それより多ければ並べていない数を書く。インターフェースや親クラスの型の変数からの呼び出しで、このメソッドが動くとは限らないものには「候補」と書く
- Ctrl を押しながら語を押すか、語を押してから F12 を押すと、定義に移る。候補に mapper の文が 1 つだけあれば、その文を「SQL」のタブに表示する。メソッドやクラスの候補が無い変数は、その行から見える宣言のうち、いちばん内側のブロックのもの（フィールドより引数やローカル変数）に移る。候補が 2 つ以上あるときは移らないので、下の欄から選ぶ。メソッドの宣言の名前で移るときは、文が 1 つだけならその文を表示する。文が無く、親と子のメソッドと呼び出し元が合わせて 1 つだけなら、そこに移る
- ツールバーの一覧に、いま表示しているメソッド（XML では文）を出す。移った行が欄に見えていればその行の、見えていなければ欄のいちばん上の行のメソッドを出す。一覧から選ぶと、そのメソッドに移る
- 下の欄の上の縁をドラッグすると、欄の高さを変えられる。変えた高さは次に開いたときも使う
- 「◀ 戻る」「進む ▶」で、前に表示した場所に戻る・進む
- 「エディタで開く」を押すと、「ファイルを開く」と同じ方法でそのファイルを開く。設定でエディタのコマンドを指定していれば、選んだ語の行か、移った先の行を開く

「宣言」と「代入」の印は行の文字の並びから決めます。型を調べないので、`order.status = 1` のように別のオブジェクトのフィールドに代入する行にも「代入」が付きます。定義の候補は影響範囲と同じ解析で探すので、はじめて探すときは Java のソースの解析に時間がかかります。

### キー操作

| キー | 操作 |
|---|---|
| `Ctrl+K` | 検索欄に移動する |
| `Alt+↓` | 検索欄で、検索の履歴を開く |
| `↑` `↓` | 一覧の選択を移動する（検索欄にいるときも使える） |
| `Enter` | 一覧で選んでいる文のファイルを開く。一覧と詳細を 1 つずつ表示しているときは、文の詳細に移る |
| `F3` / `Shift+F3` | 次 / 前の一致に移動する |
| `Esc` | 検索欄を空にする。「ソース」のタブでは、語の色付けをやめる。一覧と詳細を 1 つずつ表示しているときは、詳細から一覧に戻る |
| `F12` | 「ソース」のタブで、選んだ語の定義に移る |
| `Alt+←` / `Alt+→` | 「ソース」のタブで、前に表示した場所に戻る / 進む |
| `Shift+F10` / アプリケーションキー | フォーカスのある所の、右クリックのメニューを出す。メニューの中は `↑` `↓` で移り、`Enter` で選び、`Esc` で閉じる |

### エディタの設定

「設定」でエディタのコマンドを指定します。`{file}` はファイルのパス、`{line}` は文の開始行に置き換わります。

| エディタ | コマンドの例 |
|---|---|
| VS Code | `code -g "{file}:{line}"` |
| Notepad++ | `notepad++.exe -n{line} "{file}"` |
| サクラエディタ | `sakura.exe -Y={line} "{file}"` |

コマンドが PATH に無いときは、実行ファイルを `"C:\Program Files\Notepad++\notepad++.exe"` のように絶対パスで書きます。

### `${...}` の値をたどる設定

「設定」の「SQL に残った `${...}` の値を、呼び出し元からたどる」で、`${...}` に入る値を調べるかどうかを選べます。既定では調べます。呼び出し元をさかのぼるための呼び出しの木は、すべての Java のソースを解析して作るので、大きなプロジェクトでは時間とメモリを使います。読み込みや画面が重いときは外してください。外すと、読み込みのときに値を調べず、呼び出しの木も作りません（影響範囲を表示したときは作ります）。呼び出しの木を作るまでは、詳細の呼び出し元にも呼び出しの木で見つけた呼び出しを足しません。変えた設定は次に読み込んだときから使います。

### 警告

読み込めなかったファイル（解析できない mybatis-config.xml と Spring の XML を含む）、参照先が見つからない include、resultMap の `select` に書いた文が見つからないもの、読み込んだフォルダに無い resultMap を使う文、同じ id の resultMap、重複した id（同じ databaseId のもの）、MyBatis で実行するとエラーになる書き方（`<script>` の中の `<include>`、MyBatis の知らない要素、DOCTYPE や namespace の無い mapper XML など）、意図した SQL にならない書き方（`<where>` の中で `1AND` のように語がつながるところ、取り除かれない `AND(` など）、構文解析に入れきれなかった動的 SQL の分岐があると、右上に「警告」と件数が出ます。押すと一覧を確認できます。

対応の要らない説明は警告と分けて、右上の「お知らせ」に件数を出します。MyBatis-Plus の `BaseMapper` から受け継ぐメソッドの SQL を推定して一覧に入れた mapper（推定したテーブルと一緒に出す。Wrapper に書いた SQL のテーブルや動的なテーブル名のように、推定した SQL に入らないテーブルがあるときは警告に出す）と、`IService` と `ServiceImpl` から受け継ぐメソッドの呼び出しを mapper の文の呼び出し元にしたサービスが、これにあたります。読み込んだときのトーストでは警告の件数だけを知らせます。

このツールが読まないもので、調べ漏れにつながるものも警告に出します。

- Kotlin のソース（`.kt`）。その中に書いた mapper の SQL と mapper の呼び出しは、一覧、呼び出し元、影響範囲に出ない
- MyBatis-Plus、mybatis-plus-join、MyBatis-Flex、通用 Mapper（tk.mybatis）、MyBatis Mapper（io.mybatis）、MyBatis Dynamic SQL の型を継承した mapper。継承するだけでライブラリが作る文（MyBatis-Plus の `selectById` など）は、SQL がソースに無いので、一覧と CRUD 表に出ない。MyBatis-Plus の `BaseMapper` から受け継ぐメソッドは、エンティティから SQL を推定して一覧と CRUD 表に入れる（[MyBatis-Plus の BaseMapper から受け継ぐメソッド](#mybatis-plus-の-basemapper-から受け継ぐメソッド)）。推定した mapper は推定したテーブルと一緒にお知らせに出す（推定した SQL に入らないテーブルがあるときは警告に出す）
- MyBatis Generator の Example のクラス。Example で組み立てる条件（`andNameEqualTo` など）の列は、SQL に `${criterion.condition}` としか書かれないので、列の検索と列の使われ方の表に出ない
- MyBatis-Plus の、実行するときに文へ条件を足すプラグイン（`TenantLineInnerInterceptor`、`DataPermissionInterceptor` と、その条件を決める `TenantLineHandler`、`DataPermissionHandler` など）。足す列と条件（`tenant_id = ?` など）は SQL に書いていないので、XML や注釈の文も含めて、列の検索と列の使われ方の表に出ない
- MyBatis-Plus の `IService` と `ServiceImpl` を継承した型のうち、mapper の文を推定できないもの（テーブルを推定できないときなど）。受け継ぐメソッド（`getById`、`list`、`save` など）の呼び出しは、呼び出し元、影響範囲、CRUD 表に出ない。mapper の文を推定できたものは、受け継ぐメソッドを呼んだ所を型引数の mapper の文の呼び出し元にして、お知らせに出す
- エンティティのクラスが読み込んだフォルダに無い Spring Data のリポジトリ（エンティティが jar の中や別のモジュールにあるとき）。受け継ぐメソッド（`save`、`findById` など）とメソッドの名前から作るクエリの文は作らないので、一覧と CRUD 表に出ない
- SQL の見つからない mapper の呼び出し（[呼び出し元](#呼び出し元)）。mapper ごとに、呼んでいるメソッドと呼んでいる所を書く。この呼び出しで使うテーブルは検索と CRUD 表に出ない
- 文の id の値が決まらない SqlSession の呼び出し（メソッドの戻り値や引数から組み立てた id と、条件演算子の片方の値）。その呼び出しは文の呼び出し元と影響範囲に入らない
- 型が決まらない式から、文の id と同じ名前のメソッドを呼んでいる所のうち、式か、変数に値を入れた式に mapper か dao の語があるもの（`factory.getBean("userMapper").findAll()` など）と、リフレクションで探すメソッドのうち、相手の型が決まらないもの（`dao.getClass().getMethod("insertList", List.class)` の `dao` が `Object` で、渡した所から型を決められないとき）。mapper の呼び出しなら、文の呼び出し元と影響範囲に入らない。Mockito の `verify(...)` と `when(...)`、BDDMockito の `then(...).should()` と `given(...)` から呼ぶ所は、モックを確かめるか置き換えるだけで SQL を実行しないので数えない
- 調べる途中で誤りが起きて、mapper の呼び出しかどうかを決められなかった所（1,000 回以上つないだ式など）
- ストアドプロシージャと、FROM や JOIN に書いた関数の中で使うテーブルと列。テーブルと列の条件の検索、CRUD 表、列の使われ方の表に出ない（文の注意に、呼んでいる名前を表示する）
- SQL の形をした文字列のうち、どの文にも入らなかったもの。使っていない SQL か、読めない渡し方をした SQL なので、書いた場所とテーブルの名前を出す。`" left join orders o on ..."` や `exists (select ...)` や `" and status = ?"` のように、あとからつなぐ部分も調べる。`desc users` や `truncate users` のように、ふつうの文言と見分けにくいものは、読めた SQL のテーブルの名前か、`user_log` のような形の名前を書いたものと、`runSql("...")` のように SQL を渡す名前の所に書いたものだけを数える。同じ SQL を 2 か所に書いていれば、所ごとに数える。ログと例外の文言、`equals` で比べるだけの文字列は数えない。ほかの警告に出した所は、どの文にも無いテーブルの名前だけをお知らせに出す。`src/test` の文字列はお知らせに数だけを出し、Swagger のアノテーションに書いた例は数えない
- `prepareStatement` や `queryForList` のように SQL を渡すメソッドと同じ名前の呼び出しのうち、どの文の呼び出し元でもなく、ほかの警告にも出していないもの。`execute`、`update`、`query`、`createQuery`、`addBatch` はほかのライブラリにも多い名前なので、相手の型が分からないかライブラリの型で、文字列の変数か戻り値を渡しているときだけ

`SHOW TABLES` のように、テーブルの名前の無い SQL を実行している所は、文にしないでお知らせに出します。

SQL の見つからない mapper の呼び出しがあると、CRUD 表、列の使われ方の表、影響範囲の上の件数の行に「SQL の見つからない mapper の呼び出しが 6 か所あります」のような注記と「警告を見る」のボタンを表示します。読めなかったファイル（解析できない mapper XML や Java のソースなど）があるとき、ライブラリの型を継承した mapper かサービスのクラスがあるとき（「MyBatis-Plus が作る文（SQL がソースに無い文）のテーブルは、ここに入っていません。」）、Kotlin のソースがあるとき、列の使われ方の表で Example のクラスがあるとき、ストアドプロシージャか関数を呼ぶ文があるときも、注記を表示します。ストアドプロシージャか関数を呼ぶ文は、CRUD 表と列の使われ方の表では、テーブルと列の条件を除けば検索に一致する文を数えます。SQL の一覧と影響範囲では、そのうちテーブルと列の条件で外れた文を数えます。SQL の一覧の上には「この一覧に入っていない文があります。」と表示し、押すと同じ注記を読めます。

テーブルか列を読み切れない文は、検索の条件に合うはずなのに一致しないことがあります。そのような文があるときは、一覧の上に「条件に合うかもしれないのに、この一覧に入っていない文が 4 件あります。」のように件数を表示します。押すと文の名前が並び、名前を押すと詳細を表示します。CRUD 表、列の使われ方の表、影響範囲の注記と、CLI の出力にも件数を出します。画面の知らせは、名前の並びの下の「この知らせを出さない」を押すか、「設定」の「検索の条件に合うかもしれない文を知らせる」のチェックを外すと出なくなります。選んだ設定はブラウザに保存します。除く条件（`-where:users.mail` など）で検索したときは、読み切れないために除けず、一覧に残っているかもしれない文の件数を表示します（この件数も、知らせを出さない設定にすると出なくなります）。数えるのは次の文です。

- 構文解析できない SQL のある文
- 値の決まらない `${...}` のある文。`ORDER BY ${col}` のように句が分かるものは、その句の検索（`order:`）のときだけ数える。テーブル名が `log_${day}` のように一部だけ決まらないものは、残りの部分が条件に合うときだけ数える。列を読み切れていて、条件の列が無い文は数えない
- MyBatis-Plus の Wrapper を読み切れない呼び出しのある文（`src/test` の呼び出しは除く）と、Map で条件を渡す文
- 「注意」に、列かテーブルが入っていないと書いた文（JPA のすぐに読む関連のテーブルなど）

MyBatis-Plus の型を継承した mapper とサービスのクラスでは、ライブラリが作る文が使うテーブルを、型引数のエンティティから MyBatis-Plus と同じ規則で推定します。エンティティの `@TableName` の名前か、無ければクラス名を小文字とアンダースコアにした名前（`UserInfo` なら `user_info`）を使い、`application.yml` などの `mybatis-plus.global-config.db-config.table-prefix` を前に付けます（`@TableName` に名前を書いたときは、`keepGlobalPrefix = true` のときだけ付ける）。schema（`@TableName` の `schema` か、`db-config` の `schema`）があれば、`app.users` のように前に付けます。Wrapper の `inSql` や `apply`、`exists` などに書いた SQL の `from` と `join` の後ろのテーブルも、MyBatis-Plus の文が使うテーブルとします。`apply(sql, 値...)` の 2 つめからの引数は SQL の `{0}` に入れる値なので、テーブルを探しません。Wrapper かどうかは、変数の宣言の型で決めます。自前の Wrapper のクラスがソースにあれば、MyBatis-Plus の Wrapper を継承しているかを見ます。jar の中にあってソースに無いクラスは MyBatis-Plus のパッケージのものか、名前に Query か Update を含み Wrapper で終わるもの（`MyQueryWrapper` など）だけを Wrapper とします。どの Wrapper をどの mapper に渡すかは調べないので、すべての MyBatis-Plus の文がこれらのテーブルを使うものとします。テーブルを指定した検索（`table:users`、`update:users`、`where:users.email` など）では、これらのテーブルと一致するものだけを注記に数えます。テーブルを指定しない検索と、テーブルを推定できない次のものは、いつも数えます。

- エンティティのソースが無いもの
- `db-config` の `table-format` を設定したとき
- `application.yml` と `application-prod.yml` のように、設定ファイルによって `db-config` のテーブル名にかかわる値（`table-prefix`、`table-underline`、`schema`、`table-format`）が違うとき。1 つの `application.yml` の中で、`---` で区切ったプロファイルごとに値が違うときと、`db-config: { table-prefix: t_ }` のように 1 行に書いたときも、値が分からないので推定しない
- `bootstrap.yml` や `spring.config.import` で、Nacos などの設定サーバーから設定を読むとき。設定ファイルを置いたフォルダを 1 つのアプリとみなし、どのアプリも設定サーバーから読むときだけ推定しない。設定サーバーを使わないアプリ（単体で動かすアプリと、クラウドで動かすアプリがあるプロジェクトの、単体のアプリなど）もあれば、その設定ファイルから推定し、設定サーバーの設定が違えば推定したテーブルも違うことを警告に書く
- Java のコード（`setTablePrefix` など）か Spring の XML でテーブル名の作り方を設定したとき
- Wrapper に変数や定数、メソッドの戻り値で SQL を渡したときと、`"select id from " + table` のようにテーブル名を足して SQL を組み立てたとき
- mapper に書いたメソッド（XML も注釈も無いメソッド）と、`BaseMapper` に無いメソッドの呼び出し
- MyBatis-Plus 以外のライブラリ（mybatis-plus-join の `selectJoinList` など）の文と、SqlSession に渡した文字列の id

動的なテーブル名（`DynamicTableNameInnerInterceptor`、`TableNameHandler`）を使うときは、変える前のテーブル名（エンティティから作る名前）で推定して SQL を一覧に入れます。実行するときに別のテーブルになることがあるので、注記はテーブルを指定した検索でもいつも出します。

推定したテーブルはお知らせか警告の一覧に「UserMapper: users」の形で出すので、実際のテーブルと違うときは、そこで分かります。推定できないときは、その理由と見つけた場所を警告に書きます。

[BaseMapper から受け継ぐメソッド](#mybatis-plus-の-basemapper-から受け継ぐメソッド)の SQL を推定して一覧に入れたメソッドは、注記に数えません。ただし、Wrapper を受け取るメソッド（`selectList` など）は、Wrapper の `inSql` などに書いた SQL のテーブルが推定した SQL に入らないので、そのテーブルを指定した検索では注記に数えます。Wrapper に変数や定数、メソッドの戻り値で SQL を渡したとき（`wrapper.apply(sql)`、`last(orderSql)` など）は、いつも数えます。

## コマンドラインで使う

```powershell
.\cli.bat C:\work\app --word update:users
```

一致した文と、そのテーブル、展開した SQL を表示します。オプションの一覧は `cli.bat` を引数なしで実行すると表示されます。Java を探す順は `start.bat` と同じです。コマンドラインも画面の既定と同じく `${...}` に入る値を呼び出し元から読むので、`table:sales` で `FROM ${table}` の文も探せます。

`--out` を付けると、一致した文を表示する代わりにファイルに出力します。検索の条件と、結果に影響する設定（探し方、文の種類など）は、既定のままのものも CSV 以外のファイルの先頭に入ります。形式は拡張子（`.csv`、`.json`、`.md`、`.html`）で決まります。ファイルに書けないときは理由を表示し、終了コードは 2 です。

```powershell
.\cli.bat C:\work\app table:users --out=users.html
```

## 制限

- 実行時のパラメータは分からないので、表示と検索に使う SQL は、動的 SQL のすべての分岐をつなげて展開する。そのため、`<choose>` を含む文などはそのままでは実行できない SQL になる。構文解析では `<choose>` の分岐ごとに SQL を作る。分岐の組み合わせが 16 通りまでならすべての組み合わせを、それより多ければ、どの分岐も 1 回は入るように選んだ組み合わせを解析する。入れ子の `<choose>` の分岐も外の分岐に関係なく 1 回は入る。SQL を作る回数は 1 つの文につき 64 回までで、それでも入らない分岐があれば警告に出す。`<choose>` を使わずに、同時には真にならない `<if>` を並べた文（`test="sort == 'asc'"` と `test="sort == 'desc'"`、`test="x != null"` と `test="x == null"` など）も、`<if>` を 1 つずつ選んで構文解析する。同時には真にならないと見分けるのは、test が `==`、`!=`、`.equals(...)`、`!` で `null` や文字列と比べる形か、それらを `and` でつないだ形のときだけ
- `<foreach>` は 1 回分だけ展開する
- `#{...}` と、値の分からない `${...}` は、そのまま残す。構文解析では `${...}` をテーブル名や列名の位置の値として扱う。MyBatis Generator の `${criterion.condition} #{criterion.value}` のように、`${...}` のすぐあとに値を書いたところは、`${...}` に列と演算子（`name =` など）が入るものとして読む。この `${...}` は列の使われ方の表に `users.${criterion.condition}` のような列として出る
- `${...}` に入る値として表示するのは、見つけた呼び出し元が渡す値だけ。リフレクションのように、呼び出し元として見つけられない呼び出しの値は含まない。さかのぼって見つけた値には、インターフェースの実装が複数あるときのように、実際にはこの文まで届かない値が混じることがある
- テーブルの検索と CRUD 表で `${...}` の代わりに使うのは、mapper を呼ぶ行で値が決まるもの（文字列や定数）だけ。呼び出し元の引数をそのまま渡す呼び出しで、さかのぼって見つけた値は使わない。ただし、そのメソッドが自分自身を呼んで渡す値は使う。共通の DAO を通して SqlSession に渡す値も読まない
- Provider の SQL はソースから推定したもの。実行時の条件で句が変わる SQL や、変数に入れたオブジェクトのメソッドで組み立てる SQL は、実際と違うことがある
- テーブルと列は、構文解析の結果から取り出す。構文解析できない SQL は FROM / JOIN / INTO / UPDATE / DROP TABLE / TRUNCATE の直後の名前からテーブルを推定し、一覧に「推定」と表示する。コメント（`--` と `/* */`）と文字列（`'...'`）の中の語は使わない。列と句は取り出さない。`if` と `else` などで SQL が何通りかに分かれ、一部だけ構文解析できないときも、その SQL のテーブルを推定して足す。SQL が空の文には「推定」を表示しない。推定した操作は名前の直前の語で決める。`INTO` の直後は行を作る（`MERGE INTO` の直後は行を作り、更新もする）、`UPDATE` の直後は更新する、`DELETE FROM`、`DROP TABLE`、`TRUNCATE` の直後は削除するテーブルにし、ほかは読むテーブルにする（Oracle の `INSERT ALL INTO a ... INTO b ...` は a も b も行を作るテーブルになる）。`WITH d AS (...)` で付けた名前はテーブルにしない。直前の語から書き込み先が 1 つも決まらないときは、最初のテーブルを文の種類（`<insert>` や `<update>`）の操作にする
- SQL Server の角かっこの名前（`[dbo].[Users]`）は、PostgreSQL の配列の添え字（`tags[1]`）と区別するため、ふつうに構文解析できなかったときだけ名前として読み直す。SQL Server の `OUTPUT inserted.id` と MySQL の `LOCK IN SHARE MODE` は、構文解析できなかったときに取り除いて読み直す。これらの句に書いた列は数えない
- テーブルを付けずに書いた列は、その列を書いた SELECT（副問い合わせ）の FROM と JOIN に書いたものがテーブル 1 つだけのとき、そのテーブルの列とする。2 つ以上書いたときは「?.列」になり、`where:users.email` のようにテーブルを付けた条件には一致しない（`where:email` なら一致する）。UPDATE の SET の左辺は、FROM にほかのテーブルを書いても、更新するテーブルの列とする（MySQL の `UPDATE a JOIN b SET ...` は、b の列も更新できるので除く）
- FROM の副問い合わせと WITH の名前の列（`(SELECT uid FROM orders) o` の `o.uid`）は、中の SELECT で同じ名前の項目をたどり、元のテーブルの列（`orders.uid`）として数える。`SUM(x) AS s` のような計算した値の項目は列に数えない。中の SELECT が `SELECT *` なら中のテーブルの列とし、中にテーブルを 2 つ以上書いたときは「?.列」になる。1 つの文の別々の副問い合わせで、同じ名前を別の WITH に付けたときも、どちらの WITH かを見分けないので、その名前の列は「?.列」になる
- 副問い合わせの中の列は副問い合わせの中の句と、副問い合わせを書いた外側の句の両方に数える。`WHERE id IN (SELECT user_id FROM orders)` の `orders.user_id` は SELECT と WHERE になる
- Kotlin のソースと、jar の中の mapper は読まない。MyBatis-Plus の `BaseMapper` の `selectById` のように、ライブラリが起動時に作る文も、ソースに SQL が無いので一覧に出ない（MyBatis-Plus の `BaseMapper` から受け継ぐメソッドだけは、エンティティから SQL を推定する）。Kotlin のソースと、ライブラリの型を継承した mapper とサービスのクラスは警告に出し、ライブラリが作る文を呼んでいる所は「SQL の見つからない mapper の呼び出し」の警告に出す。jar の中にしかない mapper では、その型の変数からの呼び出しを見つけられず、SqlSession に文字列で渡した id だけを警告に出す
- MyBatis Dynamic SQL の `SqlProviderAdapter` を使う文（MyBatis Generator の MyBatis3DynamicSql で作る `selectMany` など）は、呼び出し元が Java で組み立てた SQL を実行するので、SQL とテーブルを表示しない。「注意」にその旨を表示する
- 継承元のインターフェースに書いたアノテーションの文は、MyBatis では継承した mapper ごとに `UserMapper.selectAll` のような id で登録されるが、ここでは継承元の namespace の文として 1 つだけ表示する。継承した mapper の型や文字列の id からの呼び出しは、この文の呼び出し元にまとめる
- iBATIS 2 の SQL マップ（`<sqlMap>` の XML）は読まない。見つけたときは警告に出す
- mapper XML は XML の宣言の `encoding` の文字コードで読む。UTF-16 のファイルは BOM か先頭の `<` のバイトの並びで見分けて読む。`Shift_JIS` と宣言したファイルは、Windows で書いた機種依存文字（`①`、`㈱` など）も読めるように Windows-31J として読む。宣言の文字コードと中身の文字コードが違う mapper XML は、中身に合わせて読み、警告に出す。Java のソースは、UTF-16 のほかは UTF-8 として読み、読めなければ Windows-31J か EUC-JP として読む
- Java のソースは、Java 21 までの書き方（パターンの switch、レコードのパターンなど）と、Java 22 の名前の無い変数（`catch (Exception _)`）を読む。解析できないファイルは警告に出し、そのファイルの中の呼び出しは数えない
- `target`、`build`、`bin`、`out` のフォルダは読まない（ビルドの出力にある mapper のコピーを、二重に読まないため）。ただし、`src` の下にあるもの（`src/main/java/com/example/batch/out` のようなパッケージのフォルダ）は読む。`.git` などのフォルダは読まない。権限が無いなどで開けないフォルダがあれば、警告する
- 一覧に表示するのは並べ替えた順で先頭の 1,000 件まで。それより多いときは、検索語を足して絞り込むか、ファイルに出力する

## 安全のための作り

画面とアプリの間の通信には、PC の中だけで使う HTTP サーバーを使います。

- `127.0.0.1` だけで待ち受けるので、ほかの PC からは接続できない
- 起動するたびに合言葉を作り、アプリが開いた画面にだけ埋め込む。ブラウザで開いたほかのサイトは合言葉を読み取れないので、ファイルを開くなどの操作を呼び出せない
- 待ち受けるポートは 18765。ほかのアプリが使っていれば、空いているポートを使う
- 画面に中身を表示するのは、読み込みで読んだファイル（XML、Java のソース、properties）だけ。パスを指定して、ほかのファイルを読み出すことはできない

設定（最近読み込んだフォルダ、エディタのコマンド）はレジストリの `HKEY_CURRENT_USER\Software\JavaSoft\Prefs\javasqlsearch` に、ログは `%LOCALAPPDATA%\JavaSqlSearch\app.log` に保存します。

名前を MyBatis SQL Search から変える前の設定（`Prefs\mybatissqlsearch`）は、変えたあとのバージョンを初めて起動したときに写して引き継ぎます。名前を変える前のアプリが起動していると、変えたあとのアプリはそれを見つけられず、別のポートで起動します。先に前のアプリを終了してください。`build.bat` は、`target\dist` に前の jar（`mybatis-sql-search.jar`）があれば、その jar で前のアプリを終了させてからビルドします。

## ビルド

Maven と JDK 17 以降が必要です。`build.bat` は `start.bat` と同じく、`JAVA_HOME`、PATH の順に JDK を探し、バージョンが 17 以降の最初の JDK でビルドします。

```powershell
.\build.bat
```

`target\dist` に、実行可能 jar（`java-sql-search.jar`）と `start.bat`、`cli.bat`、`stop.bat` ができます。アプリを起動したままだと jar を上書きできないので、`build.bat` は起動しているアプリを終了させてからビルドします。配布するときは `target\dist` フォルダをまとめてコピーします。

テストだけを実行するときは `mvn test` を実行します。テストでは、同じ mapper を実際の MyBatis（テストのときだけ使う依存）でも組み立てて、展開した SQL を比べます。

## ソースの構成

| パッケージ・フォルダ | 役割 |
|---|---|
| `javasqlsearch.xml` | XML を行番号付きで読む |
| `javasqlsearch.core` | ファイルを探し、mapper XML の文を SQL に展開する |
| `javasqlsearch.javasrc` | Java のソースから、アノテーションと Provider の文と、JPA のクエリと、JDBC に渡した SQL を読む。文の呼び出し元を探し、`${...}` に入る値を呼び出し元から読む |
| `javasqlsearch.sql` | 展開した SQL を構文解析して、テーブルと列、列を書いた句を取り出す |
| `javasqlsearch.search` | 検索と絞り込みの条件、一致した範囲の計算 |
| `javasqlsearch.web` | HTTP サーバー、起動と終了、タスクトレイ |
| `src/main/resources/web` | 画面の HTML、CSS、JavaScript |
| `src/dist` | 配布する `start.bat`、`cli.bat`、`stop.bat` |

SQL の構文解析には [JSqlParser](https://github.com/JSQLParser/JSqlParser)、Java のソースの解析には [JavaParser](https://javaparser.org/) を使います。

改修するときのルールは [CONTRIBUTING.md](CONTRIBUTING.md) にあります。

## ライセンス

Copyright 2026 pizzica-chan

このツールは [Apache License 2.0](LICENSE) で公開しています。jar に含める JSqlParser と JavaParser も Apache License 2.0 で使い、ライセンスの文書を jar の `META-INF/licenses` に入れています。
