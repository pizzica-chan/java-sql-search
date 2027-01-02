package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import javasqlsearch.core.ResolvedStatement;
import javasqlsearch.core.SqlResolver;
import javasqlsearch.core.SqlText;
import javasqlsearch.core.XmlSource;
import javasqlsearch.model.Caller;
import javasqlsearch.model.SqlStatement;

/**
 * JPA のクエリを読む。JPQL はエンティティとフィールドの名前で書くので、{@link Jpql} でテーブルと列の SQL に置き換える。
 *
 * <ul>
 *   <li>Spring Data JPA のリポジトリのメソッドの @Query（JPQL と、nativeQuery = true の SQL）。countQuery も解析に含める</li>
 *   <li>メソッドの名前から Spring Data JPA が作るクエリ（findByEmailAndStatus など）</li>
 *   <li>エンティティの @NamedQuery と @NamedNativeQuery。リポジトリに「エンティティ名.」に続く名前のメソッドがあれば、
 *       Spring Data JPA と同じく、そのメソッドの文にする</li>
 *   <li>リポジトリが JpaRepository などから受け継ぐメソッド（save、findById など）。{@link SpringDataMethods} で
 *       エンティティのテーブルと列から SQL を作る。呼び出し元の見つからないものは、読み込みの最後に除く
 *       （{@link #inherited(ResolvedStatement)}）</li>
 *   <li>EntityManager（と Hibernate の Session）の createQuery と createNativeQuery に渡した文字列。文の namespace は
 *       呼んだクラス、id は「メソッドの名前@行」にし、呼んだ場所を呼び出し元にする。createNamedQuery は、名前付きクエリの文の
 *       呼び出し元にする（{@link #callers()}）</li>
 * </ul>
 *
 * <p>文の namespace はリポジトリのインターフェースの完全な名前、id はメソッドの名前にする。mapper の文と同じく、
 * リポジトリのメソッドを呼ぶコードを呼び出し元として探せる。
 */
public final class JpaQueryReader {

    /** Spring Data JPA が JPQL に置き換える前の SpEL の、エンティティの名前 */
    private static final java.util.regex.Pattern ENTITY_NAME = java.util.regex.Pattern.compile(
            "#\\{\\s*#entityName\\s*\\}");

