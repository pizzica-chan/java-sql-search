package javasqlsearch.core;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import javasqlsearch.javasrc.CallerFinder;
import javasqlsearch.javasrc.DeepStack;
import javasqlsearch.javasrc.JavaMapperReader;
import javasqlsearch.javasrc.VariableTracer;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.javasrc.Leftovers;
import javasqlsearch.javasrc.JdbcQueryReader;
import javasqlsearch.javasrc.JpaEntities;
import javasqlsearch.javasrc.JpaQueryReader;
import javasqlsearch.javasrc.MybatisPlusMethods;
import javasqlsearch.javasrc.WrapperColumns;
import javasqlsearch.javasrc.LibraryMappers;
import javasqlsearch.model.Caller;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlAnalysis;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.model.SqlVariable;
import javasqlsearch.model.UnresolvedCall;
import javasqlsearch.model.WrapperUse;
import javasqlsearch.model.XmlBean;
import javasqlsearch.sql.SqlAnalyzer;
import javasqlsearch.xml.XNode;
import javasqlsearch.xml.XmlLoader;
import org.xml.sax.SAXParseException;

/**
 * フォルダの下にある mapper XML と、MyBatis のアノテーションを書いた Java のソースを読み、すべての文を SQL に展開する。
 *
 * <p>読む順番は次のとおり。
 * <ol>
 *   <li>mybatis-config.xml、application.properties、application.yml から、${...} を置き換える値を読む</li>
 *   <li>すべての mapper XML の sql 要素を集める（ほかの mapper の sql 要素も include できるため）</li>
 *   <li>mapper XML の文と、Java のアノテーションの文を SQL に展開する</li>
 *   <li>展開した SQL を構文解析して、テーブルと列を取り出す（並列に行う）</li>
 * </ol>
 */
public final class MapperScanner {

    private static final Set<String> STATEMENT_TAGS = Set.of("select", "insert", "update", "delete");
    /** 読まないフォルダ。target などのビルドの出力にはソースと同じ mapper XML のコピーがあるため読まない。 */
    private static final Set<String> SKIP_DIRS = Set.of(
            ".git", ".svn", ".hg", "node_modules", ".idea", ".gradle", ".vscode", ".settings");

    /**
     * ビルドの出力のフォルダの名前。ソースのフォルダ（src）の中ではパッケージの名前（com.example.batch.out など）
     * やリソースのフォルダの名前のことがあるので読む
     */
    private static final Set<String> OUTPUT_DIRS = Set.of("target", "build", "bin", "out");
    private static final Pattern MAPPER_ROOT = Pattern.compile("<mapper[\\s>]");
    /** XML のコメント */
    private static final Pattern XML_COMMENT = Pattern.compile("(?s)<!--.*?(-->|$)");
    private static final Pattern CONFIG_ROOT = Pattern.compile("<configuration[\\s>]");
    private static final Pattern SQL_MAP_ROOT = Pattern.compile("<sqlMap[\\s>]");
    private static final Pattern MAPPER_DOCTYPE = Pattern.compile("<!DOCTYPE\\s+mapper[\\s>]");
    private static final Pattern XML_ENCODING = Pattern.compile(
            "^\\s*<\\?xml[^>]*encoding\\s*=\\s*[\"']([A-Za-z0-9._:-]+)[\"']");

    private record Mapper(Path file, String relativePath, String namespace, XNode root, String[] lines) {
    }

    /** otherJvm は読まない Groovy と Scala のソース */
    private record Files3(List<Path> xml, List<Path> java, List<Path> properties, List<String> failed,
                          List<Path> kotlin, List<Path> otherJvm) {
        List<Path> all() {
            List<Path> all = new ArrayList<>(xml);
            all.addAll(java);
            all.addAll(properties);
            return List.copyOf(all);
        }
    }

    private MapperScanner() {
    }

    /**
     * @param root     読み込むフォルダ
     * @param progress 読み込みの進み具合を受け取る。不要なら null
     */
    public static LoadResult load(Path root, Consumer<String> progress) throws IOException {
        return load(root, progress, true);
    }

    /**
     * @param traceVariables SQL に残った ${...} の値を、呼び出し元からたどるか。たどらなければ、文の variables は空
     */
    public static LoadResult load(Path root, Consumer<String> progress, boolean traceVariables) throws IOException {
        try {
            return DeepStack.call(() -> read(root, progress, traceVariables));
        } catch (IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("読み込みを中断しました: " + e, e);
        }
    }

