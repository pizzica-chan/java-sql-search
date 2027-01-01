package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import javasqlsearch.javasrc.MybatisPlusTables.TableNaming;

/**
 * SQL を書かなくても、ライブラリ（{@link Library}）が起動時に文を作る mapper と、MyBatis Generator の Example のクラスを探す。
 * これらの文の SQL はソースに無いので、一覧と CRUD 表に出ない。読み込みの警告と、SQL の見つからない呼び出しの検出に使う
 */
public final class LibraryMappers {

    /**
     * @param mapper   ライブラリの型を継承した mapper インターフェースの、MyBatis の namespace（パッケージ付きの名前。
     *                 入れ子の型は Outer$InnerMapper の形）。サービスはクラスのパッケージ付きの名前
     * @param base     継承したライブラリの型（パッケージ付きの名前）
     * @param library  ライブラリ
     * @param relativePath mapper のファイルのパス
     * @param table   ライブラリが作る文が使うテーブルを、エンティティから推定した名前（小文字）。推定できなければ null
     * @param declaredMethods mapper に書いたメソッドの名前。ライブラリが作る文のメソッドではない
     * @param entity  MyBatis-Plus の mapper の、エンティティのテーブルと列。ライブラリが作る文の SQL を推定するのに使う。
     *                推定できなければ null
     * @param entityType エンティティの完全な名前。ソースに無ければ null
     */
    public record LibraryMapper(String mapper, String base, Library library, String relativePath, String table,
                                Set<String> declaredMethods, MybatisPlusTables.Entity entity, String entityType) {
    }

    /**
     * @param services       ライブラリのサービスの型（MyBatis-Plus の IService、ServiceImpl）を継承したクラスとインターフェース。
     *                       mapper には LibraryMapper の mapper と同じく、クラスの名前を入れる
     * @param exampleClasses MyBatis Generator の Example のクラスのファイル（読み込んだフォルダからのパス）
     * @param wrapperTables  Wrapper の inSql や apply などに書いた SQL の、from と join の後ろのテーブル（小文字）。
     *                       MyBatis-Plus の文はエンティティのテーブルのほかに、これらのテーブルも使うことがある。
     *                       変数に入れた SQL や、テーブル名を足して組み立てた SQL があって、テーブルが分からなければ null
     * @param unknownReason  MyBatis-Plus の文のテーブルを推定できない理由（見つけた場所を付ける）。推定できるときは null
     * @param dynamicTables  実行するときにテーブル名を変えるプラグイン（DynamicTableNameInnerInterceptor など）を使っている
     *                       ことと、見つけた場所。テーブルはエンティティから推定するが、実際のテーブルはそれと違うことがある。
     *                       使っていなければ null
     * @param sqlRewriters   実行するときに文の WHERE などに条件を足すプラグイン（TenantLineInnerInterceptor など）を使う
     *                       ファイルと型の名前（「path（TenantLineInnerInterceptor）」）。テストのファイルを後ろにする
     * @param entities       mapper の無い MyBatis-Plus のエンティティ。Db と ActiveRecord から実行する文を作るのに使う。mapper と
     *                       entityType には、エンティティの名前を入れる
     * @param directEntities Db、SimpleQuery、ActiveRecord（{@link DirectEntities}）を使うファイルがあるか
     */
    public record Result(List<LibraryMapper> mappers, List<LibraryMapper> services, List<String> exampleClasses,
                         List<String> wrapperTables, String unknownReason, String dynamicTables,
                         List<String> sqlRewriters, List<LibraryMapper> entities, boolean directEntities) {
    }

    private LibraryMappers() {
    }

    public static Result find(JavaSources sources, List<Path> javaFiles) {
        return find(sources, javaFiles, TableNaming.DEFAULT);
    }

    /**
     * 見つけた型。エンティティはテーブル名の作り方の設定をすべてのファイルから探してから、テーブル名にする
     *
     * @param name        パッケージ付きの名前（入れ子の型は Outer.Inner の形）。継承した型を探すのに使う
     * @param namespace   MyBatis の namespace（入れ子の型は Outer$Inner の形）
     * @param entityParam エンティティが型変数のとき（{@code BaseMapperPlus<T> extends BaseMapper<T>} のような自前の共通の型）、
     *                    その型変数の番号。エンティティの型を書いたときは -1
     */
    private record Found(String name, String namespace, String base, Library library, String relativePath,
                         boolean mapper, String entity, String entityPackage, Set<String> declaredMethods,
                         int entityParam) {
    }

    private static final String BASE_MAPPER = "com.baomidou.mybatisplus.core.mapper.BaseMapper";