    private final JavaSources sources;
    private final JpaEntities entities;
    private final Consumer<String> warn;
    /** {@link #implementedMethods()} */
    private final java.util.Set<String> implemented = new java.util.HashSet<>();
    /** 読んだリポジトリのインターフェースの namespace */
    private final java.util.Set<String> repositoryNamespaces = new java.util.HashSet<>();
    /** JpaRepository の、SQL を持たないメソッド（溜めた変更を書き込む。書き込む SQL は save などの文にある） */
    private static final java.util.Set<String> NO_SQL_METHODS = java.util.Set.of("flush");
    private final ExprEvaluator evaluator;
    private final SpringDataStores stores;
    /** 読んでいるリポジトリのストア。リポジトリの外の文（EntityManager の呼び出しなど）は JPA */
    private SpringDataStores.Store store = SpringDataStores.Store.JPA;
    private int repositoryFiles;
    /** EntityManager の呼び出しで決まる呼び出し元（文の「namespace.id」から） */
    private final Map<String, List<Caller>> callers = new java.util.LinkedHashMap<>();
    /** 名前付きクエリの名前から、それを実行する文の「namespace.id」 */
    private final Map<String, String> namedKeys = new HashMap<>();
    /** namespace がリポジトリではない文（EntityManager の呼び出しと、リポジトリのメソッドの無い名前付きクエリから作った文） */
    private final java.util.Set<ResolvedStatement> outsideRepository = java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<>());
    /** 受け継ぐメソッドから作った文 */
    private final java.util.Set<ResolvedStatement> inherited = java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<>());

    public JpaQueryReader(JavaSources sources, JpaEntities entities, Consumer<String> warn) {
        this.sources = sources;
        this.entities = entities;
        this.warn = warn;
        this.evaluator = new ExprEvaluator(sources);
        this.evaluator.readSubclasses();
        this.graphs = new EntityGraphs(entities, evaluator);
        this.stores = new SpringDataStores(sources.root());
    }

    /** 文を読めた Java のソース（リポジトリ、エンティティ、EntityManager を呼んだクラス）の数 */
    public int fileCount() {
        return repositoryFiles;
    }

    /**
     * リポジトリが JpaRepository などから受け継ぐメソッドの文か。ソースに書いたメソッドではないので、
     * 呼び出し元が見つからなければ一覧に出さない（すべてのリポジトリの save や findAll が並ばないように）
     */
    public boolean inherited(ResolvedStatement statement) {
        return inherited.contains(statement);
    }

    /**
     * EntityManager の createQuery などを呼んだ場所。キーは文の「namespace.id」。
     * Java のコードから文を探す呼び出し元の検索では見つからないので、読み込みでほかの呼び出し元に足す
     */
    public Map<String, List<Caller>> callers() {
        return callers;
    }

    /**
     * EntityManager の createQuery などから作った文か、リポジトリのメソッドの無い名前付きクエリの文か。namespace は
     * 呼んだクラスかエンティティで mapper ではないので、呼び出し元の検索で mapper として扱わない（そのクラスのメソッドの
     * 呼び出しを、SQL の見つからない呼び出しにしない）。呼び出し元は、EntityManager を呼んだ場所から決める
     */
    public boolean outsideRepository(ResolvedStatement statement) {
        return outsideRepository.contains(statement);
    }

    /**
     * 名前付きクエリ（エンティティに書いた @NamedQuery と、orm.xml の named-query）。entity は orm.xml で決まらなければ null
     *
     * @param lock クエリに書いたロックの種類（lockMode と hints）
     */
    private record Named(String name, String query, boolean nativeQuery, Path file, int start, int end, String raw,
                         JpaEntities.Entity entity, LockModes.Lock lock) {
    }

    /**
     * @param xmlFiles 読み込んだフォルダの XML。orm.xml（ルートが entity-mappings）の名前付きクエリを読む
     * @param propertiesFiles 読み込んだフォルダの .properties。Spring Data JDBC の jdbc-named-queries.properties の
     *                        名前付きクエリを読む
     */
    public List<ResolvedStatement> read(List<Path> javaFiles, List<Path> xmlFiles, List<Path> propertiesFiles) {
        Map<String, Named> named = new HashMap<>();
        List<Named> namedOrder = new ArrayList<>();
        for (Path file : xmlFiles) {
            readOrmXml(file, named, namedOrder);
        }
        for (Path file : propertiesFiles) {
            if (file.getFileName().toString().equals(JDBC_NAMED_QUERIES)) {
                readJdbcNamedQueries(file, named);
            }
        }
        List<JavaSources.TypeLocation> repositories = new ArrayList<>();
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            // @jakarta.persistence.NamedQuery のようにパッケージから書いた注釈もあるので、@ を付けずに探す
            boolean namedQuery = text.contains("Named") && text.contains("persistence");
            // 共通のリポジトリ（BaseRepository など）だけを継承したリポジトリは、Spring Data の名前を書かない
            boolean repository = text.contains("interface")
                    && (text.contains("springframework.data") || text.contains("Repository"));
            if (!namedQuery && !repository) {
                continue;
            }
            Optional<CompilationUnit> unit;
            try {
                unit = sources.parse(file);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                warn.accept(sources.relative(file) + ": Java のソースを解析できません: " + e);
                continue;
            }
            if (unit.isEmpty()) {
                continue;
            }
            String[] lines = text.split("\\r\\n|\\n|\\r", -1);
            for (TypeDeclaration<?> type : unit.get().findAll(TypeDeclaration.class)) {
                if (namedQuery) {
                    readNamed(file, lines, unit.get(), type, named, namedOrder);
                }
                if (repository && type instanceof ClassOrInterfaceDeclaration c && c.isInterface()
                        && isRepository(c, unit.get())) {
                    repositories.add(new JavaSources.TypeLocation(file, unit.get(), type));
                }
            }
        }
        List<ResolvedStatement> out = new ArrayList<>();
        java.util.Set<Path> files = new java.util.HashSet<>();
        java.util.Set<Named> used = new java.util.HashSet<>();
        noEntity.clear();
        noQuery.clear();
        for (JavaSources.TypeLocation repo : repositories) {
            int before = out.size();
            readRepository(repo, named, used, out);
            if (out.size() > before) {
                files.add(repo.file());
            }
        }
        if (!noEntity.isEmpty()) {
            warn.accept("エンティティのクラスが読み込んだフォルダに無いリポジトリが " + noEntity.size() + " 個あります（"
                    + sources.ledger().places(noEntity) + "）。jar の中や別のモジュールのエンティティかもしれません。受け継ぐメソッド（save、"
                    + "findById など）と、メソッドの名前から作るクエリの文は作っていないので、そのテーブルと列は検索と CRUD 表に"
                    + "出ません");
        }
        if (!noQuery.isEmpty()) {
            warn.accept("クエリの分からないリポジトリのメソッドが " + noQuery.size() + " 個あります（" + sources.ledger().places(noQuery)
                    + "）。見つからない名前付きクエリの名前を書いたメソッドや、名前からクエリを決められないメソッドです。"
                    + "そのメソッドの SQL のテーブルと列は、検索と CRUD 表に出ません");
        }
        for (Named n : namedOrder) {
            if (used.contains(n)) {
                continue;
            }
            // orm.xml の名前付きクエリは名前の「エンティティ名.」でエンティティを決める。決まらなければ、名前の最後の . の前を namespace にする
            int dot = n.name().lastIndexOf('.');
            String prefix = n.entity() != null ? n.entity().entityName() + "." : dot > 0 ? n.name().substring(0, dot + 1) : "";
            String id = n.name().startsWith(prefix) ? n.name().substring(prefix.length()) : n.name();
            String namespace = n.entity() != null ? n.entity().className()
                    : prefix.isEmpty() ? "orm" : prefix.substring(0, prefix.length() - 1);
            List<String> notes = new ArrayList<>();
            notes.add((n.file().toString().endsWith(".xml") ? "orm.xml " : "エンティティ") + "に書いた名前付きクエリ " + n.name()
                    + " です。この名前のメソッドを持つリポジトリが見つからないので、namespace は"
                    + (n.entity() != null ? "エンティティのクラスにしました。" : "名前の最後の . の前にしました。")
                    + "呼び出し元は EntityManager の createNamedQuery にこの名前を渡している所です。");
            namedKeys.put(n.name(), namespace + "." + id);
            ResolvedStatement s = withLock(statement(n.file(), namespace, id, n.query(), n.nativeQuery(), null, n.entity(),
                    n.start(), n.end(), n.raw(), notes), n.lock(), n.entity() == null ? List.of() : List.of(n.entity()));
            outsideRepository.add(s);
            out.add(s);
            files.add(n.file());
        }
        readEntityManagerCalls(javaFiles, out, files);
        readEntityOperations(javaFiles, out, files);
        // 画面の「Java N ファイル」に出す数なので、orm.xml は数えない
        repositoryFiles = (int) files.stream().filter(f -> f.toString().endsWith(".java")).count();
        return out;
    }

    /**
     * EntityManager と Hibernate の Session の、クエリを作るメソッド。Hibernate 6 の createSelectionQuery と
     * createMutationQuery は HQL（JPQL）、createNativeMutationQuery は SQL を受け取る
     */
    private static final java.util.Set<String> QUERY_METHODS = java.util.Set.of("createQuery", "createNativeQuery",
            "createSQLQuery", "createNamedQuery", "createStoredProcedureQuery", "createNamedStoredProcedureQuery",
            "createSelectionQuery", "createMutationQuery", "createNativeMutationQuery", "createNamedSelectionQuery",
            "createNamedMutationQuery");
    /** Hibernate の Session だけにあるメソッド */
    private static final java.util.Set<String> HIBERNATE_METHODS = java.util.Set.of("createSQLQuery",
            "createSelectionQuery", "createMutationQuery", "createNativeMutationQuery", "createNamedSelectionQuery",
            "createNamedMutationQuery");
    /** JPQL（HQL）を受け取るメソッド。ほかのメソッドは SQL を受け取る */
    private static final java.util.Set<String> JPQL_METHODS = java.util.Set.of("createQuery", "createSelectionQuery",
            "createMutationQuery");
    /** createStoredProcedureQuery に渡すプロシージャの名前（スキーマ付きも） */
    private static final java.util.regex.Pattern PROCEDURE_NAME = java.util.regex.Pattern.compile(
            "[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*");

    /** JPQL か SQL の文らしいか（Criteria API の CriteriaQuery などを渡した呼び出しを除く） */
    private static final java.util.regex.Pattern QUERY_WORD = java.util.regex.Pattern.compile(
            "(?i)^\\s*\\(?\\s*(select|from|update|delete|insert|with|merge|call|\\{\\s*(\\?\\s*=\\s*)?call)\\b");

    /** EntityManager の createQuery などに渡した文字列を読む。読めない呼び出しは数えて警告する */
    private void readEntityManagerCalls(List<Path> javaFiles, List<ResolvedStatement> out, java.util.Set<Path> files) {
        List<String> unreadable = new ArrayList<>();
        List<String> unknownNames = new ArrayList<>();
        EntityOperations operations = new EntityOperations(sources.members());
        java.util.function.Predicate<Path> reaching = reaching();
        passed = new PassedSql(sources, evaluator);
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            if (!(text.contains("createQuery") || text.contains("createNativeQuery") || text.contains("createSQLQuery")
                    || text.contains("createNamedQuery") || text.contains("StoredProcedureQuery")
                    || text.contains("SelectionQuery") || text.contains("MutationQuery")
                    || text.contains("ibernateTemplate"))
                    || !(text.contains("persistence") || text.contains("hibernate") || reaching.test(file))) {
                continue;
            }
            Optional<CompilationUnit> unit;
            try {
                unit = sources.parse(file);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                continue;
            }
            if (unit.isEmpty()) {
                continue;
            }
            operations.clear();
            String[] lines = text.split("\\r\\n|\\n|\\r", -1);
            for (com.github.javaparser.ast.expr.MethodCallExpr call
                    : unit.get().findAll(com.github.javaparser.ast.expr.MethodCallExpr.class)) {
                try {
                    if (call.getArguments().isEmpty() || call.getScope().isEmpty()
                            || !QUERY_METHODS.contains(call.getNameAsString()) && !operations.templateQuery(call, unit.get())) {
                        continue;
                    }
                    readEntityManagerCall(file, lines, unit.get(), call, out, files, unreadable, unknownNames);
                } catch (RuntimeException | StackOverflowError | AssertionError e) {
                    unreadable.add(sources.relative(file) + ":" + call.getBegin().map(p -> p.line).orElse(0));
                }
            }
        }
        // 引数で受け取ったクエリは、そのメソッドを呼ぶ所で読む
        passed.find(javaFiles, (file, lines, unit, call, query, runner) -> readQuery(file, lines, unit, call,
                (com.github.javaparser.ast.expr.MethodCallExpr) runner.by(), query, runner, out, files, unreadable, unknownNames))
                .stream().filter(place -> !unreadable.contains(place)).forEach(unreadable::add);
        passed.linkOthers((key, caller) -> callers.get(key).add(caller));
        if (!unreadable.isEmpty()) {
            warn.accept("EntityManager の createQuery などに、文字列ではないクエリ（Criteria API の CriteriaQuery など）か、"
                    + "値の分からない文字列を渡している所が " + unreadable.size() + " か所あります（" + sources.ledger().places(unreadable)
                    + "）。そのクエリのテーブルと列は、検索と CRUD 表に出ません");
        }
        if (!unknownNames.isEmpty()) {
            warn.accept("見つからない名前付きクエリを createNamedQuery に渡している所が " + unknownNames.size() + " か所あります（"
                    + sources.ledger().places(unknownNames) + "）。エンティティにも orm.xml にも無い名前です（jar の中の orm.xml などに書いたものかもしれません）。"
                    + "そのテーブルと列は、検索と CRUD 表に出ません");
        }
    }

    /** EntityManager か Hibernate の Session を使うクラスを継承したファイル */
    private java.util.function.Predicate<Path> reaching() {
        if (reaching == null) {
            reaching = sources.inheritors().reaching(EntityOperations::mayContain, EntityOperations.PROVIDED);
        }
        return reaching;
    }

    private java.util.function.Predicate<Path> reaching;

    /** EntityManager の find や persist のように、エンティティを渡して読み書きする呼び出しを読む。読めないものは警告する */
    private void readEntityOperations(List<Path> javaFiles, List<ResolvedStatement> out, java.util.Set<Path> files) {
        List<String> unknown = new ArrayList<>();
        EntityOperations operations = new EntityOperations(sources.members());
        java.util.function.Predicate<Path> reaching = reaching();
        TypeBindings bindings = new TypeBindings(sources, javaFiles);
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            if (!EntityOperations.mayContain(text) && !(EntityOperations.mayCall(text) && reaching.test(file))) {
                continue;
            }
            CompilationUnit unit;
            try {
                unit = sources.parse(file).orElse(null);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                continue;
            }
            if (unit == null) {
                continue;
            }
            operations.clear();
            String[] lines = text.split("\\r\\n|\\n|\\r", -1);
            for (com.github.javaparser.ast.expr.Expression call : unit.findAll(
                    com.github.javaparser.ast.expr.Expression.class, e -> EntityOperations.method(e) != null)) {
                try {
                    EntityOperations.Kind kind = operations.kind(call, unit);
                    if (kind == null) {
                        continue;
                    }
                    java.util.Set<JpaEntities.Entity> candidates = new java.util.LinkedHashSet<>();
                    boolean complete = true;
                    for (String typeName : operations.entityTypes(call, unit, entities)) {
                        JpaEntities.Entity entity = entities.resolve(typeName, unit);
                        List<JpaEntities.Entity> found = entity != null ? List.of(entity)
                                : entities.implementations(typeName, unit);
                        List<TypeBindings.Bound> bounds = found.isEmpty() && typeName != null ? bindings.of(call, typeName)
                                : List.of();
                        if (!bounds.isEmpty() && bounds.size() <= MAX_BOUNDS) {
                            // 共通の DAO の T は、BaseDao<User> のように書いた型引数のエンティティにする
                            List<JpaEntities.Entity> known = bounds.stream().map(b -> entities.resolve(b.type(), b.unit()))
                                    .filter(java.util.Objects::nonNull).distinct().toList();
                            complete &= known.size() == bounds.size();
                            candidates.addAll(known);
                            continue;
                        }
                        complete &= !found.isEmpty() && found.size() <= MAX_IMPLEMENTATIONS;
                        candidates.addAll(found.size() <= MAX_IMPLEMENTATIONS ? found : List.of());
                    }
                    SpringDataMethods.Query q = candidates.isEmpty() ? null : operation(kind, List.copyOf(candidates));
                    if (q == null || !complete) {
                        unknown.add(sources.relative(file) + ":" + call.getBegin().map(p -> p.line).orElse(0));
                    }
                    if (q == null) {
                        continue;
                    }
                    addOperation(file, lines, unit, call, List.copyOf(candidates), complete, q,
                            kind == EntityOperations.Kind.READ || kind == EntityOperations.Kind.NATURAL ? operations.lock(call)
                                    : LockModes.Lock.NONE, out);
                    files.add(file);
                } catch (RuntimeException | StackOverflowError | AssertionError e) {
                    unknown.add(sources.relative(file) + ":" + call.getBegin().map(p -> p.line).orElse(0));
                }
            }
        }
        if (!unknown.isEmpty()) {
            warn.accept("EntityManager か Hibernate の Session の find や persist などに渡したエンティティが分からない所が "
                    + unknown.size() + " か所あります（" + sources.ledger().places(unknown) + "）。どの型か決まらない型引数（共通の DAO の T など）で受け取った"
                    + "エンティティ、" + MAX_IMPLEMENTATIONS + " 個より多くのエンティティが実装する型、読み込んだフォルダに無いエンティティなどです。そのテーブルと列は、検索と CRUD 表に出ません");
        }
    }

    /** 渡す値の型を実装したエンティティを、候補にする数の上限。これより多い型（共通の親クラスなど）は、分からないものとする */
    private static final int MAX_IMPLEMENTATIONS = 8;

    /** 共通の DAO の T に書いたエンティティを、候補にする数の上限。これより多ければ、分からないものとする */
    private static final int MAX_BOUNDS = 200;

    /** 候補のエンティティのすべての SQL。作れなければ null */
    private SpringDataMethods.Query operation(EntityOperations.Kind kind, List<JpaEntities.Entity> candidates) {
        java.util.Set<String> sqls = new java.util.LinkedHashSet<>();
        java.util.Set<String> notes = new java.util.LinkedHashSet<>();
        for (JpaEntities.Entity e : candidates) {
            SpringDataMethods.Query q = SpringDataMethods.operation(kind, e, entities);
            if (q == null) {
                return null;
            }
            sqls.addAll(q.sqls());
            notes.addAll(q.notes());
        }
        return new SpringDataMethods.Query(List.copyOf(sqls), List.copyOf(notes), EntityOperations.type(kind));
    }

    private void addOperation(Path file, String[] lines, CompilationUnit unit,
                              com.github.javaparser.ast.expr.Expression call, List<JpaEntities.Entity> found,
                              boolean complete, SpringDataMethods.Query q, LockModes.Lock lock, List<ResolvedStatement> out) {
        int line = call.getBegin().map(p -> p.line).orElse(1);
        TypeDeclaration<?> type = call.findAncestor(TypeDeclaration.class).orElse(null);
        String methodName = call.findAncestor(com.github.javaparser.ast.body.CallableDeclaration.class)
                .map(c -> c.getNameAsString()).orElse("<init>");
        String namespace = type == null ? "" : JavaMapperReader.namespace(unit, type);
        String id = JdbcQueryReader.uniqueId(callIds, file, namespace, methodName + "@" + line);
        List<String> notes = new ArrayList<>();
        notes.add("EntityManager か Hibernate の Session の " + EntityOperations.method(call) + " です。ソースに SQL が無いので、エンティティ "
                + String.join("、", found.stream().map(JpaEntities.Entity::entityName).toList())
                + " のテーブルと列から、実行する SQL を推定しました。");
        if (found.size() > 1) {
            notes.add("渡す値の候補のエンティティが " + found.size() + " 個あり、どれを渡すか分からないので、"
                    + "そのすべての SQL を並べています。");
        }
        if (!complete) {
            notes.add("渡す値の中に、エンティティの分からないものがあります。そのテーブルと列は入っていません。");
        }
        notes.addAll(q.notes());
        String display = SqlText.format(String.join(";\n\n", q.sqls()));
        ResolvedStatement s = withGraphs(new ResolvedStatement(file, sources.relative(file), namespace, id,
                type(q), "", SqlStatement.Source.JPA, line,
                call.getEnd().map(p -> p.line).orElse(line), new SqlResolver.Resolved(display, display,
                q.sqls().stream().map(SqlText::format).toList()), JavaMapperReader.extractCall(lines, call), notes),
                type(q).equals("SELECT") ? graphsAt(call, unit) : List.of());
        s = withLock(s, lock, found);
        outsideRepository.add(s);
        out.add(s);
        callers.computeIfAbsent(namespace + "." + id, k -> new ArrayList<>()).add(new Caller(file, sources.relative(file),
                line, (type == null ? "" : type.getNameAsString() + ".") + methodName, SqlText.codeLine(lines, line)));
    }

    /** EntityManager の呼び出しから作った文の、ファイルと namespace と id */
    private final java.util.Set<String> callIds = new java.util.HashSet<>();

    private void readEntityManagerCall(Path file, String[] lines, CompilationUnit unit,
                                       com.github.javaparser.ast.expr.MethodCallExpr call, List<ResolvedStatement> out,
                                       java.util.Set<Path> files, List<String> unreadable, List<String> unknownNames) {
        if (JdbcQueryReader.isMockMatcher(call.getArgument(0))) {
            // テストで when(entityManager.createNativeQuery(anyString())) のように置き換える式。クエリを作らない
            sources.ledger().place(sources.relative(file) + ":" + call.getBegin().map(p -> p.line).orElse(0));
            return;
        }
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, call.findAncestor(TypeDeclaration.class).orElse(null),
                ExprEvaluator.callableOf(call));
        readQuery(file, lines, unit, call, call, bound -> evaluator.evalBound(call.getArgument(0), ctx, bound).trim(), null,
                out, files, unreadable, unknownNames);
    }

    /** クエリを引数で受け取って実行するメソッドと、それを呼ぶ所 */
    private PassedSql passed;
    /** クエリを引数で受け取るメソッドを呼ぶ所と、そこで読んだクエリ */
    private final Map<String, java.util.Set<List<String>>> readCalls = new java.util.HashMap<>();

    /**
     * @param at     クエリを渡した所。文の場所と id にする
     * @param call   クエリを実行する EntityManager などの呼び出し
     * @param query  クエリの読み方
     * @param runner クエリを引数で受け取って実行するメソッド。EntityManager などに直接渡していれば null
     */
    private void readQuery(Path file, String[] lines, CompilationUnit unit, com.github.javaparser.ast.expr.MethodCallExpr at,
                           com.github.javaparser.ast.expr.MethodCallExpr call, PassedSql.Value query, PassedSql.Runner runner,
                           List<ResolvedStatement> out, java.util.Set<Path> files, List<String> unreadable,
                           List<String> unknownNames) {
        int line = at.getBegin().map(p -> p.line).orElse(1);
        int endLine = at.getEnd().map(p -> p.line).orElse(line);
        TypeDeclaration<?> type = at.findAncestor(TypeDeclaration.class).orElse(null);
        String methodName = at.findAncestor(com.github.javaparser.ast.body.CallableDeclaration.class)
                .map(c -> c.getNameAsString()).orElse("<init>");
        evaluator.takeUnread();
        evaluator.takeGuessed();
        evaluator.takeBranched();
        // if と else で足す文字列が分かれるときは、分かれ道の側ごとに読む（そのままつなげると文にならない）
        List<String> values = new ArrayList<>(evaluator.eachIfBranch(() -> query.eval(null)));
        boolean guessed = evaluator.takeGuessed() && (runner == null || values.stream().anyMatch(v -> v.contains("${")));
        if (runner != null && !readCalls.computeIfAbsent(sources.relative(file) + ":" + at.getRange().orElse(null),
                k -> new java.util.HashSet<>()).add(List.copyOf(values))) {
            // 渡した先のメソッドの 2 か所以上で、同じクエリを実行する
            evaluator.takeBranched();
            evaluator.takeUnread();
            return;
        }
        List<String> unknown = values.stream().filter(v -> v.startsWith("${")).toList();
        boolean waits = !unknown.isEmpty() && passed.add(file, at, query, unknown, call);
        if (waits) {
            // 呼ぶ所で読む。呼ぶ所が見つからなければ、PassedSql.find が返すので警告に出る
            sources.ledger().place(sources.relative(file) + ":" + line);
        }
        if (unknown.size() < values.size()) {
            values.removeAll(unknown);
        } else if (waits) {
            evaluator.takeBranched();
            evaluator.takeUnread();
            return;
        }
        if (values.stream().anyMatch(v -> QUERY_WORD.matcher(v).find())) {
            // String s = ""; と書いて、あとからクエリを入れる変数の、はじめの値
            values.removeIf(v -> v.isBlank() || v.equals("null"));
        }
        List<String> others = new ArrayList<>(values);
        String value = others.remove(0);
        boolean branched = evaluator.takeBranched();
        String code = SqlText.codeLine(lines, line);
        Caller caller = new Caller(file, sources.relative(file), line,
                (type == null ? "" : type.getNameAsString() + ".") + methodName, code);
        if (call.getNameAsString().startsWith("createNamed")) {
            String key = namedKeys.get(value);
            if (key == null) {
                unknownNames.add(sources.relative(file) + ":" + line);
            } else {
                callers.computeIfAbsent(key, k -> new ArrayList<>()).add(caller);
                noteLock(key, lockAt(call, unit), sources.relative(file) + ":" + line, out);
            }
            return;
        }
        if (call.getArgument(0) instanceof com.github.javaparser.ast.expr.ClassExpr) {
            // CriteriaBuilder の createQuery(User.class) は、クエリを組み立て始めるだけ
            return;
        }
        boolean storedProcedure = call.getNameAsString().equals("createStoredProcedureQuery");
        if (storedProcedure && PROCEDURE_NAME.matcher(value).matches()) {
            // 渡すのはプロシージャの名前。引数は registerStoredProcedureParameter で足すので、数は読まない
            value = callSql(value, -1);
            others.clear();
        } else if (value.isEmpty() || !QUERY_WORD.matcher(value).find()) {
            unreadable.add(sources.relative(file) + ":" + line);
            return;
        }
        boolean template = !QUERY_METHODS.contains(call.getNameAsString());
        boolean nativeQuery = !template && !JPQL_METHODS.contains(call.getNameAsString());
        String namespace = type == null ? "" : JavaMapperReader.namespace(unit, type);
        String id = JdbcQueryReader.uniqueId(callIds, file, namespace, methodName + "@" + line);
        List<String> notes = new ArrayList<>();
        // createSQLQuery と Hibernate 6 のメソッドは Hibernate の Session のもの
        String owner = HIBERNATE_METHODS.contains(call.getNameAsString()) ? "Hibernate の Session の "
                : template ? "Spring の HibernateTemplate の " : "EntityManager の ";
        if (runner != null) {
            owner = runner.label() + " に渡し、" + runner.place() + " で " + owner;
            if (runner.maybe()) {
                notes.add(PassedSql.MAYBE_NOTE);
            }
        }
        notes.add(storedProcedure ? "EntityManager の createStoredProcedureQuery で、ストアドプロシージャを呼びます。"
                : nativeQuery ? owner + call.getNameAsString() + " に渡した SQL です。"
                : owner + call.getNameAsString() + " に渡した JPQL を、テーブルと列の名前の SQL に置き換えて解析しています。");
        if (guessed) {
            notes.add("クエリの文字列に、ソースから値が決まらない部分があります。その部分は ${式} の形で残しました。");
        }
        if (unknown.size() > 0 && values.size() > 0 && !values.get(0).startsWith("${")) {
            notes.add(waits ? JdbcQueryReader.WAITS_NOTE : JdbcQueryReader.UNKNOWN_NOTE);
        }
        notes.addAll(evaluator.takeUnread());
        if (branched) {
            notes.add(JavaMapperReader.BRANCHED_NOTE);
        }
        ResolvedStatement s = statement(file, namespace, id, value, nativeQuery, null, null, line, endLine,
                JavaMapperReader.extractCall(lines, at), notes);
        if (!others.isEmpty()) {
            List<String> variants = new ArrayList<>(s.resolved().variants());
            for (String other : others) {
                List<String> more = new ArrayList<>();
                variants.add(toSql(other, nativeQuery, null, file, notes, false, more));
                variants.addAll(more);
            }
            notes.add(evaluator.ifBranchesNote(variants.size()));
            s = withVariants(s, variants, notes);
        }
        if (!nativeQuery && !storedProcedure && s.type().equals("SELECT")) {
            s = withLock(withGraphs(s, graphsAt(call, unit)), lockAt(call, unit), List.of());
        } else if (nativeQuery && !storedProcedure) {
            if (LockModes.refusedByNative(call) != LockModes.Lock.NONE) {
                s.notes().add(LockModes.NATIVE_NOTE);
            } else {
                s = withLock(s, lockAt(call, unit), List.of());
            }
        }
        outsideRepository.add(s);
        out.add(s);
        if (guessed && !storedProcedure) {
            ResolvedStatement made = s;
            PassedSql.Part[] part = new PassedSql.Part[1];
            part[0] = new PassedSql.Part(() -> {
                // 引数の部分に、呼び出し元が渡す値を入れたクエリを足す
                List<String> variants = new ArrayList<>(made.resolved().variants());
                List<String> all = new ArrayList<>(made.notes());
                for (String other : part[0].sqls()) {
                    List<String> more = new ArrayList<>();
                    more.add(0, toSql(other, nativeQuery, null, file, all, false, more));
                    more.stream().filter(v -> !variants.contains(v)).forEach(variants::add);
                }
                all.add(PassedSql.note(part[0]));
                ResolvedStatement changed = withVariants(made, variants, all);
                outsideRepository.remove(made);
                outsideRepository.add(changed);
                out.replaceAll(x -> x == made ? changed : x);
            });
            passed.addPart(file, at, query, values, part[0]);
        }
        files.add(file);
        callers.computeIfAbsent(namespace + "." + id, k -> new ArrayList<>()).add(caller);
        passed.made(at, namespace + "." + id);
    }

    private static ResolvedStatement withVariants(ResolvedStatement s, List<String> variants, List<String> notes) {
        return new ResolvedStatement(s.file(), s.relativePath(), s.namespace(), s.id(), s.type(), s.databaseId(),
                s.source(), s.startLine(), s.endLine(), new SqlResolver.Resolved(s.resolved().annotated(),
                s.resolved().plain(), variants), s.raw(), notes);
    }

    /**
     * Spring Data のリポジトリか。Repository、CrudRepository、JpaRepository など、Spring Data のインターフェースを継承した
     * インターフェースと、それを継承したインターフェース（共通のリポジトリ）を継承したインターフェース。
     * 名前が Repository で終わるだけの MyBatis の mapper は含めない
     */
    private boolean isRepository(ClassOrInterfaceDeclaration c, CompilationUnit unit) {
        return isRepository(c, unit, new java.util.HashSet<>());
    }

    private boolean isRepository(ClassOrInterfaceDeclaration c, CompilationUnit unit, java.util.Set<String> seen) {
        for (AnnotationExpr a : c.getAnnotations()) {
            if (a.getName().getIdentifier().equals("RepositoryDefinition")) {
                return true;
            }
        }
        Imports imports = Imports.of(unit);
        for (ClassOrInterfaceType t : c.getExtendedTypes()) {
            String name = t.getNameAsString();
            String full = t.getScope().isPresent() ? t.getNameWithScope() : imports.single(name);
            if (full != null && full.startsWith("org.springframework.data.")) {
                return true;
            }
            // import した型は、そのパッケージの型だけを探す
            String pkg = full != null && full.contains(".") ? full.substring(0, full.lastIndexOf('.'))
                    : unit.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
            Optional<JavaSources.TypeLocation> base = !seen.add(name) ? Optional.empty()
                    : sources.findType(name, pkg).filter(loc -> full == null || loc.unit().getPackageDeclaration()
                            .map(p -> p.getNameAsString()).orElse("").equals(pkg));
            if (base.isPresent()) {
                if (base.get().type() instanceof ClassOrInterfaceDeclaration b && b.isInterface()
                        && isRepository(b, base.get().unit(), seen)) {
                    return true;
                }
            } else if (full == null && imports.stars().stream().anyMatch(p -> p.startsWith("org.springframework.data."))) {
                // import org.springframework.data.jpa.repository.* のように * で import した Spring Data の型
                return true;
            }
        }
        return false;
    }

    /**
     * リポジトリが扱うエンティティのクラスの名前の候補。継承したインターフェースの最初の型引数（JpaRepository&lt;User, Long&gt;
     * の User）と、@RepositoryDefinition の domainClass
     */
    private static List<String> domainTypes(ClassOrInterfaceDeclaration c) {
        List<String> out = new ArrayList<>();
        for (ClassOrInterfaceType t : c.getExtendedTypes()) {
            if (t.getTypeArguments().isPresent() && !t.getTypeArguments().get().isEmpty()) {
                out.add(t.getTypeArguments().get().get(0).asString());
            }
        }
        for (AnnotationExpr a : c.getAnnotations()) {
            if (a.getName().getIdentifier().equals("RepositoryDefinition")) {
                JavaMapperReader.member(a, "domainClass")
                        .ifPresent(d -> out.add(d.toString().replaceFirst("\\.class$", "")));
            }
        }
        return out;
    }

    /** 継承したインターフェースの単純名を、読み込んだフォルダにある共通のリポジトリの先までたどって集める */
    private void allInterfaces(ClassOrInterfaceDeclaration c, CompilationUnit unit, java.util.Set<String> out) {
        for (ClassOrInterfaceType t : c.getExtendedTypes()) {
            String name = t.getNameAsString();
            if (!out.add(name)) {
                continue;
            }
            String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
            sources.findType(name, pkg).ifPresent(loc -> {
                if (loc.type() instanceof ClassOrInterfaceDeclaration base && base.isInterface()) {
                    allInterfaces(base, loc.unit(), out);
                }
            });
        }
    }

    /** エンティティのクラスが見つからないリポジトリのファイル。読み終えたら警告に出す */
    private final List<String> noEntity = new ArrayList<>();

    private void readRepository(JavaSources.TypeLocation repo, Map<String, Named> named, java.util.Set<Named> used,
                                List<ResolvedStatement> out) {
        ClassOrInterfaceDeclaration c = (ClassOrInterfaceDeclaration) repo.type();
        CompilationUnit unit = repo.unit();
        List<String> domains = domainTypes(c);
        JpaEntities.Entity entity = domains.stream().map(d -> entities.resolve(d, unit))
                .filter(java.util.Objects::nonNull).findFirst().orElse(null);
        String domain = domains.isEmpty() ? null : domains.get(0);
        CompilationUnit domainUnit = entity != null || domain == null ? null
                : entities.sourceType(domain, unit).map(JavaSources.TypeLocation::unit).orElse(null);
        java.util.Set<String> interfaces = new java.util.HashSet<>();
        allInterfaces(c, unit, interfaces);
        SpringDataStores.Store found = stores.store(repo.file(), unit, interfaces, domainUnit, entity != null);
        // MongoDB などの SQL を使わないストアのリポジトリと、JPA のエンティティの無いフォルダの JPA のリポジトリは読まない
        if (found == SpringDataStores.Store.OTHER) {
            return;
        }
        // 共通のリポジトリ（BaseRepository<T, ID> extends JpaRepository<T, ID>）の T はエンティティではない
        boolean typeVariable = domain != null && c.getTypeParameters().stream()
                .anyMatch(tp -> tp.getNameAsString().equals(domain));
        if (found == SpringDataStores.Store.JPA && entity == null && entities.isEmpty()) {
            if (domain != null && !typeVariable) {
                noEntity.add(sources.relative(repo.file()));
            }
            return;
        }
        if (found.relational()) {
            entity = domain == null ? null : entities.relational(domain, unit);
        }
        if (entity == null && domain != null && !typeVariable) {
            noEntity.add(sources.relative(repo.file()));
        }
        store = found;
        try {
            readRepository(repo, c, unit, entity, named, used, out);
        } finally {
            store = SpringDataStores.Store.JPA;
        }
    }

    private void readRepository(JavaSources.TypeLocation repo, ClassOrInterfaceDeclaration c, CompilationUnit unit,
                                JpaEntities.Entity entity, Map<String, Named> named, java.util.Set<Named> used,
                                List<ResolvedStatement> out) {
        String namespace = JavaMapperReader.namespace(unit, c);
        repositoryNamespaces.add(namespace);
        String[] lines = sources.text(repo.file()).split("\\r\\n|\\n|\\r", -1);
        java.util.Set<String> declared = new java.util.HashSet<>();
        // 引数の違う同じ名前のメソッド（findAll() と findAll(Pageable) など）は、呼び出し元を名前で探すので 1 つの文にまとめる
        Map<String, Integer> byName = new HashMap<>();
        for (MethodDeclaration m : c.getMethods()) {
            declared.add(m.getNameAsString());
            if (m.isDefault() || m.isStatic() || m.getBody().isPresent()) {
                continue;
            }
            try {
                ResolvedStatement s = withGraph(readMethod(repo.file(), lines, unit, namespace, entity, m, named, used), m,
                        unit, entity);
                Integer at = byName.get(m.getNameAsString());
                if (s != null && at != null) {
                    out.set(at, overload(out.get(at), s));
                } else if (s != null) {
                    byName.put(m.getNameAsString(), out.size());
                    out.add(s);
                }
                if (s == null && entity != null && !NO_SQL_METHODS.contains(m.getNameAsString())
                        && !implementedByImpl(repo, m.getNameAsString())) {
                    noQuery.add(sources.relative(repo.file()) + ":" + JavaMapperReader.line(m, false));
                }
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                warn.accept(sources.relative(repo.file()) + ":" + JavaMapperReader.line(m, true) + ": "
                        + m.getNameAsString() + " のクエリを読み取れません: " + e);
            }
        }
        if (entity != null) {
            readInherited(repo, lines, namespace, entity, declared, named, used, out);
        }
    }

    /** ロックを指定して読む文の SQL に FOR UPDATE を付け、FORCE_INCREMENT なら、バージョンの列を増やす UPDATE を足す */
    private ResolvedStatement withLock(ResolvedStatement s, LockModes.Lock lock, List<JpaEntities.Entity> candidates) {
        if (lock == LockModes.Lock.NONE || !s.type().equals("SELECT")) {
            return s;
        }
        List<String> variants = new ArrayList<>(s.resolved().variants());
        List<String> notes = new ArrayList<>(s.notes());
        String annotated = s.resolved().annotated();
        String plain = s.resolved().plain();
        if (lock.forUpdate()) {
            annotated = forUpdate(annotated);
            plain = forUpdate(plain);
            notes.add(lock.note());
        }
        if (lock.increments()) {
            List<String> increments = candidates.stream().map(e -> SpringDataMethods.increment(e, entities))
                    .filter(java.util.Objects::nonNull).distinct().map(SqlText::format).toList();
            variants.addAll(increments);
            for (String sql : increments) {
                annotated += ";\n\n" + sql;
                plain += ";\n\n" + sql;
            }
            notes.add(increments.isEmpty() ? "FORCE_INCREMENT のロックなので、バージョンの列も増やします。その列の UPDATE は入っていません。"
                    : "FORCE_INCREMENT のロックなので、バージョンの列も増やします。");
        }
        return new ResolvedStatement(s.file(), s.relativePath(), s.namespace(), s.id(), s.type(), s.databaseId(), s.source(),
                s.startLine(), s.endLine(), new SqlResolver.Resolved(annotated, plain, variants), s.raw(), notes);
    }

    /** 並べて表示する SQL のうち、エンティティを読む 1 つ目の SQL に FOR UPDATE を付ける */
    private static String forUpdate(String sql) {
        int end = sql.indexOf(";\n\n");
        String first = end < 0 ? sql : sql.substring(0, end);
        return first.stripTrailing() + "\nFOR UPDATE" + (end < 0 ? "" : sql.substring(end));
    }

    private final EntityGraphs graphs;

    /** クエリを作る呼び出しに続けて、setLockMode やヒントで指定するロックの種類 */
    private LockModes.Lock lockAt(com.github.javaparser.ast.expr.MethodCallExpr call, CompilationUnit unit) {
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, call.findAncestor(TypeDeclaration.class).orElse(null),
                ExprEvaluator.callableOf(call));
        return LockModes.ofQuery(call, e -> evaluator.eval(e, ctx));
    }

    /** 名前付きクエリを、ロックを指定して実行する所があれば注意に書く。ほかの所はロックなしで実行するので、SQL は変えない */
    private static void noteLock(String key, LockModes.Lock lock, String place, List<ResolvedStatement> out) {
        if (lock == LockModes.Lock.NONE) {
            return;
        }
        String note = place + " では、ロックを指定して実行します。" + (lock.forUpdate() ? "そのときの SQL には FOR UPDATE が付きます。" : "")
                + (lock.increments() ? "バージョンの列も増やします。その列の UPDATE は入っていません。" : "");
        out.stream().filter(s -> (s.namespace() + "." + s.id()).equals(key)).forEach(s -> s.notes().add(note));
    }

    /** リポジトリのメソッドに @EntityGraph があれば、そのグラフの関連を一緒に読む SQL を足す */
    private ResolvedStatement withGraph(ResolvedStatement s, MethodDeclaration m, CompilationUnit unit,
                                        JpaEntities.Entity entity) {
        // ネイティブ SQL のクエリでは、エンティティグラフを使わない
        boolean nativeQuery = m.getAnnotations().stream().anyMatch(a -> a.getNameAsString().endsWith("NativeQuery")
                || a.toString().replace(" ", "").contains("nativeQuery=true"));
        EntityGraphs.Graph graph = s == null || !s.type().equals("SELECT") || store.relational() || nativeQuery ? null
                : graphs.of(m, unit, entity);
        ResolvedStatement read = graph == null ? s : withGraphs(s, List.of(graph));
        if (read != null && nativeQuery && LockModes.ofMethod(m) != LockModes.Lock.NONE) {
            read.notes().add(LockModes.NATIVE_NOTE);
        }
        LockModes.Lock hint = LockModes.ofHints(m, e -> evaluator.eval(e, new ExprEvaluator.Ctx(unit,
                m.findAncestor(TypeDeclaration.class).orElse(null), null)));
        return read == null || nativeQuery && hint == LockModes.Lock.NONE ? read
                : withLock(read, hint != LockModes.Lock.NONE ? hint : LockModes.ofMethod(m), entity == null ? List.of() : List.of(entity));
    }

    /** EntityManager でエンティティを読む呼び出しと同じメソッドの中で、作るか受け取るエンティティグラフ */
    private List<EntityGraphs.Graph> graphsAt(com.github.javaparser.ast.Node call, CompilationUnit unit) {
        com.github.javaparser.ast.Node method = call.findAncestor(com.github.javaparser.ast.body.CallableDeclaration.class)
                .orElse(null);
        if (method == null || !GRAPH_WORD.matcher(method.toString()).find()) {
            return List.of();
        }
        return graphs.in(method, unit, call);
    }

    private static final java.util.regex.Pattern GRAPH_WORD = java.util.regex.Pattern.compile(
            "\\bEntityGraph\\b|EntityGraph\\(|(?:fetch|load)graph\"|(?i:_(?:fetch|load)_?graph\\b)");

    /** エンティティグラフの関連を LEFT JOIN で読む SQL を、文の SQL に足す */
    private ResolvedStatement withGraphs(ResolvedStatement s, List<EntityGraphs.Graph> found) {
        List<String> variants = new ArrayList<>(s.resolved().variants());
        List<String> notes = new ArrayList<>(s.notes());
        for (EntityGraphs.Graph graph : found) {
            String jpql = graphs.jpql(graph);
            if (jpql != null) {
                List<String> more = new ArrayList<>();
                variants.add(toSql(jpql, false, graph.entity(), s.file(), notes, false, more));
                variants.addAll(more);
                notes.add("エンティティグラフに書いた関連（" + String.join("、", graph.paths())
                        + "）を一緒に読むので、その SQL を解析に足しました。実際は文の SQL に LEFT JOIN で足します。");
            }
            if (!graph.unused().isEmpty()) {
                notes.add("@EntityGraph の attributePaths（" + String.join("、", graph.unused())
                        + "）は使われません。Spring Data は value の名前の @NamedEntityGraph があれば、そちらを使います。");
            }
            if (graph.unread()) {
                notes.add("エンティティグラフに書いた関連の一部が分かりません。そのテーブルは入っていません。");
            }
        }
        for (EntityGraphs.Graph graph : found) {
            if (graph.entity() != null && notes.removeIf(n -> n.startsWith(JpaEntities.eagerNoteStart(graph.entity())))) {
                // グラフで一緒に読む関連は、「入っていません」と書かない
                String eager = entities.eagerNote(graph.entity(), String.join("; ", variants));
                if (eager != null) {
                    notes.add(eager);
                }
            }
        }
        return found.isEmpty() ? s : withVariants(s, variants, notes);
    }

    /** クエリを決められなかったリポジトリのメソッド。読み終えたら警告に出す */
    private final List<String> noQuery = new ArrayList<>();

    /** リポジトリの名前に Impl を付けたクラスに、同じ名前のメソッドを書いているか。そのメソッドの SQL は、実装のクラスから読む */
    private boolean implementedByImpl(JavaSources.TypeLocation repo, String method) {
        String pkg = repo.unit().getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
        return sources.findType(repo.type().getNameAsString() + "Impl", pkg)
                .filter(loc -> !loc.type().getMethodsByName(method).isEmpty()).isPresent();
    }

    /** リポジトリが JpaRepository などから受け継ぐメソッドの文。リポジトリに同じ名前のメソッドを書いたものは除く */
    private void readInherited(JavaSources.TypeLocation repo, String[] lines, String namespace,
                               JpaEntities.Entity entity, java.util.Set<String> declared, Map<String, Named> named,
                               java.util.Set<Named> used, List<ResolvedStatement> out) {
        java.util.Set<String> interfaces = new java.util.LinkedHashSet<>();
        List<JavaSources.TypeLocation> bases = new ArrayList<>();
        collectInterfaces((ClassOrInterfaceDeclaration) repo.type(), repo.unit(), interfaces, bases,
                new java.util.HashSet<>());
        // 共通のリポジトリに書いたメソッドは、このリポジトリのエンティティのクエリにする
        // （@Query の #{#entityName} や、メソッドの名前から作るクエリは、継承したリポジトリごとに違う）
        for (JavaSources.TypeLocation base : bases) {
            if (fragment(repo, base)) {
                // 実装のクラスがあるインターフェース（CategoryRepositoryCustom など）のメソッドは、クエリではなく
                // その実装のメソッドを実行する。SQL は実装のクラスの EntityManager の呼び出しから読む
                for (MethodDeclaration m : base.type().getMethods()) {
                    declared.add(m.getNameAsString());
                    implemented.add(namespace + "#" + m.getNameAsString());
                }
                continue;
            }
            String[] baseLines = sources.text(base.file()).split("\\r\\n|\\n|\\r", -1);
            for (MethodDeclaration m : base.type().getMethods()) {
                if (m.isDefault() || m.isStatic() || m.getBody().isPresent() || !declared.add(m.getNameAsString())) {
                    continue;
                }
                try {
                    ResolvedStatement s = withGraph(readMethod(base.file(), baseLines, base.unit(), namespace, entity, m, named,
                            used), m, base.unit(), entity);
                    if (s != null) {
                        s.notes().add(0, "共通のリポジトリ " + base.type().getNameAsString() + " に書いたメソッドを、"
                                + entity.entityName() + " のクエリにしました。");
                        inherited.add(s);
                        out.add(s);
                    } else if (!NO_SQL_METHODS.contains(m.getNameAsString())
                            && !implementedByImpl(base, m.getNameAsString())) {
                        String at = sources.relative(base.file()) + ":" + JavaMapperReader.line(m, false);
                        if (!noQuery.contains(at)) {
                            noQuery.add(at);
                        }
                    }
                } catch (RuntimeException | StackOverflowError | AssertionError e) {
                    warn.accept(sources.relative(base.file()) + ":" + JavaMapperReader.line(m, true) + ": "
                            + m.getNameAsString() + " のクエリを読み取れません: " + e);
                }
            }
        }
        int start = repo.type().getName().getBegin().map(p -> p.line).orElse(1);
        int end = start;
        for (ClassOrInterfaceType t : ((ClassOrInterfaceDeclaration) repo.type()).getExtendedTypes()) {
            end = Math.max(end, t.getEnd().map(p -> p.line).orElse(end));
        }
        String raw = JavaMapperReader.extractHeader(lines, (ClassOrInterfaceDeclaration) repo.type());
        for (String method : SpringDataMethods.inherited(interfaces)) {
            if (declared.contains(method)) {
                continue;
            }
            SpringDataMethods.Query q = SpringDataMethods.query(method, entity, entities, interfaces, store);
            if (q == null) {
                continue;
            }
            List<String> notes = new ArrayList<>();
            notes.add("リポジトリが Spring Data から受け継ぐ " + method + " です。ソースにクエリが無いので、エンティティ "
                    + entity.entityName() + " のテーブルと列から、" + store.label() + " が実行する SQL を推定しました。");
            notes.addAll(q.notes());
            String display = SqlText.format(String.join(";\n\n", q.sqls()));
            List<String> variants = q.sqls().stream().map(SqlText::format).toList();
            ResolvedStatement s = new ResolvedStatement(repo.file(), sources.relative(repo.file()), namespace, method,
                    type(q), "", source(), start, end,
                    new SqlResolver.Resolved(display, display, variants), raw, notes);
            inherited.add(s);
            out.add(s);
        }
    }

    /**
     * リポジトリの部品（Spring Data の repository fragment）のインターフェースか。Spring Data と同じく、
     * インターフェースの名前か、リポジトリの名前に Impl を付けたクラスが、そのインターフェースを実装していれば部品にする
     */
    private boolean fragment(JavaSources.TypeLocation repo, JavaSources.TypeLocation base) {
        String name = base.type().getNameAsString();
        for (JavaSources.TypeLocation owner : List.of(base, repo)) {
            String pkg = owner.unit().getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
            Optional<JavaSources.TypeLocation> impl = sources.findType(owner.type().getNameAsString() + "Impl", pkg);
            if (impl.isPresent() && impl.get().type() instanceof ClassOrInterfaceDeclaration c && !c.isInterface()
                    && c.getImplementedTypes().stream().anyMatch(t -> t.getNameAsString().equals(name))) {
                return true;
            }
        }
        return false;
    }

    /**
     * リポジトリの部品のインターフェースから受け継ぐ、実装のクラスで処理するメソッド（「namespace#メソッド名」）。
     * ソースに SQL が無くても、SQL の見つからない呼び出しにしない
     */
    public java.util.Set<String> implementedMethods() {
        return implemented;
    }

    /**
     * SQL を持たないリポジトリのメソッド（flush）の呼び出しか。key は「namespace#メソッド名」。
     * リポジトリのほか、JpaRepository の型の変数から呼んだときも含める
     */
    public boolean noSqlMethod(String key) {
        int at = key.indexOf('#');
        if (at < 0 || !NO_SQL_METHODS.contains(key.substring(at + 1))) {
            return false;
        }
        String ns = key.substring(0, at);
        return repositoryNamespaces.contains(ns) || SpringDataMethods.known(ns.substring(ns.lastIndexOf('.') + 1));
    }

    /**
     * 継承したインターフェースの単純名を集める。読み込んだフォルダにある共通のリポジトリ（@NoRepositoryBean の
     * BaseRepository など）は bases に足し、その先の継承もたどる
     */
    private void collectInterfaces(ClassOrInterfaceDeclaration c, CompilationUnit unit, java.util.Set<String> out,
                                   List<JavaSources.TypeLocation> bases, java.util.Set<String> seen) {
        for (ClassOrInterfaceType t : c.getExtendedTypes()) {
            String name = t.getNameAsString();
            if (SpringDataMethods.known(name)) {
                out.add(name);
                continue;
            }
            if (!seen.add(name)) {
                continue;
            }
            String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
            sources.findType(name, pkg).ifPresent(loc -> {
                if (loc.type() instanceof ClassOrInterfaceDeclaration base && base.isInterface()) {
                    bases.add(loc);
                    collectInterfaces(base, loc.unit(), out, bases, seen);
                }
            });
        }
    }

    /** メソッドにクエリを書くアノテーション */
    private static final java.util.Set<String> QUERY_ANNOTATIONS = java.util.Set.of("Query", "NativeQuery");

    private ResolvedStatement readMethod(Path file, String[] lines, CompilationUnit unit, String namespace,
                                         JpaEntities.Entity entity, MethodDeclaration m, Map<String, Named> named,
                                         java.util.Set<Named> used) {
        int start = JavaMapperReader.line(m, true);
        int end = JavaMapperReader.line(m, false);
        String raw = JavaMapperReader.extract(lines, m);
        String id = m.getNameAsString();
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, m.findAncestor(TypeDeclaration.class).orElse(null), null);
        Optional<AnnotationExpr> query = m.getAnnotations().stream()
                .filter(a -> QUERY_ANNOTATIONS.contains(a.getName().getIdentifier())).findFirst();
        // Spring Data JPA 3.4 からの @NativeQuery は、@Query(nativeQuery = true) と同じ
        boolean nativeAnnotation = query.isPresent() && query.get().getName().getIdentifier().equals("NativeQuery");
        String queryName = query.flatMap(a -> JavaMapperReader.member(a, "name")).map(e -> evaluator.eval(e, ctx))
                .orElse("");
        String value = query.flatMap(a -> JavaMapperReader.member(a, "value")).map(e -> evaluator.eval(e, ctx))
                .orElse("").trim();
        if (query.isPresent() && !value.isEmpty()) {
            // Spring Data JDBC と R2DBC の @Query は、いつも SQL
            boolean nativeQuery = store.relational() || nativeAnnotation || query.flatMap(a -> JavaMapperReader.member(a, "nativeQuery"))
                    .map(e -> e instanceof BooleanLiteralExpr b && b.getValue()).orElse(false);
            List<String> notes = new ArrayList<>();
            notes.add(store.relational() ? store.label() + " の @Query の SQL です。"
                    : nativeAnnotation ? "Spring Data JPA の @NativeQuery の SQL です。"
                    : nativeQuery ? "Spring Data JPA の @Query（nativeQuery = true）の SQL です。"
                    : "Spring Data JPA の @Query の JPQL を、テーブルと列の名前の SQL に置き換えて解析しています。");
            List<String> parts = store == SpringDataStores.Store.JDBC && entity != null
                    && m.getType().asString().matches("(?s).*\\b" + entity.className().replaceFirst(".*\\.", "") + "\\b.*")
                    ? SpringDataMethods.aggregateSqls(entity, entities, false).sqls() : List.of();
            if (!parts.isEmpty()) {
                notes.add("エンティティを返すので、集約の中のエンティティも別の SQL で読みます（" + String.join("、", parts)
                        + "）。この読み取りは、文の SQL に入っていません。");
            }
            String count = query.flatMap(a -> JavaMapperReader.member(a, "countQuery"))
                    .map(e -> evaluator.eval(e, ctx)).orElse("").trim();
            return statement(file, namespace, id, value, nativeQuery, count.isEmpty() ? null : count, entity, start,
                    end, raw, notes);
        }
        Optional<AnnotationExpr> procedureAnnotation = m.getAnnotations().stream()
                .filter(a -> a.getName().getIdentifier().equals("Procedure")).findFirst();
        if (procedureAnnotation.isPresent() && !store.relational()) {
            String procedureQueryName = JavaMapperReader.member(procedureAnnotation.get(), "name")
                    .map(e -> evaluator.eval(e, ctx)).orElse("").trim();
            if (!procedureQueryName.isEmpty()) {
                queryName = procedureQueryName;
            } else {
                String procedureName = JavaMapperReader.member(procedureAnnotation.get(), "procedureName")
                        .or(() -> JavaMapperReader.member(procedureAnnotation.get(), "value"))
                        .map(e -> evaluator.eval(e, ctx)).orElse("").trim();
                Named byMethod = entity == null ? null : named(named, entity.entityName() + "." + id, entity);
                if (procedureName.isEmpty() && (byMethod == null || !procedure(byMethod))) {
                    procedureName = id;
                }
                if (!procedureName.isEmpty()) {
                    List<String> notes = new ArrayList<>();
                    notes.add("Spring Data JPA の @Procedure で、ストアドプロシージャ " + procedureName
                            + " を呼ぶメソッドです。");
                    return statement(file, namespace, id, callSql(procedureName, m.getParameters().size()), true,
                            null, entity, start, end, raw, notes);
                }
            }
        }
        // @Query(name = ...)、@Procedure(name = ...) か、「エンティティ名.メソッド名」の名前付きクエリ
        String name = !queryName.isEmpty() ? queryName : entity == null ? null : entity.entityName() + "." + id;
        Named n = name == null ? null : named(named, name, entity);
        if (n != null) {
            used.add(n);
            namedKeys.putIfAbsent(n.name(), namespace + "." + id);
            List<String> notes = new ArrayList<>();
            notes.add((n.file().toString().endsWith(".xml") ? "orm.xml"
                    : n.file().toString().endsWith(".properties") ? JDBC_NAMED_QUERIES
                    : "エンティティ " + (n.entity() != null ? n.entity().entityName() : "")) + " に書いた名前付き"
                    + (procedure(n) ? "のストアドプロシージャ " : "クエリ ")
                    + n.name() + " を実行するメソッドです（" + sources.relative(n.file()) + ":" + n.start() + "）。");
            return withLock(statement(file, namespace, id, n.query(), n.nativeQuery(), null, entity, start, end,
                    raw + "\n\n// ---- " + sources.relative(n.file()) + ":" + n.start() + " ----\n" + n.raw(), notes),
                    n.lock(), entity == null ? List.of() : List.of(entity));
        }
        if (query.isPresent() || procedureAnnotation.isPresent() || entity == null) {
            return null;
        }
        String jpql = DerivedQuery.toJpql(id, entity, entities);
        if (jpql == null && SpringDataMethods.baseMethod(id)) {
            return baseMethod(file, namespace, id, entity, m, start, end, raw);
        }
        if (jpql == null) {
            return null;
        }
        List<String> notes = new ArrayList<>();
        notes.add("メソッドの名前から " + store.label() + " が作るクエリを、JPQL（" + jpql + "）にしてから SQL に置き換えました。"
                + store.label() + " が実際に作る SQL とは、書き方が違うことがあります。");
        List<String> more = List.of();
        if (store == SpringDataStores.Store.JPA && (id.startsWith("delete") || id.startsWith("remove"))) {
            notes.add("Spring Data JPA は、条件に合うエンティティを読んでから 1 件ずつ削除します。"
                    + "cascade を書いた関連のエンティティの削除は入っていません。");
            SpringDataMethods.Query deletes = SpringDataMethods.deletesWithEntity(entity, entities);
            // はじめに、条件に合うエンティティを読む
            List<String> children = new ArrayList<>();
            more = new ArrayList<>();
            more.add(toSql(jpql.replaceFirst("^DELETE", "SELECT x"), false, entity, file, notes, true, children));
            more.addAll(children);
            more.addAll(deletes.sqls());
            notes.addAll(deletes.notes());
        }
        if (store == SpringDataStores.Store.JDBC && !jpql.startsWith("SELECT COUNT") && !id.startsWith("exists")
                && !id.startsWith("count")) {
            boolean delete = jpql.startsWith("DELETE");
            SpringDataMethods.Query aggregate = SpringDataMethods.aggregateSqls(entity, entities, delete);
            if (delete) {
                notes.add("Spring Data JDBC 3.4 までは、メソッドの名前から作る削除を実行できません（SELECT だけを実行します）。");
            }
            more = aggregate.sqls();
            notes.addAll(aggregate.notes());
        }
        if (jpql.contains(DerivedQuery.VECTOR_DISTANCE + "(")) {
            notes.add("Near と Within のベクトル検索の条件は、" + DerivedQuery.VECTOR_DISTANCE + " という関数で書きました。"
                    + "実際の関数（cosine_distance など）は、Score の型とデータベースで決まります。");
        }
        ResolvedStatement s = statement(file, namespace, id, jpql, false, null, entity, start, end, raw, notes, true);
        if (more.isEmpty()) {
            return s;
        }
        List<String> variants = new ArrayList<>(s.resolved().variants());
        String type = s.type();
        String instead = entities.deleteSql(entity);
        if (instead != null) {
            // @SQLDelete か @SoftDelete のエンティティは、1 件ずつの DELETE の代わりに、その SQL を実行する
            variants.set(0, SqlText.format(instead));
            type = statementType(instead);
        }
        variants.addAll(more);
        String display = SqlText.format(String.join(";\n\n", variants));
        return new ResolvedStatement(s.file(), s.relativePath(), s.namespace(), s.id(), type, s.databaseId(),
                s.source(), s.startLine(), s.endLine(), new SqlResolver.Resolved(display, display, variants), s.raw(),
                instead == null ? s.notes() : java.util.stream.Stream.concat(s.notes().stream(),
                        java.util.stream.Stream.of("@SQLDelete か @SoftDelete があるので、DELETE の代わりに UPDATE などの SQL を実行します。"))
                        .toList());
    }

    /** 同じ名前のメソッドの文を 1 つにまとめる。SQL が違えば、両方の SQL を文の SQL にする */
    private static ResolvedStatement overload(ResolvedStatement a, ResolvedStatement b) {
        List<String> notes = new ArrayList<>(a.notes());
        String note = "引数の違う同じ名前のメソッドを、1 つの文にまとめました（" + a.startLine() + " 行目と " + b.startLine()
                + " 行目）。";
        boolean same = a.resolved().plain().equals(b.resolved().plain());
        notes.add(note + (same ? "SQL は同じです。" : "SQL はそれぞれのメソッドのものを並べています。"));
        for (String n : b.notes()) {
            if (!notes.contains(n)) {
                notes.add(n);
            }
        }
        SqlResolver.Resolved resolved = a.resolved();
        if (!same) {
            List<String> variants = new ArrayList<>(a.resolved().variants());
            variants.addAll(b.resolved().variants());
            resolved = new SqlResolver.Resolved(a.resolved().annotated() + ";\n\n" + b.resolved().annotated(),
                    a.resolved().plain() + ";\n\n" + b.resolved().plain(), variants);
        }
        return new ResolvedStatement(a.file(), a.relativePath(), a.namespace(), a.id(), a.type(), a.databaseId(),
                a.source(), a.startLine(), Math.max(a.endLine(), b.endLine()), resolved, a.raw() + "\n\n" + b.raw(),
                notes);
    }

    /** 条件を渡す引数の型（Example、Specification、Querydsl の Predicate） */
    private static final java.util.Set<String> DYNAMIC_PARAMS = java.util.Set.of("Example", "Specification",
            "Predicate");

    /**
     * リポジトリに書いた findAll や save など、CrudRepository などと同じ名前のメソッド。Spring Data はクエリを作らずに
     * 受け継ぐメソッドと同じ処理を実行するので、その SQL を推定する
     */
    private ResolvedStatement baseMethod(Path file, String namespace, String id, JpaEntities.Entity entity,
                                         MethodDeclaration m, int start, int end, String raw) {
        boolean dynamic = m.getParameters().stream().anyMatch(p -> p.getType() instanceof ClassOrInterfaceType t
                && DYNAMIC_PARAMS.contains(t.getNameAsString()));
        SpringDataMethods.Query q = SpringDataMethods.query(id, entity, entities,
                dynamic ? java.util.Set.of("QueryByExampleExecutor") : java.util.Set.of(), store);
        if (q == null) {
            return null;
        }
        List<String> notes = new ArrayList<>();
        notes.add("Spring Data の CrudRepository などと同じ名前のメソッド " + id + " です。Spring Data はクエリを作らず、"
                + "受け継ぐメソッドと同じ処理を実行するので、エンティティ " + entity.entityName()
                + " のテーブルと列から SQL を推定しました。");
        notes.addAll(q.notes());
        String display = SqlText.format(String.join(";\n\n", q.sqls()));
        List<String> variants = q.sqls().stream().map(SqlText::format).toList();
        return new ResolvedStatement(file, sources.relative(file), namespace, id, type(q), "",
                source(), start, end, new SqlResolver.Resolved(display, display, variants), raw, notes);
    }

    /** 読んでいるリポジトリのストアの文の種類 */
    private SqlStatement.Source source() {
        return switch (store) {
            case JDBC -> SqlStatement.Source.SPRING_DATA_JDBC;
            case R2DBC -> SqlStatement.Source.SPRING_DATA_R2DBC;
            default -> SqlStatement.Source.JPA;
        };
    }

    /** orm.xml のルートの要素 */
    private static final java.util.regex.Pattern ORM_ROOT = java.util.regex.Pattern.compile("<entity-mappings[\\s>]");

    /** orm.xml の named-query と named-native-query を読む。entity 要素の中に書いたものも読む */
    private void readOrmXml(Path file, Map<String, Named> named, List<Named> order) {
        String text;
        try {
            text = JavaSources.decode(java.nio.file.Files.readAllBytes(file));
        } catch (java.io.IOException e) {
            return;
        }
        if (!ORM_ROOT.matcher(text).find()) {
            return;
        }
        javasqlsearch.xml.XNode root;
        try {
            root = javasqlsearch.xml.XmlLoader.parseText(text, file.toUri().toString());
        } catch (java.io.IOException | org.xml.sax.SAXException e) {
            warn.accept(sources.relative(file) + ": orm.xml を XML として解析できません: " + e.getMessage());
            return;
        }
        String[] lines = text.split("\\r\\n|\\n|\\r", -1);
        String pkg = root.childElements("package").stream().map(JpaQueryReader::textOf).findFirst().orElse("").trim();
        readOrmQueries(file, lines, root, null, named, order);
        for (javasqlsearch.xml.XNode e : root.childElements("entity")) {
            String cls = e.attr("class") == null ? "" : e.attr("class").trim();
            JpaEntities.Entity entity = entities.byClass(cls.contains(".") || pkg.isEmpty() ? cls : pkg + "." + cls);
            readOrmQueries(file, lines, e, entity, named, order);
        }
    }

    private void readOrmQueries(Path file, String[] lines, javasqlsearch.xml.XNode parent,
                                JpaEntities.Entity entity, Map<String, Named> named, List<Named> order) {
        for (String element : List.of("named-query", "named-native-query")) {
            for (javasqlsearch.xml.XNode q : parent.childElements(element)) {
                String name = q.attr("name") == null ? "" : q.attr("name").trim();
                String query = q.childElements("query").stream().map(JpaQueryReader::textOf).findFirst().orElse("")
                        .trim();
                if (name.isEmpty() || query.isEmpty()) {
                    continue;
                }
                JpaEntities.Entity e = entity;
                if (e == null && name.contains(".")) {
                    e = entities.byName(name.substring(0, name.lastIndexOf('.')), null, file);
                }
                Named n = new Named(name, query, element.equals("named-native-query"), file,
                        XmlSource.startLine(lines, q), q.endLine(), XmlSource.source(lines, q), e, lockOf(q));
                if (named.putIfAbsent(name, n) == null) {
                    order.add(n);
                } else {
                    warn.accept(sources.relative(file) + ":" + q.startLine() + ": 名前付きクエリの名前が重複しています: " + name);
                }
            }
        }
        for (javasqlsearch.xml.XNode q : parent.childElements("named-stored-procedure-query")) {
            String name = q.attr("name") == null ? "" : q.attr("name").trim();
            String procedure = q.attr("procedure-name") == null ? "" : q.attr("procedure-name").trim();
            if (name.isEmpty() || procedure.isEmpty()) {
                continue;
            }
            JpaEntities.Entity e = entity;
            if (e == null && name.contains(".")) {
                e = entities.byName(name.substring(0, name.lastIndexOf('.')), null, file);
            }
            addNamed(named, order, new Named(name, callSql(procedure, q.childElements("parameter").size()), true, file,
                    XmlSource.startLine(lines, q), q.endLine(), XmlSource.source(lines, q), e, LockModes.Lock.NONE));
        }
    }

    /** orm.xml の名前付きクエリに書いたロックの種類 */
    private static LockModes.Lock lockOf(javasqlsearch.xml.XNode query) {
        return java.util.stream.Stream.concat(
                query.childElements("lock-mode").stream().map(n -> LockModes.ofXml(null, textOf(n))),
                query.childElements("hint").stream().map(n -> LockModes.ofXml(String.valueOf(n.attr("name")),
                        String.valueOf(n.attr("value"))))).filter(l -> l != LockModes.Lock.NONE).findFirst().orElse(LockModes.Lock.NONE);
    }

    private void addNamed(Map<String, Named> named, List<Named> order, Named n) {
        Named old = named.putIfAbsent(n.name(), n);
        if (old == null) {
            order.add(n);
        } else if (old.entity() != null && n.entity() != null && old.entity() != n.entity()) {
            // いくつものアプリを 1 つのフォルダに置くと、別のエンティティに同じ名前を付けることがある。エンティティごとに分けて持つ
            named.putIfAbsent(old.name() + "\0" + old.entity().className(), old);
            if (named.putIfAbsent(n.name() + "\0" + n.entity().className(), n) == null) {
                order.add(n);
            } else {
                warn.accept(sources.relative(n.file()) + ":" + n.start() + ": 名前付きクエリの名前が重複しています: " + n.name());
            }
        } else {
            warn.accept(sources.relative(n.file()) + ":" + n.start() + ": 名前付きクエリの名前が重複しています: " + n.name());
        }
    }

    /** Spring Data JDBC が名前付きクエリを読むファイルの名前（既定は META-INF の下） */
    private static final String JDBC_NAMED_QUERIES = "jdbc-named-queries.properties";

    /**
     * Spring Data JDBC の jdbc-named-queries.properties の名前付きクエリを読む。キーは「エンティティのクラスの単純名.メソッド名」、
     * 値は SQL。リポジトリのメソッドの文としてだけ使うので、namedOrder には足さない
     */
    private void readJdbcNamedQueries(Path file, Map<String, Named> named) {
        String text;
        java.util.Properties props = new java.util.Properties();
        try {
            text = java.nio.file.Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
            props.load(new java.io.StringReader(text));
        } catch (java.io.IOException | IllegalArgumentException e) {
            warn.accept(sources.relative(file) + ": 名前付きクエリのファイルを読めません: " + e.getMessage());
            return;
        }
        String[] lines = text.split("\\r\\n|\\n|\\r", -1);
        for (String key : props.stringPropertyNames()) {
            String query = props.getProperty(key).trim();
            if (query.isEmpty()) {
                continue;
            }
            int line = 1;
            for (int i = 0; i < lines.length; i++) {
                String l = lines[i].stripLeading();
                if (l.startsWith(key)
                        && (l.length() == key.length() || "=: \t".indexOf(l.charAt(key.length())) >= 0)) {
                    line = i + 1;
                    break;
                }
            }
            Named n = new Named(key, query, true, file, line, line, key + "=" + query, null,
                    LockModes.Lock.NONE);
            if (named.putIfAbsent(key, n) != null) {
                warn.accept(sources.relative(file) + ":" + line + ": 名前付きクエリの名前が重複しています: " + key);
            }
        }
    }

    /** 名前付きクエリを探す。別のエンティティに同じ名前のクエリがあれば、entity のものにする */
    private static Named named(Map<String, Named> named, String name, JpaEntities.Entity entity) {
        Named own = entity == null ? null : named.get(name + "\0" + entity.className());
        return own != null ? own : named.get(name);
    }

    /** ストアドプロシージャを呼ぶ JDBC のエスケープ。引数の数が分からなければ（-1）、括弧を書かない */
    private static String callSql(String procedure, int parameters) {
        return "{call " + procedure + (parameters < 0 ? "" : "(" + String.join(", ", java.util.Collections.nCopies(parameters, "?")) + ")") + "}";
    }

    /** 名前付きのストアドプロシージャか */
    private static boolean procedure(Named n) {
        return n.query().startsWith("{call ");
    }

    /** 要素の中の文字 */
    private static String textOf(javasqlsearch.xml.XNode node) {
        StringBuilder sb = new StringBuilder();
        for (javasqlsearch.xml.XNode c : node.children()) {
            sb.append(c.isText() ? c.text() : textOf(c));
        }
        return sb.toString();
    }

    /** エンティティの @NamedQuery、@NamedNativeQuery と、それを並べた @NamedQueries などを読む */
    private void readNamed(Path file, String[] lines, CompilationUnit unit, TypeDeclaration<?> type,
                           Map<String, Named> named, List<Named> order) {
        JpaEntities.Entity entity = entities.byClass(JavaMapperReader.namespace(unit, type).replace('$', '.'));
        if (entity == null) {
            return;
        }
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, type, null);
        List<AnnotationExpr> list = new ArrayList<>();
        for (AnnotationExpr a : type.getAnnotations()) {
            String n = a.getName().getIdentifier();
            if (n.equals("NamedQuery") || n.equals("NamedNativeQuery") || n.equals("NamedStoredProcedureQuery")) {
                list.add(a);
            } else if (n.equals("NamedQueries") || n.equals("NamedNativeQueries")
                    || n.equals("NamedStoredProcedureQueries")) {
                JavaMapperReader.member(a, "value").ifPresent(v -> {
                    if (v instanceof ArrayInitializerExpr arr) {
                        arr.getValues().forEach(e -> {
                            if (e instanceof AnnotationExpr inner) {
                                list.add(inner);
                            }
                        });
                    } else if (v instanceof AnnotationExpr inner) {
                        list.add(inner);
                    }
                });
            }
        }
        for (AnnotationExpr a : list) {
            String name = JavaMapperReader.member(a, "name").map(e -> evaluator.eval(e, ctx)).orElse("");
            String kind = a.getName().getIdentifier();
            String query;
            if (kind.equals("NamedStoredProcedureQuery")) {
                String procedureName = JavaMapperReader.member(a, "procedureName").map(e -> evaluator.eval(e, ctx))
                        .orElse("").trim();
                int parameters = JavaMapperReader.member(a, "parameters")
                        .map(e -> e instanceof ArrayInitializerExpr arr ? arr.getValues().size() : 1).orElse(0);
                query = procedureName.isEmpty() ? "" : callSql(procedureName, parameters);
            } else {
                query = JavaMapperReader.member(a, "query").map(e -> evaluator.eval(e, ctx)).orElse("").trim();
            }
            if (name.isEmpty() || query.isEmpty()) {
                continue;
            }
            int start = a.getBegin().map(p -> p.line).orElse(1);
            int end = a.getEnd().map(p -> p.line).orElse(start);
            addNamed(named, order, new Named(name, query, !kind.equals("NamedQuery"), file, start, end,
                    JavaMapperReader.extract(lines, a), entity, LockModes.ofNamed(a, e -> evaluator.eval(e, ctx))));
        }
    }

    private ResolvedStatement statement(Path file, String namespace, String id, String query, boolean nativeQuery,
                                        String countQuery, JpaEntities.Entity entity, int start, int end, String raw,
                                        List<String> notes) {
        return statement(file, namespace, id, query, nativeQuery, countQuery, entity, start, end, raw, notes, false);
    }

    /** derived なら、メソッドの名前から作るクエリ（関連をたどる式を LEFT JOIN でつなぐ） */
    private ResolvedStatement statement(Path file, String namespace, String id, String query, boolean nativeQuery,
                                        String countQuery, JpaEntities.Entity entity, int start, int end, String raw,
                                        List<String> notes, boolean derived) {
        List<String> more = new ArrayList<>();
        String sql = toSql(query, nativeQuery, entity, file, notes, derived, more);
        List<String> variants = new ArrayList<>(List.of(sql));
        variants.addAll(more);
        String display = SqlText.format(String.join(";\n\n", variants));
        if (countQuery != null) {
            String count = toSql(countQuery, nativeQuery, entity, file, notes, false, more);
            variants.add(count);
            notes.add("ページ分けの件数を数える countQuery（" + count + "）のテーブルと列も、解析に含めています。");
        }
        String type = statementType(sql);
        return new ResolvedStatement(file, sources.relative(file), namespace, id, type, "", source(),
                start, end, new SqlResolver.Resolved(display, display, variants), raw, notes);
    }

    /** Hibernate のネイティブ SQL の、既定のスキーマとカタログの置き場所 */
    private static final java.util.regex.Pattern HIBERNATE_SCHEMA = java.util.regex.Pattern.compile(
            "\\{h-(?:schema|catalog|domain)\\}");

    /** LIKE の後ろの、% を前か後ろに付けたパラメーター（Spring Data の書き方） */
    private static final java.util.regex.Pattern LIKE_WILDCARD = java.util.regex.Pattern.compile(
            "(?i)(\\bLIKE\\s*)(?:%(\\?\\d*|:[A-Za-z_]\\w*)%?|(?=[:?])(\\?\\d*|:[A-Za-z_]\\w*)%)");

    /** @param more 同じ文でほかのテーブルにも実行する SQL を足す所 */
    private String toSql(String query, boolean nativeQuery, JpaEntities.Entity entity, Path file, List<String> notes,
                         boolean derived, List<String> more) {
        sources.ledger().sql(query);
        String text = query;
        if (entity != null) {
            text = ENTITY_NAME.matcher(text).replaceAll(java.util.regex.Matcher.quoteReplacement(
                    nativeQuery ? entity.table() : entity.entityName()));
        }
        // Spring Data は LIKE の %:name% の % を外し、値の前後に付けて渡す。そのままでは構文解析できないので同じように外す
        java.util.regex.Matcher like = LIKE_WILDCARD.matcher(text);
        if (like.find()) {
            text = like.replaceAll(m -> java.util.regex.Matcher.quoteReplacement(
                    m.group(1) + (m.group(2) != null ? m.group(2) : m.group(3))));
            String note = "LIKE のパラメーターの前後の %（%:name% など）は、Spring Data が値に付けて渡すので、外して解析しています。";
            if (!notes.contains(note)) {
                notes.add(note);
            }
        }
        if (nativeQuery && HIBERNATE_SCHEMA.matcher(text).find()) {
            // Hibernate は {h-schema} を既定のスキーマの名前とドットに置き換える。スキーマは分からないので外す
            text = HIBERNATE_SCHEMA.matcher(text).replaceAll("");
            String note = "Hibernate の {h-schema} などは、既定のスキーマの名前になるので、外して解析しています。";
            if (!notes.contains(note)) {
                notes.add(note);
            }
        }
        if (nativeQuery) {
            return SqlText.format(text.replaceAll("[:?]#\\{(?:[^{}]|\\{[^{}]*\\})*\\}", "?"));
        }
        Jpql.Result r = Jpql.toSql(entities, text, entity, file, derived);
        for (String note : r.notes()) {
            if (!notes.contains(note)) {
                notes.add(note);
            }
        }
        r.more().forEach(m -> more.add(SqlText.format(m)));
        return SqlText.format(r.sql());
    }

    /** @SQLInsert などでストアドプロシージャを呼ぶときは、そのあとの SQL か、操作の種類で決める */
    private static String type(SpringDataMethods.Query q) {
        String type = statementType(q.sqls().get(0));
        // {call p(?)} のほか、{ } を付けない call p(?) と、プロシージャの名前だけも書ける
        return q.type() != null && type.equals("SELECT") && !SELECT.matcher(q.sqls().get(0)).find() ? q.type() : type;
    }

    private static final java.util.regex.Pattern SELECT = java.util.regex.Pattern.compile("(?i)^[\\s(]*(?:select|with)\\b");

    /**
     * SQL の最初の語から、SELECT / INSERT / UPDATE / DELETE を決める。テーブルを作る、変える、消す SQL（CREATE、ALTER、DROP）は、
     * mapper XML で &lt;update&gt; に書くのと同じく UPDATE にする
     */

    static String statementType(String sql) {
        String first = sql.trim().replaceFirst("^\\(+", "").split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
        return switch (first) {
            case "INSERT", "MERGE", "REPLACE", "UPSERT", "LOAD" -> "INSERT";
            case "COPY" -> sql.matches("(?is)\\s*copy\\s+[^\\s(]+\\s*(?:\\([^)]*\\)\\s*)?from\\b.*") ? "INSERT" : "SELECT";
            case "UPDATE", "CREATE", "ALTER", "DROP", "RENAME", "COMMENT" -> "UPDATE";
            case "DELETE", "TRUNCATE" -> "DELETE";
            default -> "SELECT";
        };
    }
}