    private static LoadResult read(Path root, Consumer<String> progress, boolean traceVariables) throws IOException {
        Consumer<String> report = progress == null ? s -> { } : progress;
        List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        // 読み込みのお知らせ。対応の要らない説明（SQL を推定した文など）で、画面では警告と分けて出す
        List<String> notes = new ArrayList<>();
        Files3 files = findFiles(root);
        warnings.addAll(files.failed());
        if (!files.kotlin().isEmpty()) {
            warnings.add("Kotlin のソース（.kt）が " + files.kotlin().size() + " 個あります（"
                    + root.relativize(files.kotlin().get(0)) + (files.kotlin().size() > 1 ? " ほか" : "")
                    + "）。Kotlin のソースは読まないので、その中に書いた mapper の SQL と、mapper の呼び出しは、"
                    + "一覧、呼び出し元、影響範囲に出ません");
        }
        if (!files.otherJvm().isEmpty()) {
            warnings.add("Groovy か Scala のソース（.groovy、.scala）が " + files.otherJvm().size() + " 個あります（"
                    + root.relativize(files.otherJvm().get(0)) + (files.otherJvm().size() > 1 ? " ほか" : "")
                    + "）。これらのソースは読まないので、その中に書いた mapper の SQL と、mapper の呼び出しは、"
                    + "一覧、呼び出し元、影響範囲に出ません");
        }

        ConfigProperties config = new ConfigProperties(root, files.properties(), warnings::add);
        List<Mapper> mappers = new ArrayList<>();
        List<XmlBean> xmlBeans = new ArrayList<>();
        int count = 0;
        for (Path file : files.xml()) {
            count++;
            if (count % 20 == 0 || count == files.xml().size()) {
                report.accept("XML を読み込み中: " + count + " / " + files.xml().size());
            }
            Mapper mapper = readXml(root, file, config, warnings, xmlBeans);
            if (mapper != null) {
                mappers.add(mapper);
            }
        }
        config.readSpringBoot();

        Map<String, List<SqlResolver.Fragment>> fragments = collectFragments(mappers, warnings);
        SqlResolver resolver = new SqlResolver(fragments, config.values(), config.alternatives(), warnings::add);

        List<ResolvedStatement> resolved = new ArrayList<>();
        for (Mapper mapper : mappers) {
            resolveMapper(mapper, resolver, resolved, warnings);
        }

        report.accept("Java のソースを読み込み中");
        JavaSources sources = new JavaSources(root, files.java(), warnings::add);
        sources.settings(new SettingValues(root, files.properties(), warnings::add));
        sources.beans(xmlBeans);
        JavaMapperReader javaReader = new JavaMapperReader(sources, resolver, warnings::add);
        List<ResolvedStatement> fromJava = javaReader.read(files.java(), n -> report.accept(
                "Java のソースを読み込み中: " + n + " / " + files.java().size()));
        resolved.addAll(fromJava);

        // JPA のクエリ（Spring Data JPA のリポジトリ、エンティティと orm.xml の名前付きクエリ、EntityManager に渡したクエリ）
        JpaEntities jpaEntities = new JpaEntities(sources, files.java(), jpaSnakeCase(files.properties()));
        JpaQueryReader jpaReader = new JpaQueryReader(sources, jpaEntities, warnings::add);
        report.accept("JPA のクエリを読み込み中");
        resolved.addAll(jpaReader.read(files.java(), files.xml(), files.properties()));
        // JDBC と Spring の JdbcTemplate に渡した SQL
        JdbcQueryReader jdbcReader = new JdbcQueryReader(sources, warnings::add);
        report.accept("JDBC の SQL を読み込み中");
        resolved.addAll(jdbcReader.read(files.java()));

        LibraryMappers.Result library = LibraryMappers.find(sources, files.java(), config.mybatisPlusNaming());
        // MyBatis-Plus の BaseMapper から受け継ぐメソッドの文（selectById など）。同じ id の文を書いた mapper は除く
        Set<String> written = new HashSet<>();
        resolved.forEach(r -> written.add(qualify(r.namespace(), r.id())));
        List<ResolvedStatement> mybatisPlus = new ArrayList<>(MybatisPlusMethods.statements(sources, library));
        mybatisPlus.removeIf(r -> written.contains(qualify(r.namespace(), r.id())));
        resolved.addAll(mybatisPlus);
        Map<String, Set<String>> made = new HashMap<>();
        mybatisPlus.forEach(r -> made.computeIfAbsent(r.namespace(), k -> new HashSet<>()).add(r.id()));
        LibraryReport.warn(library, made, warnings, notes);
        String configServer = config.mybatisPlusConfigServerWarning();
        if (configServer != null && library.unknownReason() == null && !mybatisPlus.isEmpty()) {
            warnings.add(configServer);
        }

        report.accept("呼び出し元を探し中");
        // mapper の無いエンティティの文は、エンティティの変数の呼び出しを mapper の呼び出しと読み違えないように、別に渡す
        Set<String> entityNamespaces = library.entities().stream().map(LibraryMappers.LibraryMapper::mapper)
                .collect(java.util.stream.Collectors.toSet());
        List<String[]> ids = resolved.stream().filter(r -> !jpaReader.outsideRepository(r) && !jdbcReader.made(r)
                        && !(entityNamespaces.contains(r.namespace()) && mybatisPlus.contains(r)))
                .map(r -> new String[] {r.namespace(), r.id()}).toList();
        CallerFinder finder = new CallerFinder(sources, ids);
        finder.addLibraryMappers(library.mappers().stream().map(LibraryMappers.LibraryMapper::mapper).toList());
        finder.addDirectEntities(library, entityNamespaces.stream().filter(made::containsKey)
                .collect(java.util.stream.Collectors.toMap(ns -> ns, made::get)));
        Map<String, List<Caller>> found = finder.find(files.java(), n -> report.accept(
                "呼び出し元を探し中: " + n + " / " + files.java().size()));
        // EntityManager の createQuery などと、JDBC の prepareStatement などを呼んだ場所も、その文の呼び出し元にする
        Map<String, List<Caller>> called = new HashMap<>(jpaReader.callers());
        jdbcReader.callers().forEach((key, list) -> called.computeIfAbsent(key, k -> new ArrayList<>()).addAll(list));
        called.forEach((key, list) -> {
            List<Caller> merged = found.computeIfAbsent(key, k -> new ArrayList<>());
            for (Caller c : list) {
                // 1 行に 2 つ以上のメソッドを書いた所は、メソッドごとに出す
                int same = IntStream.range(0, merged.size()).filter(i -> merged.get(i).file().equals(c.file())
                        && merged.get(i).line() == c.line() && merged.get(i).method().equals(c.method())).findFirst().orElse(-1);
                if (same < 0) {
                    merged.add(c);
                } else if (c.note().isEmpty() && !merged.get(same).note().isEmpty()) {
                    merged.set(same, c);
                }
            }
        });
        // JPA のリポジトリの部品の実装で処理するメソッドと、SQL を持たない flush は、SQL の見つからない呼び出しにしない
        finder.unresolvedCalls().keySet().removeIf(k -> jpaReader.implementedMethods().contains(k)
                || jpaReader.noSqlMethod(k));
        Map<String, Set<String>> serviceMappers = finder.serviceMappers();
        LibraryReport.warnServices(library, made, serviceMappers, warnings, notes);
        List<UnresolvedCall> unresolved = LibraryReport.unresolvedCalls(finder.unresolvedCalls(), library, warnings);
        LibraryReport.undeterminedIds(finder.undeterminedIdCalls(), warnings);
        LibraryReport.untypedCalls(finder.untypedCalls(), warnings);
        LibraryReport.failedCalls(finder.failedCalls(), warnings);
        // resultMap のネストした select で実行する文には、それを実行する文の呼び出し元を足す
        List<NestedSelects.Xml> xmls = mappers.stream()
                .map(m -> new NestedSelects.Xml(m.file(), m.relativePath(), m.namespace(), m.root(), m.lines())).toList();
        NestedSelects.Result nested = NestedSelects.addCallers(xmls, resolved, found, warnings);
        // リポジトリが受け継ぐメソッド（save など）と、BaseMapper から受け継ぐメソッドの文は、呼び出し元が見つかった
        // ものと、resultMap のネストした select で実行するものだけを残す
        Set<ResolvedStatement> generated = Collections.newSetFromMap(new IdentityHashMap<>());
        generated.addAll(mybatisPlus);
        resolved.removeIf(r -> (jpaReader.inherited(r) || generated.contains(r))
                && nested.callers().getOrDefault(qualify(r.namespace(), r.id()), List.of()).isEmpty()
                && !nested.runBy().containsKey(qualify(r.namespace(), r.id())));

        warnDuplicates(resolved, warnings);

        // SQL に残った ${...} の値を、呼び出し元からたどる
        if (traceVariables) {
            report.accept("${...} の値をたどり中");
        }
        VariableTracer tracer = new VariableTracer(sources);
        Map<ResolvedStatement, List<SqlVariable>> variables = new IdentityHashMap<>();
        for (ResolvedStatement r : resolved) {
            if (traceVariables && r.resolved().annotated().contains("${")) {
                variables.put(r, tracer.trace(r.namespace(), r.id(), r.resolved().annotated(),
                        nested.callers().getOrDefault(qualify(r.namespace(), r.id()), List.of()),
                        javaReader.providerMethod(r), r.relativePath(), r.startLine()));
            }
        }

        // MyBatis-Plus の文は、呼び出し元で組み立てている Wrapper の条件の列も読む
        Map<String, List<Caller>> generatedCallers = new LinkedHashMap<>();
        // mapper に書いた SQL に、引数の Wrapper の条件を ${ew.customSqlSegment} などで入れる文
        Map<String, List<String>> segmented = new LinkedHashMap<>();
        for (ResolvedStatement r : resolved) {
            String fullId = qualify(r.namespace(), r.id());
            boolean segment = !generated.contains(r) && WrapperColumns.hasSegment(r.resolved().variants());
            if (segment) {
                segmented.computeIfAbsent(fullId, k -> new ArrayList<>()).addAll(r.resolved().variants());
            }
            if (segment || generated.contains(r)) {
                generatedCallers.put(fullId, nested.callers().getOrDefault(fullId, List.of()));
            }
        }
        if (!generatedCallers.isEmpty()) {
            report.accept("MyBatis-Plus の Wrapper を読み込み中");
        }
        Map<String, WrapperColumns.Result> wrappers = new WrapperColumns(sources, library).read(generatedCallers, segmented, files.java());

        report.accept("SQL を構文解析中: " + resolved.size() + " 件");
        List<SqlStatement> statements = resolved.parallelStream()
                .map(r -> analyze(r, nested.callers().getOrDefault(qualify(r.namespace(), r.id()), List.of()),
                        nested.runBy().getOrDefault(qualify(r.namespace(), r.id()), List.of()),
                        variables.getOrDefault(r, List.of()),
                        wrappers.get(qualify(r.namespace(), r.id()))))
                .toList();

        Set<String> reported = new HashSet<>();
        unresolved.forEach(u -> reported.addAll(Leftovers.places(u.callers())));
        for (List<Caller> calls : List.of(finder.undeterminedIdCalls(), finder.untypedCalls(), finder.failedCalls())) {
            reported.addAll(Leftovers.places(calls));
        }
        report.accept("読めなかった SQL が無いか確かめ中");
        // 一覧に出す SQL のほか、分かれ道の側ごとの SQL と、引数と ${...} に呼び出し元が渡す値も、読めた SQL として照らし合わせる
        resolved.forEach(r -> r.resolved().variants().forEach(sources.ledger()::sql));
        variables.values().stream().flatMap(List::stream).flatMap(v -> v.sites().stream()).flatMap(s -> s.values().stream())
                .forEach(sources.ledger()::sql);
        Leftovers.report(sources, files.java(), statements, reported, jpaEntities.names(), warnings, notes);

        report.accept("読み込み完了");
        return new LoadResult(root, statements, mappers.size(), javaReader.mapperFileCount() + jpaReader.fileCount() + jdbcReader.fileCount(),
                new ArrayList<>(warnings), List.copyOf(notes), List.copyOf(files.java()), List.copyOf(xmlBeans), files.all(), unresolved,
                library.exampleClasses().size(), files.kotlin().size(),
                LibraryReport.libraryTypes(library, made, serviceMappers), traceVariables);
    }