    /** SQL を書く MyBatis の注釈。これを付けたメソッドは、ライブラリが作る文ではない */
    private static final Set<String> SQL_ANNOTATIONS = Set.of("Select", "Insert", "Update", "Delete",
            "SelectProvider", "InsertProvider", "UpdateProvider", "DeleteProvider");

    /** @param naming application.yml などから読んだ、MyBatis-Plus のテーブル名の作り方の設定 */
    public static Result find(JavaSources sources, List<Path> javaFiles, TableNaming naming) {
        List<Found> found = new ArrayList<>();
        List<String> examples = new ArrayList<>();
        Set<String> wrapperTables = new TreeSet<>();
        String wrapperUnknown = null;
        String namingInCode = null;
        String dynamicTables = null;
        List<String> rewriters = new ArrayList<>();
        Map<String, JavaSources.TypeLocation> entityTypes = new java.util.LinkedHashMap<>();
        boolean direct = false;
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            // MyBatis Generator は Example のクラスの中に GeneratedCriteria を作る
            if (text.contains("class GeneratedCriteria")) {
                examples.add(sources.relative(file));
            }
            // Wrapper を継承した自前のクラス（MyQuery extends QueryWrapper）だけを使うファイルは、ライブラリの名前を書かない。
            // そのファイルでは受け手の宣言で Wrapper と分かる呼び出しだけを見る
            boolean mentioned = Library.mentionedIn(text);
            if (!mentioned && !WrapperSql.mayAddSql(text)) {
                continue;
            }
            if (mentioned && namingInCode == null && MybatisPlusTables.setsNamingInCode(text)) {
                namingInCode = "Java のコードでテーブル名の作り方を設定しています: " + sources.relative(file);
            }
            String rewriter = mentioned ? MybatisPlusTables.sqlRewriter(text) : null;
            if (rewriter != null) {
                rewriters.add(sources.relative(file) + "（" + rewriter + "）");
            }
            if (mentioned && dynamicTables == null && MybatisPlusTables.dynamicTableNames(text)) {
                dynamicTables = "動的なテーブル名（DynamicTableNameInnerInterceptor など）を使っています: "
                        + sources.relative(file);
            }
            Optional<CompilationUnit> unit;
            try {
                unit = sources.parseOnce(file);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                continue;
            }
            if (unit.isEmpty()) {
                continue;
            }
            // MyBatis-Flex など、ほかのライブラリだけを書いたファイルも、Wrapper は宣言で決める
            boolean declaredOnly = !WrapperSql.mentionsMybatisPlus(text);
            Integer line = WrapperSql.collect(unit.get(), wrapperTables, sources, declaredOnly);
            if (line != null && wrapperUnknown == null) {
                wrapperUnknown = "Wrapper に渡した SQL のテーブルが分かりません: " + sources.relative(file) + ":" + line;
            }
            if (mentioned) {
                direct |= text.contains("mybatisplus.extension.activerecord") || DIRECT_CLASSES.matcher(text).find();
                findEntities(file, unit.get(), entityTypes);
                findTypes(unit.get(), sources.relative(file), found);
            }
        }
        found = withSubtypes(sources, javaFiles, found);
        TableNaming effective = naming.unknown() || namingInCode == null ? naming : naming.asUnknown(namingInCode);
        List<LibraryMapper> mappers = new ArrayList<>();
        List<LibraryMapper> services = new ArrayList<>();
        for (Found f : found) {
            String table = f.library().infersTables()
                    ? MybatisPlusTables.table(sources, f.entity(), f.entityPackage(), effective) : null;
            // BaseMapper を継承した mapper だけ、受け継ぐ文の SQL を推定する（mybatis-plus-join などは作る文が違う）
            MybatisPlusTables.Entity entity = f.mapper() && table != null && f.library() == Library.MYBATIS_PLUS
                    ? MybatisPlusTables.entity(sources, f.entity(), f.entityPackage(), effective) : null;
            (f.mapper() ? mappers : services).add(new LibraryMapper(f.mapper() ? f.namespace() : f.name(), f.base(),
                    f.library(), f.relativePath(), table, f.declaredMethods(), entity,
                    entityType(sources, f.entity(), f.entityPackage())));
        }
        List<LibraryMapper> entities = new ArrayList<>();
        if (direct) {
            Set<String> mapped = mappers.stream().map(LibraryMapper::entityType).collect(java.util.stream.Collectors.toSet());
            entityTypes.forEach((name, loc) -> {
                if (!mapped.contains(name)) {
                    String pkg = loc.unit().getPackageDeclaration().map(d -> d.getNameAsString()).orElse("");
                    MybatisPlusTables.Entity entity = MybatisPlusTables.entity(sources, loc.type().getNameAsString(), pkg,
                            effective);
                    entities.add(new LibraryMapper(JavaMapperReader.namespace(loc.unit(), loc.type()), BASE_MAPPER,
                            Library.MYBATIS_PLUS, sources.relative(loc.file()), entity == null ? null : entity.table(), Set.of(),
                            entity, name));
                }
            });
        }
        return new Result(List.copyOf(mappers), List.copyOf(services), List.copyOf(examples),
                wrapperUnknown != null ? null : List.copyOf(wrapperTables),
                effective.unknown() ? effective.unknownReason() : wrapperUnknown, dynamicTables,
                rewriters.stream().sorted(java.util.Comparator.comparing(LibraryMappers::isTestFile)).toList(),
                List.copyOf(entities), direct);
    }

    /** エンティティの mapper の文を、mapper の変数を使わずに実行する MyBatis-Plus のクラスを使う所 */
    private static final java.util.regex.Pattern DIRECT_CLASSES = java.util.regex.Pattern.compile(
            "mybatisplus\\.extension\\.toolkit\\.(?:\\*|Db\\b|SimpleQuery\\b)");

    /** ソースに書いた型 name の完全な名前。ソースに無ければ null */
    private static String entityType(JavaSources sources, String name, String pkg) {
        try {
            return name == null ? null : sources.findType(name, pkg).flatMap(loc -> loc.type().getFullyQualifiedName())
                    .map(Object::toString).orElse(null);
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            return null;
        }
    }

    /** ファイルの中の、@TableName を付けたか Model を継承したエンティティのクラスを out に足す */
    private static void findEntities(Path file, CompilationUnit unit, Map<String, JavaSources.TypeLocation> out) {
        for (ClassOrInterfaceDeclaration type : unit.findAll(ClassOrInterfaceDeclaration.class)) {
            boolean named = type.getAnnotations().stream().anyMatch(a -> a.getName().getIdentifier().equals("TableName"));
            boolean model = type.getExtendedTypes().stream()
                    .anyMatch(t -> isModel(unit, t));
            // BaseEntity<T> extends Model<T> のような共通の親クラスはエンティティではない
            if (!type.isInterface() && (named || model && !type.isAbstract() && type.getTypeParameters().isEmpty())) {
                type.getFullyQualifiedName().ifPresent(n -> out.putIfAbsent(n,
                        new JavaSources.TypeLocation(file, unit, type)));
            }
        }
    }

    private static boolean isModel(CompilationUnit unit, ClassOrInterfaceType t) {
        String name = t.getNameWithScope();
        return name.equals(DirectEntities.MODEL_CLASS) || name.equals("Model")
                && Imports.of(unit).resolve(name, DirectEntities.MODEL_CLASS::equals) != null;
    }

    /** 型が、MyBatis-Plus の Model（ActiveRecord）を継承しているか。共通の親クラスを挟んだものも調べる */
    static boolean activeRecord(JavaSources sources, JavaSources.TypeLocation loc) {
        for (int depth = 0; loc != null && depth < 10; depth++) {
            if (!(loc.type() instanceof ClassOrInterfaceDeclaration c) || c.getExtendedTypes().isEmpty()) {
                return false;
            }
            if (isModel(loc.unit(), c.getExtendedTypes(0))) {
                return true;
            }
            String name = resolve(loc.unit(), c.getExtendedTypes(0).getNameWithScope());
            int dot = name.lastIndexOf('.');
            loc = sources.findType(name.substring(dot + 1), dot > 0 ? name.substring(0, dot)
                    : loc.unit().getPackageDeclaration().map(d -> d.getNameAsString()).orElse("")).orElse(null);
        }
        return false;
    }

    /** テストのソース（src/test の下）のファイルか */
    private static boolean isTestFile(String relative) {
        return relative.replace('\\', '/').contains("src/test/");
    }

    /** ファイルの中の、ライブラリの mapper かサービスの型を継承した型を found に足す */
    private static void findTypes(CompilationUnit unit, String relativePath, List<Found> found) {
        String pkg = unit.getPackageDeclaration().map(d -> d.getNameAsString()).orElse("");
        for (ClassOrInterfaceDeclaration type : unit.findAll(ClassOrInterfaceDeclaration.class)) {
            String name = type.getFullyQualifiedName().orElse(pkg.isEmpty()
                    ? type.getNameAsString() : pkg + "." + type.getNameAsString());
            String ns = JavaMapperReader.namespace(unit, type);
            List<ClassOrInterfaceType> bases = new ArrayList<>(type.getExtendedTypes());
            bases.addAll(type.getImplementedTypes());
            Set<Library> seen = new HashSet<>();
            for (ClassOrInterfaceType ext : bases) {
                String base = resolve(unit, ext.getNameWithScope());
                Library lib = Library.of(base);
                if (lib == null || seen.contains(lib)) {
                    continue;
                }
                String simple = base.substring(base.lastIndexOf('.') + 1);
                // mapper の型は BaseMapper、Mapper、CommonCountMapper のように Mapper で終わる
                boolean mapper = type.isInterface() && simple.endsWith("Mapper");
                if (!mapper && !simple.contains("Service")) {
                    continue;
                }
                // BaseMapper<User> のエンティティは最初の型引数、ServiceImpl<UserMapper, User> と IService<User> は最後の型引数
                List<Type> args = ext.getTypeArguments().map(List::copyOf).orElse(List.of());
                String entity = null;
                String entityPackage = null;
                if (!args.isEmpty() && args.get(mapper ? 0 : args.size() - 1) instanceof ClassOrInterfaceType t) {
                    entity = t.getNameAsString();
                    String imported = resolve(unit, entity);
                    entityPackage = imported.contains(".") ? imported.substring(0, imported.lastIndexOf('.')) : pkg;
                }
                seen.add(lib);
                found.add(new Found(name, ns, base, lib, relativePath, mapper, entity, entityPackage,
                        declaredMethods(type, lib, Set.of()), typeParameter(type, entity)));
                // mybatis-plus-join の MPJBaseMapper は BaseMapper を継承するので、BaseMapper の文も作る
                if (mapper && lib == Library.MYBATIS_PLUS_JOIN && simple.equals("MPJBaseMapper")
                        && seen.add(Library.MYBATIS_PLUS)) {
                    found.add(new Found(name, ns, BASE_MAPPER, Library.MYBATIS_PLUS, relativePath, true, entity,
                            entityPackage, declaredMethods(type, Library.MYBATIS_PLUS, Set.of()),
                            typeParameter(type, entity)));
                }
            }
        }
    }

    /**
     * 型に書いたメソッドの名前に、inherited を足したもの。ライブラリが作る文と同じ名前で、SQL の注釈の無いメソッドは、
     * 書いたメソッドにしない。本体の無いもの（@Sharding を付けるために書き直した selectById など）はライブラリが作る文の
     * ままで、default メソッド（引数の無い selectList() から selectList(wrapper) を呼ぶものなど）はたいてい、名前が同じで
     * 引数の違うメソッドなので、ライブラリが作る文も残す
     */
    private static Set<String> declaredMethods(ClassOrInterfaceDeclaration type, Library lib, Set<String> inherited) {
        Set<String> declared = new TreeSet<>(inherited);
        type.getMethods().forEach(m -> {
            if (!lib.generatedMethods().contains(m.getNameAsString())
                    || m.getAnnotations().stream().anyMatch(a -> SQL_ANNOTATIONS.contains(
                            a.getNameAsString().substring(a.getNameAsString().lastIndexOf('.') + 1)))) {
                declared.add(m.getNameAsString());
            }
        });
        return Set.copyOf(declared);
    }

    /** name が type の型変数なら、その番号。そうでなければ -1 */
    private static int typeParameter(ClassOrInterfaceDeclaration type, String name) {
        for (int i = 0; i < type.getTypeParameters().size(); i++) {
            if (type.getTypeParameter(i).getNameAsString().equals(name)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * エンティティを型変数にした自前の共通の型（{@code BaseMapperPlus<T, V> extends BaseMapper<T>} や、
     * {@code BaseServiceImpl<M, T> extends ServiceImpl<M, T>}）を継承した型を探して、found に足す。継承した型があれば、
     * 共通の型そのものは found から外す（エンティティが分からず、テーブル不明の mapper になるため）。
     * 共通の型に書いたメソッド（default メソッドなど）は、継承した型に書いたメソッドにも入れる
     */
    private static List<Found> withSubtypes(JavaSources sources, List<Path> javaFiles, List<Found> found) {
        List<Found> result = new ArrayList<>(found);
        List<Found> generic = found.stream().filter(f -> f.entityParam() >= 0).toList();
        Set<String> expanded = new TreeSet<>();
        for (int round = 0; round < 5 && !generic.isEmpty(); round++) {
            List<Found> next = new ArrayList<>();
            for (Found g : generic) {
                // MPJBaseMapper を継承した共通の mapper は、MyBatis-Plus-Join と MyBatis-Plus の 2 つで見つけるので、
                // ライブラリごとに調べる
                if (!expanded.add(g.name() + " " + g.library())) {
                    continue;
                }
                String simple = g.name().substring(g.name().lastIndexOf('.') + 1);
                boolean hasSubs = false;
                for (Path file : javaFiles) {
                    String text = sources.textOnce(file);
                    if (!text.contains(simple)) {
                        continue;
                    }
                    Optional<CompilationUnit> unit;
                    try {
                        unit = sources.parseOnce(file);
                    } catch (RuntimeException | StackOverflowError | AssertionError e) {
                        continue;
                    }
                    if (unit.isEmpty()) {
                        continue;
                    }
                    String pkg = unit.get().getPackageDeclaration().map(d -> d.getNameAsString()).orElse("");
                    for (ClassOrInterfaceDeclaration type : unit.get().findAll(ClassOrInterfaceDeclaration.class)) {
                        if (g.mapper() && !type.isInterface()) {
                            continue;
                        }
                        String name = type.getFullyQualifiedName().orElse(pkg.isEmpty()
                                ? type.getNameAsString() : pkg + "." + type.getNameAsString());
                        List<ClassOrInterfaceType> bases = new ArrayList<>(type.getExtendedTypes());
                        bases.addAll(type.getImplementedTypes());
                        for (ClassOrInterfaceType ext : bases) {
                            if (name.equals(g.name()) || !refersTo(unit.get(), ext.getNameWithScope(), g.name())) {
                                continue;
                            }
                            List<Type> args = ext.getTypeArguments().map(List::copyOf).orElse(List.of());
                            String entity = null;
                            String entityPackage = null;
                            if (g.entityParam() < args.size() && args.get(g.entityParam()) instanceof ClassOrInterfaceType t) {
                                entity = t.getNameAsString();
                                String imported = resolve(unit.get(), entity);
                                entityPackage = imported.contains(".")
                                        ? imported.substring(0, imported.lastIndexOf('.')) : pkg;
                            }
                            Found sub = new Found(name, JavaMapperReader.namespace(unit.get(), type), g.base(),
                                    g.library(), sources.relative(file), g.mapper(), entity, entityPackage,
                                    declaredMethods(type, g.library(), g.declaredMethods()),
                                    typeParameter(type, entity));
                            add(result, sub);
                            hasSubs = true;
                            if (sub.entityParam() >= 0) {
                                next.add(sub);
                            }
                            break;
                        }
                    }
                }
                if (hasSubs) {
                    result.remove(g);
                }
            }
            generic = next;
        }
        return result;
    }

    /**
     * found に f を足す。同じ型を同じライブラリでもう見つけていれば（BaseMapperPlus と MPJBaseMapper の両方を継承した
     * mapper など）、書いたメソッドを合わせる
     */
    private static void add(List<Found> found, Found f) {
        for (int i = 0; i < found.size(); i++) {
            Found old = found.get(i);
            if (old.name().equals(f.name()) && old.library() == f.library()) {
                Set<String> declared = new TreeSet<>(old.declaredMethods());
                declared.addAll(f.declaredMethods());
                found.set(i, new Found(old.name(), old.namespace(), old.base(), old.library(), old.relativePath(),
                        old.mapper(), old.entity() != null ? old.entity() : f.entity(),
                        old.entity() != null ? old.entityPackage() : f.entityPackage(), Set.copyOf(declared),
                        old.entityParam()));
                return;
            }
        }
        found.add(f);
    }

    /** ソースに書いた型の名前 written が、fqn の型を指すか。名指しの import、同じパッケージ、* の import から決める */
    private static boolean refersTo(CompilationUnit unit, String written, String fqn) {
        String outer = Imports.outerType(written);
        if (outer != null) {
            String head = Imports.of(unit).resolve(outer, n -> fqn.startsWith(n + "."));
            return head != null && (head + written.substring(outer.length())).equals(fqn);
        }
        if (written.contains(".")) {
            return written.equals(fqn);
        }
        return Imports.of(unit).resolve(written, fqn::equals) != null;
    }

    /** 型の名前を import からパッケージ付きの名前にする。* の import はライブラリのパッケージのものだけを使う */
    static String resolve(CompilationUnit unit, String name) {
        String outer = Imports.outerType(name);
        if (outer != null) {
            // Outer.Inner は、Outer をパッケージ付きにする
            return resolve(unit, outer) + name.substring(outer.length());
        }
        if (name.contains(".")) {
            return name;
        }
        Imports imports = Imports.of(unit);
        String single = imports.single(name);
        if (single != null) {
            return single;
        }
        for (String star : imports.stars()) {
            if (Library.isLibraryPackage(star)) {
                return star + "." + name;
            }
        }
        return name;
    }
}
