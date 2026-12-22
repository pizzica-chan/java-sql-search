# 動作確認用のサンプル

`SELECT *` の扱いと、副問い合わせ・WITH の名前の列をたどる処理を画面で確かめるための mapper と、サービス層やリポジトリ層を通って mapper を呼ぶ小さなショップのコードです。ここに書いた件数と経路は、`SamplesTest` でも確かめます。結果が変わったときは、この README とテストの両方を直します。

- `src/main/resources/sample/StarMapper.xml`: `SELECT *`、`COUNT(*)`、EXISTS、列を書かない INSERT と MERGE
- `src/main/resources/sample/DerivedMapper.xml`: FROM の副問い合わせ、WITH、WITH RECURSIVE、UPDATE ... FROM、MySQL の UPDATE ... JOIN
- `src/main/java/sample/`: 同じ namespace の mapper のインターフェース（アノテーションの `SELECT *` を 1 つ含む）と、API から mapper を呼ぶ `UserController`
- `src/main/java/sample/shop/`、`src/main/resources/sample/shop/`: Controller からサービス層やリポジトリ層を通って mapper を呼ぶショップのコード（[層を通る呼び出し](#層を通る呼び出し)）。テーブルは `products`、`inventory`、`sales_orders`、`order_lines`、`audit_log`、`customers`、`sales_orders_archive` で、上の 2 つの XML とは重ならない。1 つのテーブルを多くの mapper の文が読み書きする（[同じテーブルを多くの文から使う検索](#同じテーブルを多くの文から使う検索)）。`SalesReportMapper` はテーブル名を `${table}` で受け取る
- `src/main/java/sample/member/`、`src/main/resources/sample/member/`: Entity や Map を mapper の引数にする会員のコード（[Entity と Map を渡す呼び出し](#entity-と-map-を渡す呼び出し)）
- `src/main/java/sample/library/`: Spring Data JPA のリポジトリ、`EntityManager`、MyBatis-Plus の mapper、`JdbcTemplate` を使う図書館のコード（[JPA、MyBatis-Plus と JDBC](#jpamybatis-plus-と-jdbc)）。テーブルは `books`、`authors`、`loans` で、ほかのコードとは重ならない
- `src/main/java/sample/event/`: Spring Data JDBC のリポジトリを使うイベントのコード（[Spring Data JDBC](#spring-data-jdbc)）。テーブルは `events` と `tickets` で、ほかのコードとは重ならない

各文の期待する結果は XML のコメントに書いてあります。

## 読み込み

1. `build.bat` でビルドし、`target\dist\start.bat` でアプリを起動する
2. フォルダの欄にこのリポジトリの `samples` フォルダを入れて「読み込み」を押す。102 件の文を読み込む（`StarMapper` と `DerivedMapper` で 25 件、ショップで 42 件、会員で 14 件、図書館で 15 件、イベントで 6 件）。警告は出ない。右上の「お知らせ」に、図書館の `LoanMapper` が MyBatis-Plus の `BaseMapper` を継承していることと、`LoanService` が `ServiceImpl` を継承していることの 2 つが出る

## 列の使われ方の表

検索欄を空にして「列の使われ方」を押す。

- `users.*` の行があり、SELECT の数が 7 になる
- `orders.*` は SELECT が 2（`findJoinedAll` と `throughStarJoined`）。`findWithAnyOrder` の EXISTS の中の `SELECT *` は数えない
- `users_bak.*`、`logs.*`、`stock.*` の行があり、SET に数がある
- `items.*`、`dual.*`、`t.*`、`t.id` のような行は無い
- `orders.uid` は SELECT・JOIN・GROUP がそれぞれ 1
- 「?.列」の行は `?.email`、`?.total`、`?.name`、`?.${orderBy}` の 4 つだけ。`?.${orderBy}` は、3 つのテーブルを JOIN した `customerRanking` の `ORDER BY ${orderBy}` で、どのテーブルの列かが決まらない。呼び出し元が `${orderBy}` に渡す値は、値を入れた SQL を解析して数える。`c.name` は `customers.name` の ORDER に数え、`amount DESC` の `amount` は SELECT で付けた別名なので列に数えない
- テーブルの欄に `sales` を入れると、`sales.amount`、`sales.product_id`、`sales.sold_on` が 1 件ずつ出る（`SalesReportMapper.summary` の `${table}` に `sales` を渡す呼び出し元があるため）。`${sortColumn}` に渡す `total` は SELECT で付けた別名なので、列に数えない
- 表の上に「テーブル.*」と「?.列」の説明が出る
- `users.*` の行の数にマウスを置くと、「SELECT に users のどれかの列を書いた文に絞り込む」と出る（件数は書かない）

## 検索

| 検索欄に入れる条件 | 一致する文 |
|---|---|
| `col:users.email` | 8 件。`SELECT *` の文（`findAll`、`findJoinedAll`、`copyUsers`、`findByEmail` など）も含む |
| `col:email` | 14 件。`StarMapper` と `DerivedMapper` の文では、`findNamed`、`findByEmail`、`throughStar`、`throughStarJoined` の 4 件。`findAll` のような `SELECT *` だけの文は含まない。残りの 10 件は会員の文 |
| `set:logs.message` | 2 件。`insertLog`（列を書かない INSERT）と `insertLogNamed` |
| `set:stock.qty` | 1 件。`mergeStock` |
| `join:orders.uid` | 1 件。`userTotals` |
| `where:users.name` | 3 件。`filterDerived`、`withQuery`、`withColumnList` |
| `where:a_users.id` | 1 件。`unionDerived` |
| `col:nodes.name` | 1 件。`tree` |
| `set:users.name` | 1 件。`updateFromStaging` |
| `table:t` | 0 件 |

`selcol:users.*` で検索すると、SQL の詳細では `users` にだけ色が付く。`SELECT` や `FROM` には色が付かない。

## 条件を組み立てる

「条件を組み立てる」を開き、テーブルに `users` を選ぶ。列の候補に `*` が出ない。

## 影響範囲

検索欄に `table:users_bak` を入れて「影響範囲」を押す。API の `POST /users/backup` から `UserController.backup` を通って `copyUsers` に届く経路が出る。

## 層を通る呼び出し

検索欄に `table:products|inventory|sales_orders|order_lines|audit_log|customers` を入れて「影響範囲」を押す。ショップの文のうち、この 6 つのテーブルを使う 40 件から、次の経路が出る。

| 入口 | 経路 | 確かめる書き方 |
|---|---|---|
| `GET /products/{id}`、`GET /products`、`PUT /products/{id}/price` | `ProductController` → `ProductServiceImpl` → `CachingProductRepository` → `MyBatisProductRepository` → `ProductMapper` | Service と Repository をインターフェースの型で受け取る。Repository の実装は 2 つあり、`@Primary` のキャッシュが入り、キャッシュは本体を `@Qualifier` で受け取る。`findById` はラムダの中で本体を呼ぶ |
| `POST /orders` | `OrderController` → `PlaceOrderUseCase` → `CheckoutService` → `InventoryService` → `MyBatisInventoryRepository` → `InventoryMapper.decrease` | UseCase（アプリケーション層）からドメインのサービスへ。`lines.forEach(...)` のラムダの中から在庫を減らす |
| 同上 | `CheckoutService` → `SalesOrderRepository.save` → `SalesOrderMapper.insertOrder`、`insertLine` | インターフェースの無い Repository のクラス |
| 同上 | `CheckoutService` → `AuditListener.onOrderPlaced` → `AuditLogMapper.insert` | `publishEvent` で発行したイベントを `@EventListener` が受け取る。XML の無い、アノテーションだけの mapper |
| 同上、`GET /customers/{id}` | `PlaceOrderUseCase` または `CustomerController` → `CustomerService` → `CustomerDao` → `CustomerMapper.findById` | DAO が `SqlSession` に文の id を文字列で渡す。`CustomerMapper` にはインターフェースが無い |
| `POST /customers/{id}/promote` | `CustomerController` → `CustomerService.promote` → `CustomerDao.updateGrade` → `CustomerMapper.updateGrade` | DAO が文の id を、定数を使って `NS + "updateGrade"` と組み立てて渡す |
| `GET /orders` | `OrderController` → `OrderQueryService` → `SalesOrderRepository` → `SalesOrderMapper.findByCustomer` | 参照だけのサービス |
| `POST /orders/{id}/ship` | `OrderController` → `OrderMaintenanceService.ship` → `SalesOrderMapper.updateStatus` | Repository を通さず、Service から mapper を直接呼ぶ |
| 定期実行 `@Scheduled(cron = "0 0 3 * * *")` | `OrderCleanupJob` → `OrderMaintenanceService.cancelStale` → `SalesOrderRepository` → `SalesOrderMapper.cancelStale` | API ではない入口 |
| `GET /reports/pending-orders` | `ReportController` → `AbstractReportService.export` → `PendingOrderReportService.count` → `SalesOrderMapper.countByStatus` | 子クラスの型の変数から、親クラスで宣言したメソッドを呼び、親クラスのメソッドが子クラスで実装した抽象メソッドを呼ぶ。mapper はフィールドに `@Autowired` で受け取る |
| `GET /reports/shipped-orders` | `ReportController` → `AbstractReportService.export` → `ShippedOrderReportService.count` → `SalesOrderMapper.countByStatus` | 同じ親クラスの 2 つ目の子クラスが、同じ文を別の値で呼ぶ |
| `POST /orders` | `CheckoutService` → `CatalogService.requireAll` → `ProductMapper.findByIds` | 注文を確定する処理の中で、商品の表も読む |
| 同上 | `CheckoutService` → `StockAlertListener.onOrderPlaced` → `AnalyticsService.lowStock` → `SalesAnalyticsMapper.lowStock` | 1 つのイベントを、`AuditListener` と `StockAlertListener` の 2 つの `@EventListener` が受け取る |
| `GET /orders/{id}`、`GET /orders/status` | `OrderController` → `OrderQueryService` → `SalesOrderRepository` → `SalesOrderMapper.findDetail`、`findByStatuses` | `GET /orders` と同じ経路 |
| `PUT /orders/{id}/lines/{productId}`、`POST /orders/{id}/cancel` | `OrderController` → `OrderMaintenanceService.changeQty`、`cancel` → `SalesOrderMapper.updateLineQty`、`updateStatus`、`deleteLines` | `cancel` は 1 つのメソッドから 2 つの文を呼ぶ。`updateStatus` は `ship` と `cancel` の 2 か所から呼ぶ |
| `GET /customers`、`GET /customers/summary` | `CustomerController` → `CustomerService` → `CustomerDao` → `CustomerMapper.findByGrade`、`findWithOrderCount` | DAO が文の id を `NS + "findByGrade"` のように組み立てて渡す |
| `GET /catalog/search`、`GET /catalog/{id}` | `CatalogController` → `CatalogService` → `ProductMapper.searchByName`、`findWithStock` | `ProductController` と同じ `ProductMapper` を、Repository を通さない別のサービスから呼ぶ |
| `GET /analytics/` の下の 6 つ、`GET /reports/sales-by-grade` | `AnalyticsController` または `ReportController` → `AnalyticsService` → `SalesAnalyticsMapper` の 7 つの文と `SalesOrderMapper.sumByCustomer` | `customerRanking` は、`rankingByAmount` と `rankingByName` の 2 つのメソッドから、`${orderBy}` に別の定数を渡して呼ぶ |
| `POST /admin/close-month`、定期実行 `@Scheduled(cron = "0 0 4 1 * *")` | `AdminController` または `MonthlyClosingJob` → `OrderAdminService.closeMonth` → `OrderAdminMapper` の 5 つの文と、`CustomerService.purgeInactive` → `CustomerDao` → `CustomerMapper.deleteWithoutOrders` | API と定期実行の 2 つの入口から同じメソッドを呼び、そのメソッドが 6 つの文を順に呼ぶ |
| `POST /admin/products/reprice` | `AdminController` → `OrderAdminService.repriceOverstock` → `OrderAdminMapper.repriceOverstock` | |
| `POST /admin/inventory/{productId}/restock`、`POST /admin/inventory/init` | `AdminController` → `InventoryService` → `MyBatisInventoryRepository` → `InventoryMapper.increase`、`insertMissing` | `POST /orders` と同じ `InventoryService` を通る |

`InventoryMapper.findQty` はわざと入口まで届かないようにしてある。「呼び出し元が見つからないメソッド」に、どこからも呼んでいない `InventoryService.available` が出る。

「ソース」のタブで層をたどるときは、`ProductController` の `productService.find(id)` の `find` を押す。定義の候補にインターフェースの `ProductService.find` と実装の `ProductServiceImpl.find` が並ぶので、実装を押して移る。移った先の `findById` を押すと、`ProductRepository` と 2 つの実装（キャッシュと本体）が並ぶ。影響範囲と違い、定義の候補は Spring が選ぶ Bean で絞らない。

## 同じテーブルを多くの文から使う検索

ショップの `products`、`inventory`、`sales_orders`、`order_lines`、`customers` は、どれも 3 つ以上の mapper の文から使う。集計の `SalesAnalyticsMapper` と月末の締めの `OrderAdminMapper` は、JOIN、副問い合わせ、EXISTS、WITH、`INSERT ... SELECT` で複数のテーブルを組み合わせる。

| 検索欄に入れる条件 | 一致する文 |
|---|---|
| `table:sales_orders` | 21 件。`CustomerMapper`、`OrderAdminMapper`、`SalesAnalyticsMapper`、`SalesOrderMapper` の文 |
| `table:order_lines` | 14 件 |
| `table:products` | 13 件。`ProductMapper` の 6 件のほか、`InventoryMapper.insertMissing`、`OrderAdminMapper.repriceOverstock`、`SalesAnalyticsMapper` の 4 件、`SalesOrderMapper.findDetail` |
| `table:customers` | 10 件 |
| `table:inventory` | 8 件 |
| `table:products table:inventory` | 4 件。`findWithStock`（JOIN）、`lowStock`（JOIN）、`insertMissing`（`INSERT ... SELECT` と NOT EXISTS）、`repriceOverstock`（IN の副問い合わせ） |
| `table:sales_orders table:order_lines table:products` | 4 件。`topProducts`、`lowStock`、`searchOrders`、`findDetail` |
| `table:sales_orders -select:sales_orders` | 4 件。`sales_orders` を書き換えるだけで SELECT しない `insertOrder`、`updateStatus`、`cancelStale`、`deleteCancelled` |
| `table:products -table:order_lines` | 8 件 |
| `update:inventory` | 3 件。`decrease`、`increase`、`restockCancelled`（SET の中の副問い合わせで `order_lines` と `sales_orders` を読む） |
| `delete:order_lines` | 2 件。`deleteLines` と `deleteLinesOfCancelled` |
| `insert:sales_orders_archive` | 1 件。`archiveOrders` |
| `join:inventory.product_id` | 2 件。`findWithStock` と `lowStock`。`restockCancelled` の `ol.product_id = inventory.product_id` は副問い合わせの WHERE に書いたので入らない |
| `join:order_lines.order_id` | 8 件 |
| `cond:sales_orders.status` | 11 件。`col:sales_orders.status` は 16 件で、INSERT の列、SET、SELECT の列に書いた文も入る |
| `group:customers.grade` | 2 件。`customerRanking` と `salesByGrade`（WITH で集計した結果を `customers` と JOIN する） |
| `having:order_lines.qty` | 1 件。`topProducts` |
| `order:${orderBy}` | 2 件。`customerRanking` と会員の `searchByMap`。`customerRanking` の詳細の「${...} の値」に、`AnalyticsService.rankingByAmount` の `amount DESC` と `rankingByName` の `c.name` が出る |
| `order:amount` | 1 件。`SalesReportMapper.summary`。`${sortColumn}` に `amount` を渡す呼び出し元がある。`customerRanking` に渡す `amount DESC` の `amount` は SELECT で付けた別名なので入らない |
| `order:customers.name` | 2 件。`CustomerMapper.findByGrade` と、`${orderBy}` に `c.name` を渡す `customerRanking`（別名の `c` を `customers` に決める） |
| `order:email` | 2 件。会員の `search`（`${sortColumn}` に `email` を渡す）と `searchPage`（`${cond.sortColumn}` に `email` を渡す） |
| `col:sales.amount` | 1 件。`SalesReportMapper.summary`。`FROM ${table}` の `${table}` に `sales` を渡す呼び出し元があるので、`${table}.amount` を `sales.amount` としても探す |

`table:order_lines` で「影響範囲」を押すと、14 件の文から 15 の入口が出る。`update:inventory|products|customers` では 7 件の文から 7 つの入口が出て、`POST /admin/close-month` と定期実行の `MonthlyClosingJob.closePreviousMonth` が同じ `OrderAdminService.closeMonth` を通る。

## Entity と Map を渡す呼び出し

会員のコードは Entity（`Member`、`MemberCondition`）や Map を mapper の引数にする。どの文も詳細の「呼び出し元」に次のメソッドが出る。各文の XML のコメントにも同じことを書いてある。

| 文 | 呼び出し元 | 確かめる書き方 |
|---|---|---|
| `findById` | `MemberQueryService.find`、`MemberQueryService.findAll`、`MemberDao.findById` | mapper の変数、`stream().map` に渡すメソッド参照、`SqlSession` に文の id を文字列のリテラルで渡す |
| `insert` | `MemberService.register`、`MemberService.registerWithBuilder`、`MemberImportJob.importOne` | setter で組み立てた Entity、builder で組み立てた Entity、`getMapper` の戻り値を入れた `var` の変数 |
| `update` | `MemberService.changeEmail` | `this.` を付けたフィールド |
| `search` | `MemberService.search`、`MemberService.searchSorted`、`MemberQueryService.searchIfPresent` | 検索の条件の Entity。`Optional` の `map` に渡すメソッド参照 |
| `searchByMap` | `MemberService.searchByMap`、`MemberService.searchNewest` | `HashMap` に `put` した Map と、`Map.of` で作った Map |
| `searchPage` | `MemberQueryService.page` | `@Param` を付けた引数に渡す Entity |
| `insertAll` | `MemberImportJob.importAll` | try-with-resources で開いた `SqlSession` の `getMapper` を、変数に入れずに呼ぶ |
| `insertTags` | `MemberService.register` | Entity の中の List を `foreach` で読む |
| `updateContact` | `MemberService.changeContact` | アノテーションに SQL を書いた文 |
| `searchByProvider` | `MemberQueryService.searchByCity` | `@SelectProvider` で SQL を組み立てる文 |
| `countBy` | `MemberDao.countBy` | インターフェースにメソッドの無い文。文の id を `NS + "countBy"` と組み立てて渡す |
| `updateStatus` | `MemberDao.changeStatus`、`MemberDao.suspend` | 文の id を定数で渡す。ローカル変数に入れてから渡す |
| `findDormant`、`purgeWithdrawn` | `MemberArchiveDao.findDormant`、`MemberArchiveDao.purge` | namespace を省いた文の id（`selectList("findDormant")`）。ファイルに mapper の名前が出てこない |

詳細の「${...} の値」には、呼び出し元ごとに次の値が出る。

| 文と `${...}` | 値 |
|---|---|
| `search` の `${sortColumn}` | `MemberService.search` は `name`（setter で入れた値）。`MemberService.searchSorted` は `id` と `email`（`if` の中でだけ `email` を入れるので、入れなかったときのフィールドの初期値 `id` も出る）。`MemberQueryService.searchIfPresent` はメソッド参照なので値をたどらない |
| `searchByMap` の `${orderBy}` | どちらの呼び出し元も `created_at DESC`（`put` した値と、`Map.of` に書いた値） |
| `searchPage` の `${cond.sortColumn}` | `email`（引数の Entity に、mapper を呼ぶ前に setter で入れた値） |
| `countBy` の `${groupColumn}` | `status`（`Map.of` に書いた値） |
| `SalesReportMapper.summary` の `${table}` | `SalesReportService.current` は `sales`、`archived` は `sales_archive`。`custom` は引数の値を渡すので値が決まらない |

## JPA、MyBatis-Plus と JDBC

図書館のコードは、MyBatis の mapper XML を使わない。本と著者は JPA のエンティティ（`Book`、`Author`）で、Spring Data JPA のリポジトリと `EntityManager` から読み書きする。貸し出しは MyBatis-Plus のエンティティ（`Loan`）で、`BaseMapper` を継承した `LoanMapper` と、`ServiceImpl` を継承した `LoanService` から読み書きする。貸し出しの集計は、`LoanReportDao` が `JdbcTemplate` に SQL を渡す。どの文も、詳細の「呼び出し元」に次のメソッドが出る。

| 文 | 呼び出し元 | 確かめる書き方 |
|---|---|---|
| `BookRepository.findByTitleContainingOrderByPublishedYearDesc` | `BookService.search` | メソッドの名前から作るクエリ。`title LIKE` の条件と `published_year` の ORDER BY になる |
| `BookRepository.findByAuthorName` | `BookService.byAuthor` | `@Query` の JPQL。`b.author.name` は `authors` を INNER JOIN でつないで、`author_name` の列にする |
| `BookRepository.countPublishedSince` | `BookService.countSince` | `@Query(nativeQuery = true)` の SQL |
| `BookRepository.findById`、`save` | `BookService.find`、`BookService.register` | `JpaRepository` から受け継ぐメソッド。エンティティのテーブルと列から SQL を推定する。`save` は INSERT と UPDATE の 2 つの SQL になる |
| `AuthorRepository.findByName` | `BookService.register` | フィールドの `name` を `@Column` に書いた `author_name` の列にする |
| `BookStatsService.countByAuthor@18` | `BookStatsService.countByAuthor` | `EntityManager.createQuery` に定数で渡す JPQL。文の namespace は呼んだクラス、id は「メソッドの名前@行」になる |
| `BookStatsService.titlesOnLoan@23` | `BookStatsService.titlesOnLoan` | `createNativeQuery` に渡す SQL。JPA の `books` と MyBatis-Plus の `loans` を JOIN する |
| `LoanMapper.selectById` | `LoanService.find`、`LoanService.extend` | `BaseMapper` から受け継ぐメソッド。`@TableLogic` を付けた `deleted` の条件が付く |
| `LoanMapper.insert`、`updateById` | `LoanService.lend`、`LoanService.extend` | 列の名前を書かない `bookId` と `dueOn` は `book_id` と `due_on` に、`@TableField("member_code")` の `member` は `member_code` になる |
| `LoanMapper.deleteById` | `LoanService.giveBack` | 論理削除なので、`deleted` を更新する UPDATE になる |
| `LoanMapper.findOverdue` | `LoanService.overdue` | アノテーションに SQL を書いたメソッド |
| `LoanReportDao.loansByTitle@23` | `LoanReportDao.loansByTitle` | `JdbcTemplate` の `queryForList` に定数で渡す SQL。文の namespace は呼んだクラス、id は「メソッドの名前@行」になる |
| `LoanMapper.selectList` | `LoanController.all` | `LoanService` が `ServiceImpl` から受け継ぐ `list()` は、型引数の `LoanMapper` の `selectList` を実行する |

| 検索欄に入れる条件 | 一致する文 |
|---|---|
| `source:jpa` | 8 件。リポジトリの 6 件と `EntityManager` の 2 件 |
| `source:jdbc` | 1 件。`loansByTitle@23` |
| `source:mp` | 5 件。`selectById`、`selectList`、`insert`、`updateById`、`deleteById` |
| `source:mybatis` | 87 件。mapper XML、アノテーション、Provider の文と、MyBatis-Plus が作る 5 件。`-source:mybatis` は 15 件で、JPA の 8 件、JDBC の 1 件、Spring Data JDBC の 6 件 |
| `table:authors` | 2 件。`findByAuthorName` と `findByName` |
| `table:books table:loans` | 2 件。`titlesOnLoan@23` と `loansByTitle@23` |
| `update:loans` | 2 件。`updateById` と `deleteById` |
| `where:authors.author_name` | 2 件。`findByAuthorName` と `findByName` |
| `order:books.published_year` | 1 件。`findByTitleContainingOrderByPublishedYearDesc` |
| `where:loans.deleted` | 6 件。`findOverdue`、`titlesOnLoan@23` と、論理削除の条件の付く `selectById`、`selectList`、`updateById`、`deleteById` |

`table:books|loans|authors` で「影響範囲」を押すと、15 件の文から `BookController` と `LoanController` の 14 の API が出る。

## Spring Data JDBC

イベントのコードは、Spring Data JDBC のリポジトリ（`EventRepository`）から読み書きする。イベント（`Event`）は集約で、チケット（`Ticket`）は集約の中のエンティティになる。どの文も、詳細の「呼び出し元」に `EventService` のメソッドが出る。

| 文 | 呼び出し元 | 確かめる書き方 |
|---|---|---|
| `EventRepository.findByHeldOnAfterOrderByHeldOn` | `EventService.upcoming` | メソッドの名前から作るクエリ。列の名前を書かない `heldOn` は `held_on` の列になる。集約の中の `tickets` も読む |
| `EventRepository.findWithoutTickets`、`reschedule` | `EventService.unsold`、`EventService.reschedule` | `@Query` の SQL。Spring Data JDBC では、いつもデータベースの SQL として読む |
| `EventRepository.save` | `EventService.open` | `CrudRepository` から受け継ぐメソッド。`events` の INSERT と UPDATE に加えて、`tickets` の行を消して入れ直す。`@MappedCollection` に書いた `event_id` と `seq` の列にも書き込む |
| `EventRepository.findById`、`deleteById` | `EventService.find`、`EventService.cancel` | `tickets` も読む。消すときは `tickets` を先に消す |

| 検索欄に入れる条件 | 一致する文 |
|---|---|
| `source:datajdbc` | 6 件。イベントのすべての文 |
| `table:tickets` | 5 件。`findById`、`findByHeldOnAfterOrderByHeldOn`、`findWithoutTickets`、`save`、`deleteById` |
| `set:tickets.seq` | 1 件。`save` |
| `set:events.held_on` | 2 件。`save` と `reschedule` |

`table:events|tickets` で「影響範囲」を押すと、6 件の文から `EventController` の 6 つの API が出る。