    /**
     * JPA の名前を書いていないテーブルと列を、userName から user_name のように作るか。Spring Boot の設定ファイル
     * （application.properties か application.yml）があれば、Spring Boot の既定の命名規則に合わせて作る。
     * 設定で PhysicalNamingStrategyStandardImpl を使うときと、Spring Boot でないときは、書いたままの名前にする
     */
    private static boolean jpaSnakeCase(List<Path> properties) {
        boolean springBoot = false;
        for (Path p : properties) {
            String name = p.getFileName().toString();
            if (!name.startsWith("application")) {
                continue;
            }
            springBoot = true;
            try {
                if (Files.readString(p, StandardCharsets.ISO_8859_1).contains("PhysicalNamingStrategyStandardImpl")) {
                    return false;
                }
            } catch (IOException e) {
                // 読めない設定ファイルは、命名規則の設定が無いものとする
            }
        }
        return springBoot;
    }

    private static String qualify(String namespace, String id) {
        return namespace == null || namespace.isEmpty() ? id : namespace + "." + id;
    }

    private static SqlStatement analyze(ResolvedStatement r, List<Caller> callers, List<String> runBy,
                                        List<SqlVariable> variables, WrapperColumns.Result wrapper) {
        SqlResolver.Resolved sql = r.resolved();
        SqlAnalysis analysis;
        try {
            analysis = SqlAnalyzer.analyze(sql.variants(), sql.plain(), r.type());
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            // 1 つの文の解析に失敗しても、ほかの文は読み込めるようにする
            analysis = new SqlAnalysis(false, false, "解析中にエラーが起きました: " + e, 0, 0, Map.of(), Map.of());
        }
        // selectKey の SQL（シーケンスや採番のテーブル）も、検索とテーブルの一覧に含める
        String searchText = SqlText.collapse(sql.plain());
        List<String> notes = new ArrayList<>(r.notes());
        // <select>${sql}</select> のように SQL の全体を受け取る文は、呼び出し元が渡す SQL からテーブルと列を取り出す
        WholeSql whole = wholeSqlValues(sql.plain(), variables);
        List<String> passed = whole.values();
        if (!passed.isEmpty()) {
            boolean replaced = false;
            try {
                SqlAnalysis fromCallers = SqlAnalyzer.analyze(passed, String.join("\n", passed), r.type());
                if (!fromCallers.tables().isEmpty()) {
                    analysis = fromCallers;
                    replaced = true;
                }
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                // 呼び出し元の SQL を解析できなければ、元の結果のまま
            }
            searchText += "\n" + String.join("\n", passed);
            notes.add("SQL の全体を ${...} で受け取る文です。呼び出し元が渡す SQL（" + passed.size() + " 通り）を検索の対象にし"
                    + (replaced ? "、テーブルと列もその SQL から取り出しました" : "ました（その SQL からはテーブルを取り出せませんでした）")
                    + "。値の決まらない呼び出し元の SQL は含みません。");
            if (whole.total() > passed.size()) {
                notes.add("呼び出し元が渡す SQL が多いので、先頭の " + passed.size() + " 通りだけを検索の対象にし、テーブルと列を取り出しました（全 "
                        + whole.total() + " 通り）。残りの SQL の語とテーブルと列は、検索、CRUD 表、列の使われ方の表に入っていません。");
            }
        }
        // FROM ${table} や ORDER BY ${orderBy} に呼び出し元が渡す値を入れた SQL も解析し、そのテーブルと列を足す。
        // MyBatis が実行するときと同じく値を入れてから解析するので、ORDER BY c.name の別名 c もテーブルに決まる。
        // ${...} のままの名前も残し、値の決まらない呼び出し元の分はその名前で探す
        if (passed.isEmpty()) {
            ValueSqls valueSqls = valueSqls(sql.variants(), variables);
            if (!valueSqls.sqls().isEmpty()) {
                // 元の SQL も構文解析できない文は、その注意がすでに出るので、値を入れた SQL の注意を重ねない
                boolean originalParsed = analysis.parsed();
                int failed;
                try {
                    SqlAnalysis withValues = SqlAnalyzer.analyze(valueSqls.sqls(), String.join("\n", valueSqls.sqls()),
                            r.type());
                    analysis = merge(analysis, withValues);
                    failed = withValues.failed();
                } catch (RuntimeException | StackOverflowError | AssertionError e) {
                    failed = valueSqls.sqls().size();
                }
                if (failed > 0 && originalParsed) {
                    notes.add("${...} に呼び出し元が渡す値を入れた SQL（" + valueSqls.sqls().size() + " 通り）のうち " + failed
                            + " 通りは構文解析できませんでした。その値のテーブルと列は、テーブルと列の条件の検索、CRUD 表、"
                            + "列の使われ方の表に入っていないことがあります。");
                }
            }
            if (valueSqls.truncated()) {
                notes.add("${...} に呼び出し元が渡す値の組み合わせが多いので（" + MAX_VALUE_SQLS
                        + " 通りを超えます）、どの値も 1 回ずつ入れた SQL だけを解析しました。入れなかった組み合わせのテーブルと列は、テーブルと列の条件の検索、CRUD 表、"
                        + "列の使われ方の表に入っていないことがあります。");
            }
        }
        if (wrapper != null) {
            SqlAnalysis before = analysis;
            analysis = withWrapper(analysis, wrapper, r.type(), notes);
            if (analysis != before) {
                searchText += "\n" + String.join("\n", wrapper.sqls());
            }
        }
        for (String key : selectKeys(sql.annotated())) {
            searchText += "\n" + key;
            analysis = withSelectKey(analysis, key);
        }
        if (!analysis.routines().isEmpty()) {
            notes.add("ストアドプロシージャか関数（" + String.join("、", analysis.routines()) + "）を呼んでいます。"
                    + "その中で使うテーブルと列は分からないので、テーブルと列の条件の検索、CRUD 表、列の使われ方の表には入りません。");
        }
        return new SqlStatement(r.file(), r.relativePath(), r.namespace(), r.id(), r.type(), r.databaseId(),
                r.source(), r.startLine(), r.endLine(), sql.annotated(), sql.plain(),
                searchText, r.raw(), List.copyOf(notes), analysis, List.copyOf(callers),
                List.copyOf(runBy), List.copyOf(variables), wrapper == null ? List.of() : wrapper.uses());
    }

    /** 1 つの文で ${...} に呼び出し元が渡す値を入れて構文解析する SQL の数の上限 */
    static final int MAX_VALUE_SQLS = 64;

    /** ${...} に値を入れた SQL と、上限で打ち切ったか */
    record ValueSqls(List<String> sqls, boolean truncated) {
    }

    /**
     * 文の SQL（choose の分岐ごと）の ${...} に、呼び出し元が渡す値（ソースから値が決まるもの）を入れた SQL。
     * 値が 2 つ以上ある ${...} が並ぶときは、値のすべての組み合わせを作る（上限を超えるときは、どの値も 1 回は入るように作る）。値の決まらない ${...} はそのまま残す。
     * どの ${...} にも値を入れられなかった SQL は含めない
     */
    static ValueSqls valueSqls(List<String> variants, List<SqlVariable> variables) {
        Map<Pattern, List<String>> values = new LinkedHashMap<>();
        for (SqlVariable v : variables) {
            Set<String> set = new LinkedHashSet<>();
            for (SqlVariable.Site site : v.sites()) {
                // 引数の値は決まらなくても、if (sort == null) { sort = "id"; } のように入れ直す値は決まる
                for (String value : site.values()) {
                    if (!value.isBlank()) {
                        set.add(value);
                    }
                }
            }
            if (!set.isEmpty()) {
                values.put(Pattern.compile("\\$\\{\\s*" + Pattern.quote(v.name()) + "\\s*}"), List.copyOf(set));
            }
        }
        Set<String> out = new LinkedHashSet<>();
        boolean truncated = false;
        if (values.isEmpty()) {
            return new ValueSqls(List.of(), false);
        }
        for (String variant : variants) {
            List<Map.Entry<Pattern, List<String>>> used = new ArrayList<>();
            long combinations = 1;
            for (Map.Entry<Pattern, List<String>> e : values.entrySet()) {
                if (e.getKey().matcher(variant).find()) {
                    used.add(e);
                    combinations = Math.min(combinations * e.getValue().size(), MAX_VALUE_SQLS + 1L);
                }
            }
            if (used.isEmpty()) {
                continue;
            }
            // 組み合わせが上限以内ならすべて作る。多いときは、どの値もどれかの SQL に入るように、
            // ${...} ごとに値を 1 つずつ順に進めて作る（先頭の値の組み合わせだけで上限に達して、後ろの値が落ちないように）
            boolean all = combinations <= MAX_VALUE_SQLS;
            int count = all ? (int) combinations : used.stream().mapToInt(e -> e.getValue().size()).max().orElse(1);
            for (int i = 0; i < count; i++) {
                String sql = variant;
                int rest = i;
                for (Map.Entry<Pattern, List<String>> e : used) {
                    List<String> list = e.getValue();
                    int pick;
                    if (all) {
                        pick = rest % list.size();
                        rest /= list.size();
                    } else {
                        pick = i % list.size();
                    }
                    sql = e.getKey().matcher(sql).replaceAll(Matcher.quoteReplacement(list.get(pick)));
                }
                if (out.contains(sql)) {
                    continue;
                }
                if (out.size() >= MAX_VALUE_SQLS) {
                    truncated = true;
                    break;
                }
                out.add(sql);
            }
            if (!all) {
                truncated = true;
            }
        }
        return new ValueSqls(List.copyOf(out), truncated);
    }

    /** SQL の全体を受け取る ${...} に、呼び出し元が渡す SQL の上限 */
    static final int MAX_WHOLE_SQLS = 50;

    /**
     * SQL の全体を受け取る ${...} に、呼び出し元が渡す SQL。
     *
     * @param values 先頭の {@link #MAX_WHOLE_SQLS} 通り
     * @param total  打ち切る前の数
     */
    record WholeSql(List<String> values, int total) {
    }

    /** SQL の全体が 1 つの ${...} のとき、呼び出し元がそこに渡す SQL（ソースから値が決まるものだけ） */
    static WholeSql wholeSqlValues(String plain, List<SqlVariable> variables) {
        Matcher m = WHOLE_VARIABLE.matcher(plain.strip());
        if (!m.matches()) {
            return new WholeSql(List.of(), 0);
        }
        Set<String> values = new LinkedHashSet<>();
        for (SqlVariable v : variables) {
            if (!v.name().equals(m.group(1).strip())) {
                continue;
            }
            for (SqlVariable.Site site : v.sites()) {
                for (String value : site.values()) {
                    if (!value.isBlank()) {
                        values.add(value);
                    }
                }
            }
        }
        return new WholeSql(values.stream().limit(MAX_WHOLE_SQLS).toList(), values.size());
    }

    private static final Pattern WHOLE_VARIABLE = Pattern.compile("\\$\\{([^}]+)\\}");

    /** 条件付きの SQL に残した selectKey のコメント（mapper XML の selectKey と @SelectKey）の SQL */
    private static final Pattern SELECT_KEY = Pattern.compile("/\\*SELECTKEY[^:]*: (.*?)\\*/");

    static List<String> selectKeys(String annotated) {
        List<String> list = new ArrayList<>();
        Matcher m = SELECT_KEY.matcher(annotated);
        while (m.find()) {
            String sql = m.group(1).replace("* /", "*/").trim();
            if (!sql.isEmpty()) {
                list.add(sql);
            }
        }
        return list;
    }

    /** 呼び出し元の Wrapper の条件を付けた SQL のテーブルと列を、文の解析の結果に足す。読んだものと読めなかったものを notes に書く */
    private static SqlAnalysis withWrapper(SqlAnalysis analysis, WrapperColumns.Result wrapper, String type,
                                           List<String> notes) {
        SqlAnalysis out = analysis;
        int failed = 0;
        for (String sql : wrapper.sqls()) {
            try {
                SqlAnalysis one = SqlAnalyzer.analyze(List.of(sql), sql, type);
                failed += one.failed();
                out = merge(out, one);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                failed++;
            }
        }
        long read = wrapper.uses().stream().filter(u -> !u.sqls().isEmpty()).count();
        if (read > 0) {
            notes.add("呼び出し元の Wrapper から読んだ条件の列を、検索、CRUD 表、列の使われ方の表に入れました（呼び出し " + read
                    + " か所）。");
        }
        if (failed > 0) {
            notes.add("呼び出し元の Wrapper の条件を付けた SQL のうち " + failed + " 通りは構文解析できませんでした。"
                    + "そのテーブルと列は入っていないことがあります。");
        }
        List<Caller> unread = wrapper.uses().stream().filter(WrapperUse::unread).map(WrapperUse::caller).toList();
        int at = notes.indexOf(MybatisPlusMethods.WRAPPER_NOTE);
        if (at >= 0) {
            notes.remove(at);
        }
        if (!unread.isEmpty()) {
            notes.add(SqlStatement.UNREAD_WRAPPER_NOTE + unread.size() + " か所あります（" + String.join("、",
                    unread.stream().limit(MAX_WRAPPER_NOTES).map(c -> c.relativePath() + ":" + c.line()).toList())
                    + (unread.size() > MAX_WRAPPER_NOTES ? " など" : "") + "）。読み切れなかった列は入っていません。");
        }
        return out;
    }

    /** 注意に書く、Wrapper を読み切れない呼び出し元の数 */
    private static final int MAX_WRAPPER_NOTES = 5;

    /** selectKey の SQL が読むテーブルと列を、文の解析の結果に足す */
    private static SqlAnalysis withSelectKey(SqlAnalysis analysis, String key) {
        SqlAnalysis k;
        try {
            k = SqlAnalyzer.analyze(List.of(key), key, "SELECT");
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            return analysis;
        }
        return merge(analysis, k);
    }

    /** 文の解析の結果に、ほかの SQL（selectKey、${...} に値を入れた SQL）を解析したテーブルと列を足す */
    private static SqlAnalysis merge(SqlAnalysis analysis, SqlAnalysis k) {
        if (k.tables().isEmpty() && k.columns().isEmpty() && k.routines().isEmpty()) {
            return analysis;
        }
        Map<String, Set<SqlAnalysis.Op>> tables = new LinkedHashMap<>();
        analysis.tables().forEach((t, ops) -> tables.computeIfAbsent(t, x -> java.util.EnumSet.noneOf(SqlAnalysis.Op.class))
                .addAll(ops));
        k.tables().forEach((t, ops) -> tables.computeIfAbsent(t, x -> java.util.EnumSet.noneOf(SqlAnalysis.Op.class))
                .addAll(ops));
        Map<String, Set<SqlAnalysis.Clause>> columns = new LinkedHashMap<>();
        analysis.columns().forEach((c, cl) -> columns.computeIfAbsent(c, x -> java.util.EnumSet.noneOf(SqlAnalysis.Clause.class))
                .addAll(cl));
        k.columns().forEach((c, cl) -> columns.computeIfAbsent(c, x -> java.util.EnumSet.noneOf(SqlAnalysis.Clause.class))
                .addAll(cl));
        Set<String> routines = new LinkedHashSet<>(analysis.routines());
        routines.addAll(k.routines());
        // どちらかの SQL で確定した操作は、確定とする
        Map<String, Set<SqlAnalysis.Op>> certain = new LinkedHashMap<>();
        analysis.certainTables().forEach((t, ops) -> certain.computeIfAbsent(t, x -> java.util.EnumSet.noneOf(SqlAnalysis.Op.class))
                .addAll(ops));
        k.certainTables().forEach((t, ops) -> certain.computeIfAbsent(t, x -> java.util.EnumSet.noneOf(SqlAnalysis.Op.class))
                .addAll(ops));
        return new SqlAnalysis(analysis.parsed(), analysis.heuristic(), analysis.error(), analysis.variants(),
                analysis.failed(), tables, columns, List.copyOf(routines), SqlAnalysis.tentativeOf(tables, certain));
    }

    /** mapper XML なら読み込んで返す。mybatis-config.xml なら properties を読んで null を返す。 */
    private static Mapper readXml(Path root, Path file, ConfigProperties config, List<String> warnings,
                                  List<XmlBean> xmlBeans) {
        String relative = root.relativize(file).toString();
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            warnings.add(relative + ": 読み込めません: " + e.getMessage());
            return null;
        }
        String text = decode(bytes);
        // コメントに書いた <mapper ...> で、Spring の XML を mapper と読み違えないように、コメントを除いて見分ける
        String markup = XML_COMMENT.matcher(text).replaceAll("");
        boolean isMapper = MAPPER_ROOT.matcher(markup).find();
        boolean isConfig = CONFIG_ROOT.matcher(markup).find();
        if (!isMapper && !isConfig) {
            if (SQL_MAP_ROOT.matcher(markup).find()) {
                warnings.add(relative + ": iBATIS 2 の SQL マップ（sqlMap）なので読みません。読むのは MyBatis 3 の mapper XML です");
            } else if (file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith("mapper.xml")
                    && !SpringXmlBeans.BEANS_ROOT.matcher(markup).find()) {
                // 名前が mapper の XML なのに mapper の要素が無いファイル（空のファイルや、壊れて読めないファイル）は、
                // 黙って飛ばすと、そこにあるはずの文が無いことに気づけない
                warnings.add(relative + ": 名前は mapper XML ですが、" + (markup.isBlank() ? "中身が空なので"
                        : "<mapper> の要素が見つからないので") + "読んでいません");
            }
            if (SpringXmlBeans.BEANS_ROOT.matcher(markup).find()) {
                if (!SpringXmlBeans.parses(bytes)) {
                    warnings.add(relative + ": Spring の XML（beans）として解析できないので、この中の bean と mapper の"
                            + "設定を読んでいません");
                }
                xmlBeans.addAll(SpringXmlBeans.read(bytes));
                config.readSpringXml(bytes, relative);
            }
            return null;
        }
        if (wrongEncoding(bytes, text)) {
            warnings.add(relative + ": XML の宣言の文字コード（書いていなければ UTF-8）と中身の文字コードが違うので、中身に合わせて"
                    + "読みました。MyBatis は宣言の文字コードで読むので、エラーになるか、文字化けします");
        }
        XNode node;
        try {
            node = XmlLoader.parseText(text, file.toUri().toString());
        } catch (SAXParseException e) {
            // mybatis-config.xml が読めないと、properties の値で置き換える ${...} が残るので、mapper と同じく警告に出す
            warnings.add(relative + ":" + e.getLineNumber() + ": XML として解析できません: " + e.getMessage()
                    + (isMapper ? "" : "（mybatis-config.xml の設定を読んでいません）"));
            return null;
        } catch (Exception e) {
            warnings.add(relative + ": XML として解析できません: " + e.getMessage()
                    + (isMapper ? "" : "（mybatis-config.xml の設定を読んでいません）"));
            return null;
        }
        if (node == null) {
            return null;
        }
        if ("configuration".equals(node.name())) {
            config.readConfiguration(node, relative);
            return null;
        }
        if (!"mapper".equals(node.name())) {
            return null;
        }
        if (!MAPPER_DOCTYPE.matcher(text).find()) {
            warnings.add(relative + ": DOCTYPE がありません。MyBatis は mapper XML を DTD で検証するので、"
                    + "DOCTYPE の無いファイルは読み込みでエラーになります");
        }
        List<String> entities = usedEntities(text, false);
        if (!entities.isEmpty()) {
            warnings.add(relative + ": DOCTYPE で定義したエンティティ（" + String.join("、", entities.stream()
                    .map(n -> "&" + n + ";").toList()) + "）を使っています。ここでは定義した文字に置き換えて表示しますが、"
                    + "MyBatis 3.5.17 以降はこのエンティティを置き換えずに取り除くので、実行する SQL ではこの部分が空になります");
        }
        List<String> external = usedEntities(text, true);
        if (!external.isEmpty()) {
            warnings.add(relative + ": DOCTYPE でほかのファイルを指したエンティティ（" + String.join("、", external.stream()
                    .map(n -> "&" + n + ";").toList()) + "）を使っています。このアプリはほかのファイルを読まないので、"
                    + "この部分を空にして表示しています");
        }
        String namespace = node.attr("namespace") == null ? "" : node.attr("namespace").trim();
        if (namespace.isEmpty()) {
            warnings.add(relative + ": mapper の namespace がありません。MyBatis では読み込みでエラーになります");
        }
        return new Mapper(file, relative, namespace, node, text.split("\\r\\n|\\n|\\r", -1));
    }

    /**
     * DOCTYPE の中で定義した一般のエンティティ（&lt;!ENTITY cols "id, name"&gt;）。2 つめのグループはほかのファイルを
     * 指すとき（SYSTEM か PUBLIC）にだけ入る
     */
    private static final Pattern ENTITY_DECLARATION = Pattern.compile("<!ENTITY\\s+([^\\s%][^\\s]*)\\s+(SYSTEM|PUBLIC)?");
    /** エンティティを置き換えない所（コメントと CDATA） */
    private static final Pattern NOT_EXPANDED = Pattern.compile("<!--.*?-->|<!\\[CDATA\\[.*?]]>", Pattern.DOTALL);

    /**
     * mapper XML の中で、DOCTYPE で定義して使っているエンティティの名前。external が true ならほかのファイルを指す
     * エンティティ、false なら値を書いたエンティティ。コメントと CDATA の中の &amp;名前; は使ったことにしない
     */
    static List<String> usedEntities(String text, boolean external) {
        int start = text.indexOf("<!DOCTYPE");
        int open = start < 0 ? -1 : text.indexOf('[', start);
        int tag = start < 0 ? -1 : text.indexOf('>', start);
        if (open < 0 || tag >= 0 && tag < open) {
            return List.of();
        }
        // 内部サブセットの終わり。値の中の「]>」で終わりにしないように、引用符とコメントの中を飛ばす
        int end = -1;
        char quote = 0;
        for (int i = open + 1; i < text.length() - 1; i++) {
            char ch = text.charAt(i);
            if (quote == 0 && text.startsWith("<!--", i)) {
                int close = text.indexOf("-->", i + 4);
                if (close < 0) {
                    break;
                }
                i = close + 2;
            } else if (quote != 0) {
                quote = ch == quote ? 0 : quote;
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (ch == ']' && text.charAt(i + 1) == '>') {
                end = i;
                break;
            }
        }
        if (end < 0) {
            return List.of();
        }
        List<String> used = new ArrayList<>();
        Matcher m = ENTITY_DECLARATION.matcher(text.substring(open, end));
        String body = NOT_EXPANDED.matcher(text.substring(end)).replaceAll(" ");
        while (m.find()) {
            if ((m.group(2) != null) == external && body.contains("&" + m.group(1) + ";") && !used.contains(m.group(1))) {
                used.add(m.group(1));
            }
        }
        return used;
    }

    private static Map<String, List<SqlResolver.Fragment>> collectFragments(List<Mapper> mappers,
                                                                            List<String> warnings) {
        Map<String, List<SqlResolver.Fragment>> fragments = new HashMap<>();
        for (Mapper mapper : mappers) {
            for (XNode sql : mapper.root().childElements("sql")) {
                String id = sql.attr("id");
                if (id == null) {
                    continue;
                }
                String key = mapper.namespace().isEmpty() ? id : mapper.namespace() + "." + id;
                String databaseId = attr(sql, "databaseId");
                String location = mapper.relativePath() + ":" + sql.startLine();
                List<SqlResolver.Fragment> list = fragments.computeIfAbsent(key, k -> new ArrayList<>());
                SqlResolver.Fragment same = list.stream()
                        .filter(f -> f.databaseId().equals(databaseId)).findFirst().orElse(null);
                if (same != null) {
                    warnings.add(location + ": sql の id が重複しています（" + same.location() + " を使います）: " + key
                            + (databaseId.isEmpty() ? "" : " databaseId=" + databaseId));
                    continue;
                }
                list.add(new SqlResolver.Fragment(mapper.namespace(), sql, databaseId, location));
            }
        }
        return fragments;
    }

    private static void resolveMapper(Mapper mapper, SqlResolver resolver, List<ResolvedStatement> out,
                                      List<String> warnings) {
        for (XNode child : mapper.root().children()) {
            if (child.isText() || !STATEMENT_TAGS.contains(child.name())) {
                continue;
            }
            String id = attr(child, "id");
            String databaseId = attr(child, "databaseId");
            int startLine = XmlSource.startLine(mapper.lines(), child);
            String location = mapper.relativePath() + ":" + startLine;
            List<String> notes = new ArrayList<>();
            String lang = attr(child, "lang");
            if (!lang.isEmpty() && !lang.equalsIgnoreCase("xml")
                    && !lang.equals("org.apache.ibatis.scripting.xmltags.XMLLanguageDriver")) {
                notes.add("lang=\"" + lang + "\" が指定されています。MyBatis の XML の動的 SQL として展開しました。");
            }
            if ("CALLABLE".equalsIgnoreCase(attr(child, "statementType"))) {
                notes.add("ストアドプロシージャの呼び出し（statementType=\"CALLABLE\"）です。");
            }
            SqlResolver.Resolved resolved;
            try {
                resolved = resolver.resolve(mapper.namespace(), child, location, databaseId);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                // 1 つの文で失敗しても、ほかの文は読み込む
                warnings.add(location + ": " + id + " の SQL を展開できません: " + e);
                continue;
            }
            out.add(new ResolvedStatement(mapper.file(), mapper.relativePath(), mapper.namespace(), id,
                    child.name().toUpperCase(Locale.ROOT), databaseId, SqlStatement.Source.XML,
                    startLine, child.endLine(), resolved,
                    XmlSource.source(mapper.lines(), child), notes));
        }
    }

    /** MyBatis は同じ id と databaseId の文が 2 つあると起動できないので、警告にする。 */
    private static void warnDuplicates(List<ResolvedStatement> statements, List<String> warnings) {
        Map<String, ResolvedStatement> seen = new LinkedHashMap<>();
        for (ResolvedStatement s : statements) {
            ResolvedStatement first = seen.putIfAbsent(s.key(), s);
            if (first != null) {
                warnings.add(s.relativePath() + ":" + s.startLine() + ": 文の id が重複しています（"
                        + first.relativePath() + ":" + first.startLine() + " にもあります）: "
                        + (s.namespace().isEmpty() ? s.id() : s.namespace() + "." + s.id())
                        + (s.databaseId().isEmpty() ? "" : " databaseId=" + s.databaseId()));
            }
        }
    }

    /** 読み込むフォルダからの相対パス relative の、自分より上に src のフォルダがあるか */
    static boolean insideSource(Path relative) {
        for (int i = 0; i < relative.getNameCount() - 1; i++) {
            if (relative.getName(i).toString().equals("src")) {
                return true;
            }
        }
        return false;
    }

    /** リンクをたどった実際のパス。読めなければ、絶対パスにしただけのもの */
    private static Path realPath(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    private static Files3 findFiles(Path root) throws IOException {
        List<Path> xml = new ArrayList<>();
        List<Path> java = new ArrayList<>();
        List<Path> properties = new ArrayList<>();
        List<Path> kotlin = new ArrayList<>();
        List<Path> otherJvm = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        // シンボリックリンクのフォルダとファイルもたどる。リンクが輪になっていれば visitFileFailed で警告に出す。
        // リンクの先がフォルダの中のほかの場所と同じなら、同じファイルを 2 回読まないように、あとから見つけたほうを読まない
        Map<Path, Path> realDirs = new HashMap<>();
        Set<Path> seenDirs = new HashSet<>();
        Set<Object> seenFiles = new HashSet<>();
        Map<String, List<Path>> bySizeAndTime = new HashMap<>();
        Files.walkFileTree(root, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Integer.MAX_VALUE,
                new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                Path name = dir.getFileName();
                if (!dir.equals(root) && name != null && (SKIP_DIRS.contains(name.toString())
                        || OUTPUT_DIRS.contains(name.toString()) && !insideSource(root.relativize(dir)))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Path real = realPath(dir);
                if (!seenDirs.add(real)) {
                    failed.add(root.relativize(dir) + ": ほかの場所と同じフォルダ（シンボリックリンクの先）なので、2 回目は"
                            + "読んでいません");
                    return FileVisitResult.SKIP_SUBTREE;
                }
                realDirs.put(dir, real);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!attrs.isRegularFile()) {
                    return FileVisitResult.CONTINUE;
                }
                String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                boolean read = name.endsWith(".xml") || name.endsWith(".java") || name.endsWith(".kt")
                        || name.endsWith(".groovy") || name.endsWith(".scala")
                        || name.endsWith(".properties")
                        || (name.startsWith("application") || name.startsWith("bootstrap"))
                                && (name.endsWith(".yml") || name.endsWith(".yaml"));
                if (!read) {
                    // 読まないファイルは、同じファイルが 2 か所にあっても警告に出さない
                    return FileVisitResult.CONTINUE;
                }
                Path parent = realDirs.get(file.getParent());
                Path real = Files.isSymbolicLink(file) || parent == null ? realPath(file)
                        : parent.resolve(file.getFileName());
                // ハードリンクは実際のパスが違うので、OS が返すファイルの識別子（Unix の i ノード）でも比べる。
                // 識別子を返さない OS（Windows）では、大きさと更新日時が同じファイルだけを isSameFile で比べる
                Object key = attrs.fileKey() != null ? attrs.fileKey() : real;
                boolean same = !seenFiles.add(key);
                if (!same && attrs.fileKey() == null) {
                    List<Path> candidates = bySizeAndTime.computeIfAbsent(
                            attrs.size() + "/" + attrs.lastModifiedTime().toMillis(), k -> new ArrayList<>());
                    for (Path other : candidates) {
                        try {
                            if (Files.isSameFile(other, file)) {
                                same = true;
                                break;
                            }
                        } catch (IOException e) {
                            // 比べられなければ、別のファイルとして読む
                        }
                    }
                    if (!same) {
                        candidates.add(file);
                    }
                }
                if (same) {
                    failed.add(root.relativize(file) + ": ほかの場所と同じファイル（シンボリックリンクかハードリンクの先）なので、"
                            + "2 回目は読んでいません");
                    return FileVisitResult.CONTINUE;
                }
                if (name.endsWith(".xml")) {
                    xml.add(file);
                } else if (name.endsWith(".java")) {
                    java.add(file);
                } else if (name.endsWith(".kt")) {
                    kotlin.add(file);
                } else if (name.endsWith(".groovy") || name.endsWith(".scala")) {
                    otherJvm.add(file);
                } else if (name.endsWith(".properties")
                        || (name.startsWith("application") || name.startsWith("bootstrap"))
                                && (name.endsWith(".yml") || name.endsWith(".yaml"))) {
                    properties.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                failed.add(root.relativize(file) + ": 読み込めないので、中のファイルを読んでいません: " + exc.getMessage());
                return FileVisitResult.CONTINUE;
            }
        });
        Comparator<Path> byName = Comparator.comparing(Path::toString);
        xml.sort(byName);
        java.sort(byName);
        properties.sort(byName);
        kotlin.sort(byName);
        otherJvm.sort(byName);
        return new Files3(xml, java, properties, failed, kotlin, otherJvm);
    }

    private static final Set<String> SHIFT_JIS_NAMES = Set.of("Shift_JIS", "windows-31j");

    /**
     * XML 宣言の encoding に従って文字列にする。指定が無いか不明なら UTF-8 とみなす。UTF-16 は、BOM か、先頭の
     * 「&lt;」の並び（00 3C か 3C 00）で見分ける（XML の仕様の付録 F と同じ）
     */
    public static String decode(byte[] bytes) {
        if (bytes.length >= 2) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            if (b0 == 0xFE && b1 == 0xFF) {
                return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
            }
            if (b0 == 0xFF && b1 == 0xFE) {
                return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
            }
            if (b0 == 0x00 && b1 == 0x3C) {
                return new String(bytes, StandardCharsets.UTF_16BE);
            }
            if (b0 == 0x3C && b1 == 0x00) {
                return new String(bytes, StandardCharsets.UTF_16LE);
            }
        }
        int offset = 0;
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        String head = new String(bytes, offset, Math.min(200, bytes.length - offset), StandardCharsets.ISO_8859_1);
        Charset charset = StandardCharsets.UTF_8;
        Matcher m = XML_ENCODING.matcher(head);
        if (m.find()) {
            try {
                charset = Charset.forName(m.group(1));
                // Shift_JIS と宣言したファイルも、Windows で書いた機種依存文字（①、㈱、髙 など）を読めるように Windows-31J で読む
                if (SHIFT_JIS_NAMES.contains(charset.name())) {
                    charset = Charset.forName("windows-31j");
                }
            } catch (Exception ignored) {
                // 知らない文字コードは UTF-8 として読む
            }
        }
        // Shift_JIS などと宣言して UTF-8 で保存したファイル
        if (!charset.equals(StandardCharsets.UTF_8) && JavaSources.japaneseUtf8(bytes)) {
            return new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8);
        }
        // UTF-8 と宣言した（宣言の無いものも含む）のに UTF-8 として読めないファイルは、Java のソースと同じ決まりで読む
        return charset.equals(StandardCharsets.UTF_8) && JavaSources.brokenUtf8(bytes) ? JavaSources.decode(bytes)
                : new String(bytes, offset, bytes.length - offset, charset);
    }

    /** XML の宣言の文字コード（書いていなければ UTF-8）と、中身の文字コードが違うか */
    private static boolean wrongEncoding(byte[] bytes, String text) {
        Matcher m = XML_ENCODING.matcher(text.substring(0, Math.min(200, text.length())));
        boolean utf8 = !m.find() || m.group(1).equalsIgnoreCase("UTF-8");
        if (!utf8 && !m.group(1).toUpperCase(Locale.ROOT).startsWith("UTF-16")) {
            return JavaSources.japaneseUtf8(bytes);
        }
        return utf8 && !text.isEmpty() && !(bytes.length >= 2 && (bytes[0] == 0 || bytes[1] == 0 || (bytes[0] & 0xFF) >= 0xFE))
                && JavaSources.brokenUtf8(bytes);
    }

    private static String attr(XNode node, String key) {
        String v = node.attr(key);
        return v == null ? "" : v.trim();
    }
}
