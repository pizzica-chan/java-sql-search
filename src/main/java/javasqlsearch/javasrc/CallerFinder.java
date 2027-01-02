package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javasqlsearch.core.SqlText;
import javasqlsearch.model.Caller;

/**
 * 文を呼び出している Java のコードを探す。型を厳密には解決せず、宣言の型の名前と import から推定する。
 * 見つけるのは次の 2 つの書き方。
 * <ul>
 *   <li>mapper インターフェースの型の変数・フィールド・引数からのメソッド呼び出しとメソッド参照
 *       （userMapper.findById(id)、session.getMapper(UserMapper.class).findById(id)、userMapper::findById）。
 *       同じクラスのメソッドが返す mapper（getUserMapper().findById(id)）も含める</li>
 *   <li>SqlSession のメソッドに文の id を文字列で渡す呼び出し（session.selectList("com.example.UserMapper.findAll")）。
 *       文の id は定数や 1 回だけ値を入れるローカル変数を + でつないだ式（NS + "findAll"）も評価する。
 *       namespace を省いた id（session.selectList("findAll")）は、MyBatis と同じく、その id の文が 1 つだけのときに結び付ける。
 *       id を受け取って SqlSession に渡す共通の DAO（orderDao.list("findByUser", p)）を通した呼び出しも含める。DAO が
 *       id の前に付ける namespace が決まらなければ、その id で終わる文をすべて「namespace 不明」の印を付けた呼び出し先にする</li>
 * </ul>
 */
public final class CallerFinder {

    static final Set<String> SESSION_METHODS = Set.of(
            "selectOne", "selectList", "selectMap", "selectCursor", "select", "insert", "update", "delete");
    /** 条件演算子を含む文の id の、組み合わせの候補の上限 */
    private static final int MAX_ID_CANDIDATES = 50;
    /** メソッドの呼び出しとメソッド参照の名前（.name( と ::name） */
    private static final Pattern MEMBER_CALL = Pattern.compile(
            "(?:\\.\\s*([A-Za-z_$][\\w$]*)\\s*\\(|::\\s*([A-Za-z_$][\\w$]*))");

    private final JavaSources sources;
    /** namespace の最後の部分（mapper インターフェースの単純名）から namespace へ */
    private final Map<String, Set<String>> namespacesBySimple = new HashMap<>();
    /** namespace から、その mapper の文の id へ */
    private final Map<String, Set<String>> idsByNamespace = new HashMap<>();
    /**
     * mapper インターフェースを継承したインターフェースから、継承元の namespace へ。MyBatis は継承したメソッドの文を
     * 継承したインターフェースの namespace でも登録するので、userMapper.findById() で BaseMapper の findById が動く
     */
    private final Map<String, Set<String>> superOf = new HashMap<>();
    /**
     * mapper インターフェースの継承元（BaseMapper&lt;T&gt; など。mapper XML が無くてもよい）から、継承した mapper へ。
     * 継承元の型の変数から呼ぶと、実行するのは継承した mapper の文なので、その文の呼び出し元にもする
     */
    private final Map<String, Set<String>> subsOf = new HashMap<>();
    /** 型変数を持つ mapper インターフェース（BaseMapper&lt;T&gt; など）。この型の変数は継承した mapper のどれかを指す */
    private final Set<String> genericMappers = new HashSet<>();
    private WordSet mapperNames;
    /** すべての文の id。呼び出したメソッドの名前がこれに無ければ、mapper の呼び出しではない */
    private final Set<String> allIds = new HashSet<>();
    /** 入れ子のインターフェースの namespace（x.m.Outer$InnerMapper）を、ソースの書き方（x.m.Outer.InnerMapper）から引く */
    private final Map<String, String> nestedByDotted = new HashMap<>();
    /** 文の id から、その id の文がある namespace へ。namespace を省いた id で呼ぶ文を決めるのに使う */
    private final Map<String, Set<String>> namespacesById = new HashMap<>();
    /** SqlSession に渡す文の id の式を、定数をたどって評価する */
    private final ExprEvaluator evaluator;

    private static final String VAR_UNKNOWN = Declarations.VAR_UNKNOWN;

    /**
     * SQL の見つからない mapper の呼び出し。キーは「namespace.メソッド名」か、SqlSession に渡した文の id。
     * MyBatis-Plus の BaseMapper のようにライブラリが作る文や、jar の中の mapper の文を呼んでいる所
     */
    private final Map<String, List<Caller>> unresolved = new LinkedHashMap<>();
    /** SqlSession のメソッドに渡した文の id の値が決まらない呼び出し（session.selectList(idOf(type)) など） */
    private final List<Caller> undeterminedIds = new ArrayList<>();
    /**
     * 相手の型が決まらない式から、文の id と同じ名前のメソッドを呼んでいる所（getHolder().get().findAll() など）。
     * mapper の呼び出しかもしれないが、どの文の呼び出し元にも入れていない
     */
    private final List<Caller> untypedCalls = new ArrayList<>();
    /**
     * ソースのどこかで default メソッドか、MyBatis の @Flush を付けたメソッドとして書いたメソッドの名前。
     * mapper のこれらのメソッドの呼び出しは、文が無くてよい
     */
    private final Set<String> defaultMethodNames = new HashSet<>();
    /** ライブラリの型を継承した mapper（namespace） */
    private final Set<String> libraryMappers = new HashSet<>();
    /**
     * 型変数を持ち、文を持たない共通の mapper インターフェース（{@code BaseMapperPlus<T, V> extends BaseMapper<T>}）の
     * default メソッド。インターフェースの名前ごと、メソッドの名前ごとに持つ。この default メソッドの中で呼ぶ文は、
     * 継承したすべての mapper の文になるので、default メソッドの中ではなく、default メソッドを呼んだ所の呼び出し元にする
     */
    private final Map<String, Map<String, List<MethodDeclaration>>> commonDefaults = new HashMap<>();
    /** mapper インターフェースが継承したインターフェース（mapper XML の無い継承元も入れる） */
    private final Map<String, Set<String>> extendsOf = new HashMap<>();
    /** commonDefaults のメソッドの名前 */
    private final Set<String> commonDefaultNames = new HashSet<>();
    /**
     * MyBatis-Plus のサービスの型（IService や ServiceImpl を継承した、読み込んだフォルダの型）ごとの、その型の実装の
     * クラスと、クラスが使う mapper の namespace。クラスの mapper は ServiceImpl&lt;UserMapper, User&gt; のように、
     * 親クラスの型引数に書いた mapper
     */
    private final Map<String, Map<String, Set<String>>> serviceImpls = new HashMap<>();
    /** サービスの型の単純名ごとの、パッケージ付きの名前 */
    private final Map<String, Set<String>> servicesBySimple = new HashMap<>();
    /** サービスのクラスごとの、継承した型（パッケージ付きの名前） */
    private final Map<String, Set<String>> serviceParents = new HashMap<>();
    /** サービスのクラスごとの、本体を書いたメソッドの「名前/引数の数」 */
    private final Map<String, Set<String>> serviceOwnMethods = new HashMap<>();
    /** サービスの型の単純名のどれかに一致する。サービスが無ければ null */
    private WordSet serviceNames;
    /**
     * ライブラリの型を継承した mapper の default メソッドから this::count のように呼ぶ、SQL の見つからない文。
     * 同じ名前の default メソッドがあっても、ライブラリの文を呼ぶので除かない（MyBatis Dynamic SQL の countFrom(this::count, ...)）
     */
    private final Set<String> libraryRefs = new HashSet<>();
    /** その this::count を書いた場所（ファイル:行） */
    private final Set<String> libraryRefSites = new HashSet<>();
    private static final Pattern DEFAULT_METHOD = Pattern.compile(
            "\\bdefault\\s+[\\w<>\\[\\],.?\\s]+?\\s([A-Za-z_$][\\w$]*)\\s*\\(");
    /** @Flush を付けたメソッド。MyBatis は文を探さずに、溜めたバッチの SQL を実行する */
    private static final Pattern FLUSH_METHOD = Pattern.compile(
            "@(?:org\\.apache\\.ibatis\\.annotations\\.)?Flush\\b[^;{]{0,300}?\\b([A-Za-z_$][\\w$]*)\\s*\\(");
    private static final Set<String> OBJECT_METHODS = Set.of(
            "toString", "equals", "hashCode", "getClass", "notify", "notifyAll", "wait");
    /** SqlSession に渡した文の id として読む形（namespace.id） */
    private static final Pattern DOTTED_ID = Pattern.compile("[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)+");
    /** namespace を省いた文の id */
    private static final Pattern BARE_ID = Pattern.compile("[A-Za-z_][\\w-]*");

    private final Declarations declarations = new Declarations();

    /**
     * 調べたクラス。親クラスで宣言した mapper のフィールドを子クラスから使う呼び出しと、ほかのクラスのフィールドや
     * メソッドが返す mapper の呼び出しを見つけるのに使う。
     *
     * @param mapperFields       mapper の型のフィールド（レコードの成分を含む）の名前から namespace へ
     * @param mapperMethods      引数の無い、mapper の型を返すメソッド（レコードの成分の取り出しを含む）の名前から namespace へ
     * @param superArgNamespaces 親クラスの型引数に書いた mapper の namespace（ServiceImpl&lt;UserMapper, User&gt; の UserMapper）
     * @param superArgs          親クラスの型引数に書いた型の名前（書いた順）
     * @param typeParams         クラスの型変数の名前（書いた順）
     * @param typeParamBounds    型変数の上限の型の名前（上限が無ければ空文字。typeParams と同じ順）
     * @param typeVarFields      型変数の型のフィールド（M mapper）の名前から、型変数の位置へ
     */
    private record ClassInfo(Imports imports, String superName, Map<String, String> mapperFields,
                             Map<String, String> mapperMethods, List<String> superArgNamespaces, List<String> superArgs,
                             List<String> typeParams, List<String> typeParamBounds, Map<String, Integer> typeVarFields) {
    }

    /**
     * 型変数の型（M extends BaseMapper&lt;T&gt;）の変数からの呼び出し。すべてのクラスを調べたあとで、子クラスが型引数に
     * 書いた mapper に決める。
     *
     * @param cls    型変数を宣言したクラス（パッケージ付きの名前）
     * @param index  型変数の位置
     * @param bounds 型変数の上限の mapper（BaseMapper）の namespace
     */
    private record TypeVariableCall(Caller caller, String cls, int index, Set<String> bounds, String method) {
    }

    private final List<TypeVariableCall> typeVariableCalls = new ArrayList<>();

    /**
     * 文の id を引数で受け取って SqlSession に渡すメソッド（共通の DAO の list(String sqlId, Object p) など）。
     * 「メソッドの名前/引数の数」から、そのメソッドを宣言したクラスのパッケージ付きの名前と、id をどう渡すかへ。無関係な 2 つの
     * クラスが同じ名前と引数の数のメソッドを持つことがあるので、クラスごとに持ち、呼び出しの受け手の型で選ぶ
     */
    private final Map<String, Map<String, WrapperDef>> idWrappers = new HashMap<>();

    /**
     * 文の id を受け取るメソッドを宣言したクラス。owner は単純名、names はクラスと親クラスとインターフェースの単純名、
     * fullNames はそのうちソースにあるもののパッケージ付きの名前
     */
    private record WrapperDef(String owner, Set<String> names, Set<String> fullNames, IdWrapper wrapper) {
    }

    /**
     * 文の id を受け取って SqlSession に渡すメソッドが、id の前に付けるもの。渡す id は「head の値 + tail + 受け取った id」
     *
     * @param index        文の id を受け取る引数の位置
     * @param head         id の前に付ける namespace を持つ、DAO のフィールドか引数の無いメソッドの名前
     *                     （namespace + "." + id の namespace）。付けなければ null
     * @param headIsMethod head がメソッドか
     * @param tail         head のあと（head が無ければ先頭）から id の前までの、値の決まった文字列（"." など）
     * @param unknown      id の前に、値の分からないものを付ける
     */
    private record IdWrapper(int index, String head, boolean headIsMethod, String tail, boolean unknown) {
        static final IdWrapper SESSION = new IdWrapper(0, null, false, "", false);

        static IdWrapper unknownAt(int index) {
            return new IdWrapper(index, null, false, "", true);
        }
    }

    /** 型の宣言と、それを書いたファイルの構文木 */
    private record Cls(CompilationUnit unit, TypeDeclaration<?> type) {
    }

    /**
     * 型がまだ決まらない式からの呼び出し。すべてのファイルを調べたあとで決める。
     *
     * @param classes   呼び出しを書いたクラスと外側のクラス。owner が null のとき、この順に親クラスまで探す
     * @param member    フィールドかメソッドの名前
     * @param viaMethod member がメソッド（getUserMapper().findById() の getUserMapper）か
     * @param owner     ほかのオブジェクトのフィールドやメソッドのとき（deps.userMapper().findById()）、そのオブジェクトの型の名前
     * @param typeName  member がクラスの名前でもあるか（ResourceUtil.query() の ResourceUtil）。親クラスのフィールドに
     *                  見つからなければ static メソッドの呼び出しなので、親クラスの型引数の mapper の呼び出しにしない
     */
    private record Pending(Caller caller, List<String> classes, String member, boolean viaMethod, String method,
                           Set<String> guessed, String owner, Imports imports, boolean typeName) {
        Pending(Caller caller, List<String> classes, String member, boolean viaMethod, String method,
                Set<String> guessed, String owner, Imports imports) {
            this(caller, classes, member, viaMethod, method, guessed, owner, imports, false);
        }
    }

    private final Map<String, ClassInfo> classes = new HashMap<>();
    private final Map<String, Set<String>> classesBySimple = new HashMap<>();
    private final List<Pending> pending = new ArrayList<>();
    /** {@link #isTypeName} で調べた、java.lang のクラスの名前かどうか。同じ名前を何度も調べないために残す */
    private static final Map<String, Boolean> JAVA_LANG_TYPES = new java.util.concurrent.ConcurrentHashMap<>();
    /** ライブラリのサービスのクラス（ServiceImpl）が持つ mapper のフィールドとメソッドの名前 */
    private static final Set<String> BASE_MAPPER_NAMES = Set.of("baseMapper", "getBaseMapper", "mapper", "getMapper");
    private final List<Pending> libraryPending = new ArrayList<>();
    /** いま調べているファイル（Pending の呼び出し元を作るのに使う） */
    private Path currentFile;
    private String[] currentLines;

    /**
     * @param fullIds 文の namespace と id（namespace.id の形の組）。namespace が空の文は対象にしない
     */
    public CallerFinder(JavaSources sources, Collection<String[]> fullIds) {
        this.sources = sources;
        this.evaluator = new ExprEvaluator(sources);
        for (String[] nsAndId : fullIds) {
            String ns = nsAndId[0];
            if (ns == null || ns.isEmpty()) {
                continue;
            }
            idsByNamespace.computeIfAbsent(ns, k -> new LinkedHashSet<>()).add(nsAndId[1]);
            allIds.add(nsAndId[1]);
            namespacesById.computeIfAbsent(nsAndId[1], k -> new LinkedHashSet<>()).add(ns);
            namespacesBySimple.computeIfAbsent(ns.substring(ns.lastIndexOf('.') + 1), k -> new LinkedHashSet<>())
                    .add(ns);
            if (ns.indexOf('$') > 0) {
                // 入れ子のインターフェース（x.m.Outer$InnerMapper）。ソースでは Outer.InnerMapper や InnerMapper と書く
                nestedByDotted.put(ns.replace('$', '.'), ns);
                namespacesBySimple.computeIfAbsent(ns.substring(ns.lastIndexOf('$') + 1), k -> new LinkedHashSet<>())
                        .add(ns);
            }
        }
        this.mapperNames = mapperWordSet();
    }

    /**
     * ライブラリの型を継承しただけで文のできる mapper（MyBatis-Plus の BaseMapper を継承した UserMapper など）を、
     * 文が無くても mapper として扱う。その型の変数からの呼び出しは、SQL の見つからない呼び出しとして記録する
     */
    public void addLibraryMappers(Collection<String> names) {
        libraryMappers.addAll(names);
        for (String ns : names) {
            idsByNamespace.computeIfAbsent(ns, k -> new LinkedHashSet<>());
            namespacesBySimple.computeIfAbsent(ns.substring(ns.lastIndexOf('.') + 1), k -> new LinkedHashSet<>())
                    .add(ns);
            if (ns.indexOf('$') > 0) {
                nestedByDotted.put(ns.replace('$', '.'), ns);
                namespacesBySimple.computeIfAbsent(ns.substring(ns.lastIndexOf('$') + 1), k -> new LinkedHashSet<>())
                        .add(ns);
            }
        }
        this.mapperNames = mapperWordSet();
    }

    /** mapper の変数を使わない、MyBatis-Plus の Db と ActiveRecord の呼び出し */
    private DirectEntities direct;
    /** mapper の無いエンティティの namespace から、その文の id */
    private Map<String, Set<String>> directStatements = Map.of();

    /** @param statements mapper の無いエンティティの namespace から、その文の id */
    public void addDirectEntities(LibraryMappers.Result library, Map<String, Set<String>> statements) {
        if (library.directEntities()) {
            direct = new DirectEntities(sources, library, this::resolveTypeName);
            directStatements = statements;
        }
    }

    /**
     * {@link #find} で見つけた、MyBatis-Plus のサービスの型ごとの、実装のクラスが使う mapper の namespace。
     * 受け継ぐメソッドを呼んだ所は、この mapper の文の呼び出し元にした
     */
    public Map<String, Set<String>> serviceMappers() {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        serviceImpls.forEach((service, impls) -> impls.values()
                .forEach(ns -> out.computeIfAbsent(service, k -> new LinkedHashSet<>()).addAll(ns)));
        return out;
    }

    /** {@link #find} で見つけた、SQL の見つからない mapper の呼び出し */
    public Map<String, List<Caller>> unresolvedCalls() {
        return unresolved;
    }

    /** {@link #find} で見つけた、SqlSession に渡した文の id の値が決まらない呼び出し */
    public List<Caller> undeterminedIdCalls() {
        return undeterminedIds;
    }

    /** 調べる途中で誤りが起きて、どの文の呼び出しか決められなかった所（とても長くつないだ式など） */
    private final List<Caller> failedCalls = new ArrayList<>();

    public List<Caller> failedCalls() {
        return failedCalls;
    }

    /** 文の id か SqlSession のメソッドと同じ名前のときだけ記録する。ほかの名前なら、文の呼び出しではない */
    private void noteFailed(String method, Node at) {
        if (allIds.contains(method) || SESSION_METHODS.contains(method) || commonDefaultNames.contains(method)) {
            failedCalls.add(callerAt(at));
        }
    }

    /** {@link #find} で見つけた、相手の型が決まらない式から文の id と同じ名前のメソッドを呼んでいる所 */
    public List<Caller> untypedCalls() {
        return untypedCalls;
    }

    private WordSet mapperWordSet() {
        return new WordSet(namespacesBySimple.keySet());
    }

    /**
     * mapper インターフェースを継承したインターフェースを探す。継承の継承もたどれるように、見つからなくなるまで繰り返す。
     */
    private void findSubInterfaces(List<Path> javaFiles) {
        List<Path> candidates = new ArrayList<>();
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            if (text.contains("interface") && text.contains("extends")) {
                candidates.add(file);
            }
        }
        for (int round = 0; round < 5 && !candidates.isEmpty(); round++) {
            boolean found = false;
            for (Path file : candidates) {
                if (!mapperNames.find(sources.textOnce(file))) {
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
                for (ClassOrInterfaceDeclaration type : unit.get().findAll(ClassOrInterfaceDeclaration.class,
                        ClassOrInterfaceDeclaration::isInterface)) {
                    String name = type.getFullyQualifiedName().orElse(pkg.isEmpty()
                            ? type.getNameAsString() : pkg + "." + type.getNameAsString());
                    for (ClassOrInterfaceType ext : type.getExtendedTypes()) {
                        for (String base : namespaces(unit.get(), ext.getNameWithScope())) {
                            if (!base.equals(name) && superOf.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(base)) {
                                found = true;
                                namespacesBySimple.computeIfAbsent(type.getNameAsString(), k -> new LinkedHashSet<>())
                                        .add(name);
                            }
                        }
                    }
                }
            }
            if (!found) {
                break;
            }
            mapperNames = mapperWordSet();
        }
    }

    /**
     * mapper インターフェースの継承元を記録する。mapper XML の無い継承元（BaseMapper&lt;T&gt; や、tk.mybatis の
     * Mapper&lt;T&gt; のようにフォルダの外にあるもの）も、その型の変数から呼ぶ呼び出しを見つけられるように、mapper の名前に加える
     */
    private void findMapperBases(List<Path> javaFiles) {
        Set<String> bases = new HashSet<>();
        superOf.values().forEach(bases::addAll);
        // 継承元のファイルが継承した mapper のファイルより先に来ることがあるので、新しい継承元が見つからなくなるまで繰り返す
        Set<Path> done = new HashSet<>();
        for (int round = 0; round < 5; round++) {
            int known = namespacesBySimple.size();
            WordSet mapperWords = mapperWordSet();
            for (Path file : javaFiles) {
                if (done.contains(file)) {
                    continue;
                }
                String name = file.getFileName().toString();
                String simple = name.endsWith(".java") ? name.substring(0, name.length() - 5) : name;
                String text = namespacesBySimple.containsKey(simple) ? "" : sources.textOnce(file);
                // mapper は、クラスの中や、ほかの名前のファイルにも書ける
                if (!text.isEmpty() && !(text.contains("interface") && text.contains("extends") && mapperWords.find(text))) {
                    continue;
                }
                done.add(file);
                Optional<CompilationUnit> unit;
                try {
                    unit = sources.parseOnce(file);
                } catch (RuntimeException | StackOverflowError | AssertionError e) {
                    continue;
                }
                if (unit.isEmpty()) {
                    continue;
                }
                for (ClassOrInterfaceDeclaration type : unit.get().findAll(ClassOrInterfaceDeclaration.class,
                        ClassOrInterfaceDeclaration::isInterface)) {
                    String fqn = type.getFullyQualifiedName().orElse(null);
                    if (fqn == null || !idsByNamespace.containsKey(fqn) && !superOf.containsKey(fqn)
                            && !bases.contains(fqn) && !subsOf.containsKey(fqn)) {
                        continue;
                    }
                    if (type.getTypeParameters().isNonEmpty()) {
                        genericMappers.add(fqn);
                        if (idsByNamespace.getOrDefault(fqn, Set.of()).isEmpty()) {
                            for (MethodDeclaration m : type.getMethods()) {
                                if (m.isDefault() && m.getBody().isPresent()) {
                                    commonDefaults.computeIfAbsent(fqn, k -> new HashMap<>())
                                            .computeIfAbsent(m.getNameAsString(), k -> new ArrayList<>()).add(m);
                                    commonDefaultNames.add(m.getNameAsString());
                                }
                            }
                        }
                    }
                    for (ClassOrInterfaceType ext : type.getExtendedTypes()) {
                        String base = resolveTypeName(unit.get(), ext.getNameWithScope());
                        if (base.equals(fqn)) {
                            continue;
                        }
                        subsOf.computeIfAbsent(base, k -> new LinkedHashSet<>()).add(fqn);
                        extendsOf.computeIfAbsent(fqn, k -> new LinkedHashSet<>()).add(base);
                        if (ext.getTypeArguments().isPresent()) {
                            genericMappers.add(base);
                        }
                        if (!idsByNamespace.containsKey(base)) {
                            namespacesBySimple.computeIfAbsent(ext.getNameAsString(), k -> new LinkedHashSet<>()).add(base);
                        }
                    }
                }
            }
            if (namespacesBySimple.size() == known) {
                break;
            }
        }
        for (Map.Entry<String, Set<String>> e : superOf.entrySet()) {
            for (String base : e.getValue()) {
                subsOf.computeIfAbsent(base, k -> new LinkedHashSet<>()).add(e.getKey());
            }
        }
        mapperNames = mapperWordSet();
    }

    /**
     * MyBatis-Plus のサービスの型を探す。IService や ServiceImpl を継承した型と、それを継承した型（IUserService や、
     * 自前の共通の BaseServiceImpl&lt;M, T&gt; を継承した UserServiceImpl）。継承した型が後のファイルにあることもあるので、
     * 新しいサービスの型が見つからなくなるまで繰り返す
     */
    private void findServices(List<Path> javaFiles) {
        Set<String> services = new HashSet<>();
        Set<String> classes = new HashSet<>();
        Map<String, Set<String>> mappersOf = new HashMap<>();
        Set<String> names = new HashSet<>(Set.of("IService", "ServiceImpl", "MPJBaseService", "MPJBaseServiceImpl"));
        Set<Path> done = new HashSet<>();
        for (int round = 0; round < 5; round++) {
            Pattern extendsName = Pattern.compile("\\b(?:extends|implements)\\b[^{;]*\\b(?:"
                    + names.stream().map(Pattern::quote).collect(Collectors.joining("|")) + ")\\b");
            boolean found = false;
            for (Path file : javaFiles) {
                if (done.contains(file)) {
                    continue;
                }
                String text = sources.textOnce(file);
                if (!extendsName.matcher(text).find()) {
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
                for (ClassOrInterfaceDeclaration type : unit.get().findAll(ClassOrInterfaceDeclaration.class)) {
                    String fqn = type.getFullyQualifiedName().orElse(null);
                    if (fqn == null || services.contains(fqn)) {
                        continue;
                    }
                    List<ClassOrInterfaceType> bases = new ArrayList<>(type.getExtendedTypes());
                    bases.addAll(type.getImplementedTypes());
                    Set<String> parents = new LinkedHashSet<>();
                    boolean service = false;
                    for (ClassOrInterfaceType base : bases) {
                        String name = serviceBase(unit.get(), base.getNameWithScope());
                        parents.add(name);
                        Library lib = Library.of(name);
                        service |= services.contains(name) || (lib == Library.MYBATIS_PLUS
                                || lib == Library.MYBATIS_PLUS_JOIN) && name.contains("Service");
                    }
                    if (!service) {
                        continue;
                    }
                    services.add(fqn);
                    names.add(type.getNameAsString());
                    servicesBySimple.computeIfAbsent(type.getNameAsString(), k -> new LinkedHashSet<>()).add(fqn);
                    serviceParents.put(fqn, parents);
                    done.add(file);
                    found = true;
                    if (type.isInterface()) {
                        continue;
                    }
                    classes.add(fqn);
                    if (type.getExtendedTypes().isNonEmpty()) {
                        for (Type arg : type.getExtendedTypes(0).getTypeArguments().orElse(new NodeList<>())) {
                            mappersOf.computeIfAbsent(fqn, k -> new LinkedHashSet<>())
                                    .addAll(namespaces(unit.get(), Declarations.typeName(arg)));
                        }
                    }
                    Set<String> own = new HashSet<>();
                    for (MethodDeclaration md : type.getMethods()) {
                        if (md.getBody().isPresent() && !md.isStatic()) {
                            own.add(md.getNameAsString() + "/" + md.getParameters().size());
                        }
                    }
                    serviceOwnMethods.put(fqn, own);
                }
            }
            if (!found) {
                break;
            }
        }
        // クラスの mapper（親クラスの型引数に無ければ、親クラスの mapper）を、クラスとその継承元のサービスの型に入れる
        for (String cls : classes) {
            Set<String> mappers = serviceMapper(cls, classes, mappersOf, 0);
            if (mappers.isEmpty()) {
                continue;
            }
            java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>(List.of(cls));
            Set<String> seen = new HashSet<>();
            while (!queue.isEmpty() && seen.size() < 50) {
                String t = queue.poll();
                if (!seen.add(t) || !services.contains(t)) {
                    continue;
                }
                serviceImpls.computeIfAbsent(t, k -> new LinkedHashMap<>()).put(cls, mappers);
                queue.addAll(serviceParents.getOrDefault(t, Set.of()));
            }
        }
        if (!servicesBySimple.isEmpty()) {
            serviceNames = WordSet.of(servicesBySimple.keySet());
        }
    }

    /** サービスのクラスの、親クラスの型引数に書いた mapper。無ければ、読み込んだフォルダの親クラスの mapper */
    private Set<String> serviceMapper(String cls, Set<String> classes, Map<String, Set<String>> mappersOf, int depth) {
        Set<String> own = mappersOf.getOrDefault(cls, Set.of());
        if (!own.isEmpty() || depth > 10) {
            return own;
        }
        for (String parent : serviceParents.getOrDefault(cls, Set.of())) {
            if (classes.contains(parent)) {
                return serviceMapper(parent, classes, mappersOf, depth + 1);
            }
        }
        return Set.of();
    }

    /**
     * サービスの型が継承した型の名前を、パッケージ付きの名前にする。読み込んだフォルダの型を先に探し、無ければ
     * ライブラリのパッケージの * の import から決める（import com.baomidou.mybatisplus.extension.service.*;）
     */
    private String serviceBase(CompilationUnit unit, String name) {
        String resolved = resolveTypeName(unit, name);
        int dot = resolved.lastIndexOf('.');
        if (Library.of(resolved) != null
                || sources.hasTypeFile(dot < 0 ? "" : resolved.substring(0, dot), resolved.substring(dot + 1))) {
            return resolved;
        }
        String library = LibraryMappers.resolve(unit, name);
        return Library.of(library) != null ? library : resolved;
    }

    /**
     * MyBatis-Plus のサービスの型の変数から、サービスが受け継ぐメソッド（getById、saveBatch など）を呼んだときに動く文。
     * 実装のクラスが同じ名前と引数の数のメソッドを書いていれば、そのクラスの分は除く（書いたメソッドの中の呼び出しを、
     * そのメソッドの呼び出し元として探す）
     *
     * @return 実装のクラスの mapper の namespace と、そこで実行する BaseMapper のメソッドの名前。文は callTargets で探す
     */
    private Map<String, List<String>> serviceCalls(String service, String method, int args) {
        List<String> mapperMethods = MybatisPlusMethods.SERVICE_METHODS.get(method);
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (mapperMethods == null) {
            return out;
        }
        for (Map.Entry<String, Set<String>> impl : serviceImpls.getOrDefault(service, Map.of()).entrySet()) {
            if (!overrides(impl.getKey(), method + "/" + args, 0)) {
                impl.getValue().forEach(ns -> out.put(ns, mapperMethods));
            }
        }
        return out;
    }

    /** サービスのクラスか、読み込んだフォルダの親クラスが、そのメソッドを書いているか */
    private boolean overrides(String cls, String signature, int depth) {
        if (serviceOwnMethods.getOrDefault(cls, Set.of()).contains(signature)) {
            return true;
        }
        if (depth > 10) {
            return false;
        }
        for (String parent : serviceParents.getOrDefault(cls, Set.of())) {
            if (serviceOwnMethods.containsKey(parent) && overrides(parent, signature, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    /** 式の型がサービスの型なら、そのパッケージ付きの名前。違えば null */
    private String serviceType(CompilationUnit unit, Expression scope, Node at) {
        String type = typeOf(scope, at);
        if (type == null || type.isEmpty() || type.equals(VAR_UNKNOWN)) {
            return null;
        }
        if (serviceImpls.containsKey(type)) {
            return type;
        }
        String simple = type.substring(type.lastIndexOf('.') + 1);
        Set<String> candidates = servicesBySimple.getOrDefault(simple, Set.of());
        Imports imports = Imports.of(unit);
        String resolved = imports.resolve(simple, candidates::contains);
        if (resolved != null) {
            return resolved;
        }
        return imports.single(simple) == null && candidates.size() == 1 ? candidates.iterator().next() : null;
    }

    /**
     * ソースに書いた型の名前を、import とパッケージからパッケージ付きの名前にする。* の import の型は、フォルダに
     * そのファイルがあるときだけ選ぶ。どこにも無ければ、同じパッケージの型とする（クラスが見つからなくても決める）
     */
    private String resolveTypeName(CompilationUnit unit, String name) {
        if (name.contains(".")) {
            return name;
        }
        Imports imports = Imports.of(unit);
        String single = imports.single(name);
        if (single != null) {
            return single;
        }
        String found = imports.resolve(name, fqn -> sources.hasTypeFile(
                fqn.contains(".") ? fqn.substring(0, fqn.lastIndexOf('.')) : "", name));
        return found != null ? found : imports.samePackage(name);
    }

    /**
     * namespace の型の変数から method を呼んだときに動く文。その mapper の文（無ければ継承元の文）に加えて、
     * 型変数を持つ継承元（BaseMapper&lt;T&gt;）や mapper XML の無い継承元なら、継承した mapper の同じ id の文
     */
    private Set<String> callTargets(String namespace, String method) {
        return callTargets(namespace, method, new HashSet<>());
    }

    /**
     * {@link #callTargets(String, String)} の本体。文が無く、共通の mapper インターフェースの default メソッドなら、
     * その中で呼ぶ文（this.selectById(id) など）を、namespace の mapper の文として返す
     *
     * @param expanded 中を調べた default メソッドの名前（呼び合う default メソッドで止まらなくならないように）
     */
    private Set<String> callTargets(String namespace, String method, Set<String> expanded) {
        if (directStatements.containsKey(namespace)) {
            return directStatements.get(namespace).contains(method) ? Set.of(namespace + "." + method) : Set.of();
        }
        Set<String> result = new LinkedHashSet<>(statementsOf(namespace, method, 0));
        if (genericMappers.contains(namespace) || !idsByNamespace.containsKey(namespace)) {
            Set<String> seen = new HashSet<>();
            java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>(subsOf.getOrDefault(namespace, Set.of()));
            while (!queue.isEmpty()) {
                String sub = queue.poll();
                if (!seen.add(sub)) {
                    continue;
                }
                if (idsByNamespace.getOrDefault(sub, Set.of()).contains(method)) {
                    result.add(sub + "." + method);
                }
                queue.addAll(subsOf.getOrDefault(sub, Set.of()));
            }
        }
        if (result.isEmpty() && commonDefaultNames.contains(method) && expanded.size() < 20 && expanded.add(method)) {
            for (MethodDeclaration m : commonDefaultsOf(namespace, method)) {
                for (MethodCallExpr inner : m.findAll(MethodCallExpr.class)) {
                    if (inner.getScope().isEmpty() || inner.getScope().get() instanceof ThisExpr) {
                        result.addAll(callTargets(namespace, inner.getNameAsString(), expanded));
                    } else if (DirectEntities.isDb(inner.getScope().get())) {
                        // Db.saveBatch(entityList) は、エンティティの mapper（ここでは namespace の mapper）の insert を実行する
                        for (String name : MybatisPlusMethods.SERVICE_METHODS.getOrDefault(inner.getNameAsString(), List.of())) {
                            result.addAll(callTargets(namespace, name, expanded));
                        }
                    }
                }
                for (MethodReferenceExpr ref : m.findAll(MethodReferenceExpr.class)) {
                    if (ref.getScope() instanceof ThisExpr) {
                        result.addAll(callTargets(namespace, ref.getIdentifier(), expanded));
                    }
                }
            }
        }
        return result;
    }

    /** namespace の mapper か、その継承元の共通の mapper インターフェースに書いた、method の名前の default メソッド */
    private List<MethodDeclaration> commonDefaultsOf(String namespace, String method) {
        List<MethodDeclaration> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>(List.of(namespace));
        while (!queue.isEmpty() && seen.size() < 50) {
            String ns = queue.poll();
            if (!seen.add(ns)) {
                continue;
            }
            out.addAll(commonDefaults.getOrDefault(ns, Map.of()).getOrDefault(method, List.of()));
            queue.addAll(superOf.getOrDefault(ns, Set.of()));
            queue.addAll(extendsOf.getOrDefault(ns, Set.of()));
        }
        return out;
    }

    /** namespace の mapper の、method の名前の文。その mapper に無ければ、継承元の文。 */
    private Set<String> statementsOf(String namespace, String method, int depth) {
        if (idsByNamespace.getOrDefault(namespace, Set.of()).contains(method)) {
            return Set.of(namespace + "." + method);
        }
        Set<String> result = new LinkedHashSet<>();
        if (depth < 10) {
            for (String base : superOf.getOrDefault(namespace, Set.of())) {
                result.addAll(statementsOf(base, method, depth + 1));
            }
        }
        return result;
    }

    /** ファイルを調べて、「namespace.id」ごとに呼び出し元を返す。 */
    public Map<String, List<Caller>> find(List<Path> javaFiles, IntConsumer progress) {
        Map<String, List<Caller>> out = new LinkedHashMap<>();
        // 文が 1 つも無くても、SqlSession に渡した id の文が見つからないことは警告に出す
        if (namespacesBySimple.isEmpty() && direct == null && javaFiles.stream().noneMatch(f -> sources.textOnce(f).contains("SqlSession"))) {
            return out;
        }
        findSubInterfaces(javaFiles);
        findMapperBases(javaFiles);
        findServices(javaFiles);
        findIdWrappers(javaFiles);
        Map<String, Set<Integer>> classTyped = new HashMap<>();
        Map<String, Set<Integer>> valueTyped = new HashMap<>();
        for (Path file : javaFiles) {
            // textOnce は文字列を残さないので、1 回だけ読む
            String text = sources.textOnce(file);
            Declarations.collectClassTypedMethods(text, classTyped);
            Declarations.collectValueTypedMethods(text, valueTyped);
            if (text.contains(MybatisPlusMethods.CHAIN_WRAPPER_SUFFIX)) {
                java.util.regex.Matcher cm = CHAIN_WRAPPER_CLASS.matcher(text);
                while (cm.find()) {
                    ownChainWrappers.add(cm.group(1));
                }
            }
        }
        declarations.classTypedMethods(classTyped);
        declarations.valueTypedMethods(valueTyped);
        declarations.members(sources.members());
        int count = 0;
        // mapper の名前が出てこないが、親クラスのフィールドの mapper を使うかもしれないファイル
        List<Path> subclassCandidates = new ArrayList<>();
        for (Path file : javaFiles) {
            count++;
            if (count % 50 == 0 || count == javaFiles.size()) {
                progress.accept(count);
            }
            String text = sources.textOnce(file);
            if (text.contains("default")) {
                java.util.regex.Matcher dm = DEFAULT_METHOD.matcher(text);
                while (dm.find()) {
                    defaultMethodNames.add(dm.group(1));
                }
            }
            if (text.contains("Flush")) {
                java.util.regex.Matcher fm = FLUSH_METHOD.matcher(text);
                while (fm.find()) {
                    defaultMethodNames.add(fm.group(1));
                }
            }
            // mapper の名前が出てこず、文の id や SqlSession のメソッドと同じ名前のメソッドも呼んでいないファイルは解析しない。
            // Mappers.user().findById(id) のように、mapper の名前を書かずに呼ぶファイルもある
            if (!mapperNames.find(text) && !callsStatementName(text)
                    && (serviceNames == null || !serviceNames.find(text))
                    && !text.contains(MybatisPlusMethods.CHAIN_WRAPPER_SUFFIX)
                    && (direct == null || !direct.mayContain(text))) {
                if (text.contains("extends")) {
                    subclassCandidates.add(file);
                }
                continue;
            }
            scan(out, file, text);
        }
        scanSubclasses(out, subclassCandidates);
        resolvePending(out);
        resolveLibraryPending();
        resolveTypeVariableCalls(out);
        dropResolvedCalls(out);
        // あとで決めた呼び出しも、ファイルと行の順に並べる
        for (List<Caller> list : out.values()) {
            list.sort(java.util.Comparator.comparing(Caller::relativePath).thenComparingInt(Caller::line));
        }
        return out;
    }

    /**
     * SQL の見つからない呼び出しから、あとで文に決まった呼び出し（親クラスのフィールドや型変数からの呼び出し）と、
     * どこかの default メソッドと同じ名前のメソッドの呼び出しを除く
     */
    private void dropResolvedCalls(Map<String, List<Caller>> out) {
        Set<String> found = new HashSet<>();
        for (List<Caller> list : out.values()) {
            for (Caller c : list) {
                found.add(c.relativePath() + ":" + c.line());
            }
        }
        unresolved.entrySet().removeIf(e -> {
            String key = e.getKey();
            boolean mapperCall = key.indexOf('#') > 0 && !key.startsWith("com.baomidou.");
            if (mapperCall && defaultMethodNames.contains(key.substring(key.indexOf('#') + 1))) {
                if (!libraryRefs.contains(key)) {
                    return true;
                }
                // 同じ名前の default メソッドの呼び出しは除き、default メソッドの中の this::count だけを残す
                e.getValue().removeIf(c -> !libraryRefSites.contains(c.relativePath() + ":" + c.line()));
            }
            e.getValue().removeIf(c -> found.contains(c.relativePath() + ":" + c.line()));
            return e.getValue().isEmpty();
        });
        for (List<Caller> list : unresolved.values()) {
            list.sort(java.util.Comparator.comparing(Caller::relativePath).thenComparingInt(Caller::line));
        }
    }

    /**
     * 文の見つからない、mapper の型の変数からの呼び出しを記録する。キーは「namespace#メソッド名」。
     * 型の分からない変数と、宣言の見えない名前（親クラスのフィールドなど）からの呼び出しは、誤って記録しないように除く
     */
    private void noteUnresolved(CompilationUnit unit, Expression scope, String method, Node at) {
        List<Expression> alternatives = Declarations.alternatives(scope);
        if (alternatives.size() > 1) {
            for (Expression alternative : alternatives) {
                noteUnresolved(unit, alternative, method, at);
            }
            return;
        }
        if (scope instanceof ThisExpr || scope instanceof com.github.javaparser.ast.expr.SuperExpr
                || OBJECT_METHODS.contains(method)) {
            return;
        }
        String inherited = inheritedMapperName(scope, at);
        if (inherited != null) {
            // 親クラスの baseMapper か getBaseMapper() からの呼び出しは、すべてのクラスを調べてから決める
            if (BASE_MAPPER_NAMES.contains(inherited)) {
                libraryPending.add(new Pending(callerAt(at), enclosingClasses(at), inherited, false, method, Set.of(),
                        null, Imports.NONE));
            }
            return;
        }
        String type = typeOf(scope, at);
        if (type == null || type.isEmpty() || type.equals(VAR_UNKNOWN)) {
            noteUntyped(scope, method, at);
            return;
        }
        Set<String> ns = namespaces(unit, typeVariableBound(type, at));
        if (ns.isEmpty()) {
            // <T> T mapper(String name) の戻り値のように、型変数の名前（T）までしか分からないもの
            if (type.matches("[A-Z][A-Z0-9]?") && findClass(unit, type) == null) {
                noteUntyped(scope, method, at);
            }
            return;
        }
        for (String n : ns) {
            if (!callTargets(n, method).isEmpty() || isClass(n)) {
                return;
            }
        }
        addCaller(unresolved, ns.iterator().next() + "#" + method, callerAt(at));
    }

    /** 型の決まらない式 scope から、文の id と同じ名前のメソッドを呼んでいれば記録する */
    private void noteUntyped(Expression scope, String method, Node at) {
        if ((allIds.contains(method) || commonDefaultNames.contains(method)) && maybeMapper(scope, at) && !stubbedByMock(at)) {
            untypedCalls.add(callerAt(at));
        }
    }

    /** namespace の型がソースにあるクラスか、の作り置き */
    private final Map<String, Boolean> classNamespaces = new HashMap<>();

    /**
     * namespace の型がソースにあるクラス（インターフェースでない型）か。MyBatis はインターフェースにしか mapper を
     * 作らないので、namespace にエンティティのクラスの名前を書いたとき（Activiti の ExecutionEntityImpl など）の、
     * そのクラスの getter や setter の呼び出しは、文の呼び出しではない
     */
    private boolean isClass(String namespace) {
        return classNamespaces.computeIfAbsent(namespace, n -> {
            String name = n.replace('$', '.');
            int dot = name.lastIndexOf('.');
            Optional<JavaSources.TypeLocation> loc;
            try {
                loc = sources.findType(name.substring(dot + 1), dot < 0 ? "" : name.substring(0, dot));
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                return false;
            }
            return loc.filter(l -> l.type().getFullyQualifiedName().map(f -> f.equals(name)).orElse(false))
                    .map(l -> !(l.type() instanceof ClassOrInterfaceDeclaration c && c.isInterface()))
                    .orElse(false);
        });
    }

    /**
     * 型の決まらない式が mapper かもしれないか。式か、変数に値を入れた式の中に mapper か dao の語があるもの
     * （getLogMapper()、orderDao など）。
     * Mockito の verify(userMapper).find() や when(userMapper).find()、BDDMockito の then(userDao).should().save() や
     * willReturn(x).given(userDao).find() は、モックを確かめるか置き換えるだけで SQL を実行しないので除く。
     * getSqlSession().selectList(...) は、文の id の値が決まらない SqlSession の呼び出しとして別に調べるので除く
     */
    private boolean maybeMapper(Expression scope, Node at) {
        if (scope instanceof MethodCallExpr m && SESSION_GETTERS.contains(m.getNameAsString())) {
            return false;
        }
        Expression e = scope;
        while (e instanceof MethodCallExpr m) {
            if (MOCK_METHODS.contains(m.getNameAsString())) {
                return false;
            }
            e = m.getScope().orElse(null);
        }
        if (MAPPER_WORD.matcher(scope.toString()).find()) {
            return true;
        }
        if (MAPPER_WORD.matcher(declarations.calledTypes(scope)).find()) {
            return true;
        }
        // mappers.stream().map(...).forEach(m -> m.find()) の m のような短い名前は、値を入れた式から見分ける
        return scope instanceof NameExpr n && MAPPER_WORD.matcher(declarations.origin(at, n.getNameAsString())).find();
    }

    /**
     * Mockito の when(userDao.find(1)) や BDDMockito の given(userDao.find(1)) の引数に書いた呼び出しか。
     * モックの戻り値を決めるだけで SQL を実行しない
     */
    private static boolean stubbedByMock(Node at) {
        if (!(at.getParentNode().orElse(null) instanceof MethodCallExpr stub)
                || !Set.of("when", "given").contains(stub.getNameAsString())
                || stub.getArguments().size() != 1 || stub.getArgument(0) != at) {
            return false;
        }
        Expression owner = stub.getScope().orElse(null);
        return owner == null || owner instanceof NameExpr n
                && Set.of("Mockito", "BDDMockito").contains(n.getNameAsString());
    }

    private static final Pattern MAPPER_WORD = Pattern.compile("(?i)mapper|dao");
    private static final Set<String> MOCK_METHODS = Set.of("verify", "when", "then", "given", "should");

    /** 文の id か SqlSession のメソッドと同じ名前のメソッドを、呼び出すか参照しているか */
    private boolean callsStatementName(String text) {
        java.util.regex.Matcher m = MEMBER_CALL.matcher(text);
        while (m.find()) {
            String name = m.group(1) != null ? m.group(1) : m.group(2);
            if (allIds.contains(name) || SESSION_METHODS.contains(name) || wrapperNames.contains(name)
                    || commonDefaultNames.contains(name)) {
                return true;
            }
        }
        // 親クラスの共通の DAO のメソッドを、受け手を書かずに呼ぶもの（UserDao extends CommonDao の list("find", p)）
        if (wrapperCall == null && !wrapperNames.isEmpty()) {
            wrapperCall = Pattern.compile("(?<![\\w$.])(?:" + wrapperNames.stream().map(Pattern::quote)
                    .collect(Collectors.joining("|")) + ")\\s*\\(");
        }
        return wrapperCall != null && wrapperCall.matcher(text).find();
    }

    /** 文の id を受け取るメソッドを、受け手を書かずに呼ぶ所。wrapperNames が決まってから作る */
    private Pattern wrapperCall;

    private final Set<String> wrapperNames = new HashSet<>();

    /** 読み込んだフォルダに書いた、名前が ChainWrapper で終わるクラスの単純名 */
    private final Set<String> ownChainWrappers = new HashSet<>();
    /** ownChainWrappers のクラスのメソッドの名前（初めて使うときに作る） */
    private Set<String> ownChainEnds;
    private static final Pattern CHAIN_WRAPPER_CLASS = Pattern.compile("\\bclass\\s+(\\w+"
            + MybatisPlusMethods.CHAIN_WRAPPER_SUFFIX + ")\\b");

    /**
     * 文の id を引数で受け取って SqlSession のメソッドに渡すメソッドを探す。そのメソッドに文の id を渡す呼び出しも、
     * 文の呼び出し元にする。そのメソッドを呼んで文の id を渡すメソッドもたどれるように、見つからなくなるまで繰り返す
     */
    private void findIdWrappers(List<Path> javaFiles) {
        Set<String> callees = new HashSet<>(SESSION_METHODS);
        for (int round = 0; round < 5; round++) {
            Pattern calls = Pattern.compile("\\b(?:" + callees.stream().map(Pattern::quote)
                    .collect(Collectors.joining("|")) + ")\\s*\\(");
            boolean found = false;
            for (Path file : javaFiles) {
                String text = sources.textOnce(file);
                if (!calls.matcher(text).find()) {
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
                for (MethodDeclaration md : unit.get().findAll(MethodDeclaration.class)) {
                    String key = md.getNameAsString() + "/" + md.getParameters().size();
                    TypeDeclaration<?> owner = md.findAncestor(TypeDeclaration.class).orElse(null);
                    if (md.getParameters().isEmpty() || md.getBody().isEmpty() || owner == null
                            || idWrappers.getOrDefault(key, Map.of()).containsKey(ownerKey(owner))
                            || SESSION_METHODS.contains(md.getNameAsString())) {
                        continue;
                    }
                    IdWrapper wrapper;
                    try {
                        wrapper = wrappedIdParameter(unit.get(), md);
                    } catch (RuntimeException | StackOverflowError | AssertionError e) {
                        // 1 つのメソッドを読めなくても、ほかのメソッドは調べる
                        continue;
                    }
                    if (wrapper != null) {
                        Set<String> names = new HashSet<>(supertypeNames(owner));
                        names.add(owner.getNameAsString());
                        Set<String> fullNames = new HashSet<>();
                        fullNames.add(ownerKey(owner));
                        for (String parent : supertypeNames(owner)) {
                            Cls p = sourceClass(unit.get(), parent);
                            if (p != null) {
                                fullNames.add(ownerKey(p.type()));
                            }
                        }
                        idWrappers.computeIfAbsent(key, k -> new java.util.LinkedHashMap<>()).put(ownerKey(owner),
                                new WrapperDef(owner.getNameAsString(), names, fullNames, wrapper));
                        wrapperNames.add(md.getNameAsString());
                        callees.add(md.getNameAsString());
                        found = true;
                    }
                }
            }
            if (!found) {
                return;
            }
        }
    }

    /**
     * 呼び出しが、文の id を受け取る SqlSession のメソッドか、すでに見つけた同じ働きのメソッドなら、その渡し方。
     * 同じ名前のメソッドを持つクラスが複数あれば、受け手の型のクラス（とその親クラス、子クラス）のものを選ぶ。
     * 受け手の型が決まらないか、型のクラスが読み込んだフォルダに無ければ、すべてを返す
     */
    private List<IdWrapper> wrappersOf(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (SESSION_METHODS.contains(name)) {
            return call.getArguments().isEmpty() ? List.of() : List.of(IdWrapper.SESSION);
        }
        Map<String, WrapperDef> defs = idWrappers.get(name + "/" + call.getArguments().size());
        if (defs == null) {
            return List.of();
        }
        CompilationUnit unit = call.findCompilationUnit().orElse(null);
        Expression scope = call.getScope().orElse(null);
        List<IdWrapper> all = defs.values().stream().map(WrapperDef::wrapper).distinct().toList();
        if (scope == null || scope instanceof ThisExpr || isSuper(scope)) {
            return wrappersFor(defs, all, unit, call.findAncestor(TypeDeclaration.class)
                    .map(t -> ((TypeDeclaration<?>) t).getNameAsString()).orElse(null));
        }
        // (f ? cache : dao).list(...) のように受け手が条件で変わるときは、それぞれの型のメソッドをすべて使う
        List<IdWrapper> out = new ArrayList<>();
        for (Expression alt : Declarations.alternatives(scope)) {
            for (IdWrapper w : wrappersFor(defs, all, unit, typeOf(alt, call))) {
                if (!out.contains(w)) {
                    out.add(w);
                }
            }
        }
        return out;
    }

    /** メソッドを宣言したクラスのパッケージ付きの名前（入れ子のクラスは Outer.Inner）。idWrappers のキーにする */
    private static String ownerKey(TypeDeclaration<?> owner) {
        return owner.getFullyQualifiedName().orElse(owner.getNameAsString());
    }

    /** 受け手の型 type の呼び出しで使う、文の id を受け取るメソッド。型が決まらなければ all */
    private List<IdWrapper> wrappersFor(Map<String, WrapperDef> defs, List<IdWrapper> all, CompilationUnit unit,
                                        String type) {
        if (type == null || type.isEmpty() || type.equals(VAR_UNKNOWN) || unit == null) {
            return all;
        }
        String simple = type.replaceAll("<.*", "");
        simple = simple.substring(simple.lastIndexOf('.') + 1);
        Cls source = sourceClass(unit, type.replaceAll("<.*", ""));
        if (source != null) {
            // 受け手の型がソースにあれば、パッケージ付きの名前で選ぶ。別のパッケージの同じ名前のクラス（a.CommonDao と
            // b.CommonDao）のメソッドは選ばない
            String full = ownerKey(source.type());
            Set<String> receiverFull = new HashSet<>();
            collectSupertypeClasses(source, receiverFull, 0);
            List<IdWrapper> out = new ArrayList<>();
            for (WrapperDef d : defs.values()) {
                // 宣言したクラスが受け手の型かその親か、受け手の型が宣言したクラスの親
                if ((d.fullNames().contains(full) || receiverFull.contains(ownerOf(defs, d)))
                        && !out.contains(d.wrapper())) {
                    out.add(d.wrapper());
                }
            }
            return out;
        }
        Cls cls = findClass(unit, simple);
        Set<String> receiverNames = new HashSet<>();
        receiverNames.add(simple);
        if (cls != null) {
            // 受け手の型の親クラスとインターフェース（UserDao extends BaseDao の BaseDao が宣言したメソッド）
            collectSupertypes(cls, receiverNames, 0);
        }
        List<IdWrapper> out = new ArrayList<>();
        for (WrapperDef d : defs.values()) {
            // 受け手の型が宣言したクラスかその親（d.names に受け手の型）か、宣言したクラスが受け手の型の親
            if ((d.names().contains(simple) || receiverNames.contains(d.owner())) && !out.contains(d.wrapper())) {
                out.add(d.wrapper());
            }
        }
        return out.isEmpty() && cls == null ? all : out;
    }

    /** defs の中で d を登録したキー（宣言したクラスのパッケージ付きの名前） */
    private static String ownerOf(Map<String, WrapperDef> defs, WrapperDef d) {
        for (Map.Entry<String, WrapperDef> e : defs.entrySet()) {
            if (e.getValue() == d) {
                return e.getKey();
            }
        }
        return null;
    }

    /**
     * unit に書いた型の名前 written（単純名か、パッケージ付きの名前）を、import とパッケージから決めた、ソースにあるクラス。
     * ソースに無ければ null
     */
    private Cls sourceClass(CompilationUnit unit, String written) {
        String simple = written.substring(written.lastIndexOf('.') + 1);
        String full = written.contains(".") && Character.isLowerCase(written.charAt(0)) ? written
                : Imports.of(unit).resolve(simple, n -> sources.hasTypeFile(packageOfName(n), simple));
        if (full == null) {
            return null;
        }
        String pkg = packageOfName(full);
        return sources.findType(simple, pkg)
                .filter(l -> l.unit().getPackageDeclaration().map(d -> d.getNameAsString()).orElse("").equals(pkg))
                .map(l -> new Cls(l.unit(), l.type())).orElse(null);
    }

    private static String packageOfName(String full) {
        int dot = full.lastIndexOf('.');
        return dot < 0 ? "" : full.substring(0, dot);
    }

    /** cls と、その親クラスとインターフェースのうちソースにあるもののパッケージ付きの名前を names に足す */
    private void collectSupertypeClasses(Cls cls, Set<String> names, int depth) {
        if (depth > 10 || !names.add(ownerKey(cls.type()))) {
            return;
        }
        for (String parent : supertypeNames(cls.type())) {
            Cls p = sourceClass(cls.unit(), parent);
            if (p != null) {
                collectSupertypeClasses(p, names, depth + 1);
            }
        }
    }

    /** 型の宣言に書いた親クラスとインターフェースの単純名 */
    private static List<String> supertypeNames(TypeDeclaration<?> t) {
        List<String> out = new ArrayList<>();
        if (t instanceof ClassOrInterfaceDeclaration c) {
            c.getExtendedTypes().forEach(x -> out.add(x.getNameAsString()));
            c.getImplementedTypes().forEach(x -> out.add(x.getNameAsString()));
        }
        return out;
    }

    /** cls から親クラスとインターフェースをたどった単純名を names に足す */
    private void collectSupertypes(Cls cls, Set<String> names, int depth) {
        if (depth > 10) {
            return;
        }
        for (String parent : supertypeNames(cls.type())) {
            if (names.add(parent)) {
                Cls p = findClass(cls.unit(), parent);
                if (p != null) {
                    collectSupertypes(p, names, depth + 1);
                }
            }
        }
    }

    /**
     * md が String の引数を文の id として SqlSession のメソッド（か、すでに見つけた同じ働きのメソッド）に渡すなら、その渡し方。
     * 引数をそのまま渡すもの（session.selectList(id, p)）のほか、前に何かを付けて渡すもの
     * （session.selectList(namespace + "." + id, p)）も含める
     */
    private IdWrapper wrappedIdParameter(CompilationUnit unit, MethodDeclaration md) {
        for (MethodCallExpr call : md.findAll(MethodCallExpr.class)) {
            for (IdWrapper inner : wrappersOf(call)) {
                IdWrapper found = wrappedIdParameter(unit, md, call, inner);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * {@link #wrappedIdParameter(CompilationUnit, MethodDeclaration)} の、md の中の 1 つの呼び出し call と、call の id の
     * 渡し方 inner から決める、md の id の渡し方。決まらなければ null
     */
    private IdWrapper wrappedIdParameter(CompilationUnit unit, MethodDeclaration md, MethodCallExpr call, IdWrapper inner) {
        if (inner.index() >= call.getArguments().size()) {
            return null;
        }
        if (inner == IdWrapper.SESSION && foreignReceiver(unit, call)) {
            return null;
        }
        List<Expression> parts = new ArrayList<>();
        concatParts(call.getArgument(inner.index()), parts);
        // id を組み立てる自分のメソッド（statement(id) が namespace() + "." + id を返す）は、その式に置き換える
        if (parts.get(parts.size() - 1) instanceof MethodCallExpr helper) {
            List<Expression> inlined = inlineIdHelper(md, helper);
            if (inlined != null) {
                parts.remove(parts.size() - 1);
                parts.addAll(inlined);
            }
        }
        if (!(parts.get(parts.size() - 1) instanceof NameExpr n)) {
            return null;
        }
        int param = -1;
        for (int i = 0; i < md.getParameters().size(); i++) {
            if (md.getParameter(i).getNameAsString().equals(n.getNameAsString())
                    && Declarations.typeName(md.getParameter(i).getType()).equals("String")) {
                param = i;
            }
        }
        if (param < 0) {
            return null;
        }
        // 受け取った id の前に付けるもの。先頭は DAO のフィールドかメソッド（namespace）でもよい
        String head = null;
        boolean headIsMethod = false;
        StringBuilder tail = new StringBuilder();
        boolean unknown = false;
        for (int i = 0; i < parts.size() - 1 && !unknown; i++) {
            Expression part = parts.get(i);
            String value = constant(unit, part, call);
            if (value != null) {
                tail.append(value);
            } else if (i == 0 && ownMember(part) != null) {
                head = ownMember(part);
                headIsMethod = part instanceof MethodCallExpr;
            } else {
                unknown = true;
            }
        }
        if (unknown || inner.unknown()) {
            return IdWrapper.unknownAt(param);
        }
        if (inner.head() == null) {
            // SqlSession か、前に値の決まった文字列だけを付けるメソッドに渡す
            if (head != null && !inner.tail().isEmpty()) {
                return IdWrapper.unknownAt(param);
            }
            return new IdWrapper(param, head, headIsMethod, inner.tail() + tail, false);
        }
        if (head != null) {
            return IdWrapper.unknownAt(param);
        }
        boolean sameObject = call.getScope().isEmpty() || call.getScope().get() instanceof ThisExpr;
        if (sameObject) {
            // 同じ DAO の namespace + "." + id を使うメソッド（OrderDao の find(id) が list(id, p) を呼ぶなど）
            return new IdWrapper(param, inner.head(), inner.headIsMethod(), inner.tail() + tail, false);
        }
        // ほかの DAO のメソッドに渡す。その DAO の namespace が 1 つに決まれば、それを付けて渡すメソッドにする
        Set<String> heads = headValues(unit, call, inner);
        return heads.size() == 1
                ? new IdWrapper(param, null, false, heads.iterator().next() + inner.tail() + tail, false)
                : IdWrapper.unknownAt(param);
    }

    /**
     * 同じクラスの、受け取った文字列の前に何かを付けて返すだけのメソッドの呼び出し（statement(id)）なら、返す式の部品。
     * 最後の部品は呼び出しに渡した式（id）にする。そうでなければ null
     */
    private static List<Expression> inlineIdHelper(MethodDeclaration md, MethodCallExpr helper) {
        if (helper.getScope().isPresent() && !(helper.getScope().get() instanceof ThisExpr)) {
            return null;
        }
        TypeDeclaration<?> type = md.findAncestor(TypeDeclaration.class).orElse(null);
        if (type == null) {
            return null;
        }
        for (MethodDeclaration h : type.getMethodsByName(helper.getNameAsString())) {
            if (h.getParameters().size() != helper.getArguments().size() || h.getBody().isEmpty()
                    || h.getBody().get().getStatements().size() != 1
                    || !(h.getBody().get().getStatement(0) instanceof com.github.javaparser.ast.stmt.ReturnStmt r)
                    || r.getExpression().isEmpty()) {
                continue;
            }
            List<Expression> parts = new ArrayList<>();
            concatParts(r.getExpression().get(), parts);
            if (!(parts.get(parts.size() - 1) instanceof NameExpr last)) {
                return null;
            }
            for (int i = 0; i < h.getParameters().size(); i++) {
                if (h.getParameter(i).getNameAsString().equals(last.getNameAsString())) {
                    parts.set(parts.size() - 1, helper.getArgument(i));
                    return parts;
                }
            }
            return null;
        }
        return null;
    }

    /** MyBatis ではない、同じ名前のメソッド（update、delete など）を持つ型の接頭辞 */
    private static final List<String> FOREIGN_PACKAGES = List.of("org.springframework.jdbc.", "org.springframework.data.",
            "org.hibernate.", "javax.persistence.", "jakarta.persistence.", "java.", "javax.sql.");

    /**
     * SqlSession と同じ名前のメソッドの呼び出し（jdbcTemplate.update(sql)）の相手が、import から MyBatis ではない型
     * （JdbcTemplate、Hibernate の Session など）と分かるか
     */
    private boolean foreignReceiver(CompilationUnit unit, MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        String name = scope instanceof NameExpr n ? n.getNameAsString()
                : ownField(scope);
        if (name == null) {
            return false;
        }
        String declared = declarations.declaredType(call, name, false);
        if (VAR_UNKNOWN.equals(declared) && scope instanceof NameExpr) {
            declared = varType(name, call);
        }
        if (declared == null || declared.isEmpty() || declared.equals(VAR_UNKNOWN)) {
            return false;
        }
        String simple = declared.replaceAll("<.*", "");
        if (simple.contains(".")) {
            String full = simple;
            return FOREIGN_PACKAGES.stream().anyMatch(full::startsWith);
        }
        String in = Imports.of(unit).single(simple);
        return in != null && FOREIGN_PACKAGES.stream().anyMatch(in::startsWith);
    }

    /**
     * SqlSession の変数のメソッドに渡した文の id の値が決まらないか。条件演算子の片方の値だけが決まらないもの
     * （NS + (name != null ? name : "findAll")）も含める。id を引数で受け取って渡す共通の DAO のメソッド
     * （その呼び出し元で id を読む）の中の呼び出しは除く
     */
    private boolean undeterminedSessionId(CompilationUnit unit, MethodCallExpr call) {
        if (!SESSION_METHODS.contains(call.getNameAsString()) || call.getArguments().isEmpty()
                || !sessionReceiver(call)) {
            return false;
        }
        MethodDeclaration md = call.findAncestor(MethodDeclaration.class).orElse(null);
        if (md != null && md.findAncestor(TypeDeclaration.class).map(t -> idWrappers
                .getOrDefault(md.getNameAsString() + "/" + md.getParameters().size(), Map.of())
                .containsKey(ownerKey((TypeDeclaration<?>) t))).orElse(false)) {
            return false;
        }
        Expression arg = call.getArgument(0);
        if (statementIds(unit, arg, call).isEmpty()) {
            return true;
        }
        for (ConditionalExpr c : arg.findAll(ConditionalExpr.class)) {
            for (Expression branch : List.of(c.getThenExpr(), c.getElseExpr())) {
                boolean otherLiteral = branch instanceof com.github.javaparser.ast.expr.LiteralExpr
                        && !(branch instanceof StringLiteralExpr);
                if (!otherLiteral && statementIds(unit, branch, call).isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** SqlSessionDaoSupport などが SqlSession を返すメソッド */
    private static final Set<String> SESSION_GETTERS = Set.of("getSqlSession", "getSqlSessionTemplate");

    private static final Set<String> SESSION_TYPES = Set.of("SqlSession", "SqlSessionTemplate");

    /**
     * 呼び出しの相手が SqlSession（SqlSessionTemplate を含む）か。その型で宣言した変数のほか、factory.openSession() と、
     * その型を返すメソッドの呼び出しも調べる
     */
    private boolean sessionReceiver(MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        while (scope instanceof EnclosedExpr e) {
            scope = e.getInner();
        }
        if (scope instanceof MethodCallExpr m) {
            if (m.getArguments().isEmpty() && SESSION_GETTERS.contains(m.getNameAsString())) {
                return true;
            }
            String type = m.getNameAsString().equals("openSession") && m.getScope().isPresent() ? typeOf(m.getScope().get(), m) : null;
            return type != null && type.endsWith("SqlSessionFactory") || sessionType(typeOf(m, call));
        }
        String name = scope instanceof NameExpr n ? n.getNameAsString()
                : ownField(scope);
        if (name == null) {
            return false;
        }
        return sessionType(declarations.declaredType(call, name, false));
    }

    private static boolean sessionType(String type) {
        String simple = type == null ? "" : type.replaceAll("<.*", "");
        return SESSION_TYPES.contains(simple.substring(simple.lastIndexOf('.') + 1));
    }

    /** 文字列を + でつないだ式を、つないだ順の部品に分ける */
    private static void concatParts(Expression e, List<Expression> out) {
        if (e instanceof EnclosedExpr en) {
            concatParts(en.getInner(), out);
        } else if (e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS) {
            concatParts(b.getLeft(), out);
            concatParts(b.getRight(), out);
        } else if (!formatParts(e, out)) {
            out.add(e);
        }
    }

    /**
     * String.format("%s.%s", namespace, id) を、+ でつないだ式と同じ部品（namespace、"."、id）に分ける。
     * 書式が %s のほかの指定（%d など）を含むときは分けずに false を返す
     */
    private static boolean formatParts(Expression e, List<Expression> out) {
        if (!(e instanceof MethodCallExpr m) || !m.getNameAsString().equals("format") || m.getScope().isEmpty()
                || !Set.of("String", "java.lang.String").contains(m.getScope().get().toString())
                || m.getArguments().isEmpty()) {
            return false;
        }
        List<Expression> args = Formats.arguments(m);
        // String.format("") は部品が無い。分けずに式のまま扱う
        if (!(args.get(0) instanceof StringLiteralExpr f) || f.asString().isEmpty()) {
            return false;
        }
        List<Formats.Piece> pieces = Formats.parse(f.asString(), "\n");
        if (!pieces.stream().allMatch(p -> p.isText() ? !p.text().contains("%") : p.plain() && p.arg() + 1 < args.size())) {
            return false;
        }
        for (Formats.Piece p : pieces) {
            if (p.isText()) {
                out.add(new StringLiteralExpr(p.text()));
            } else {
                concatParts(args.get(p.arg() + 1), out);
            }
        }
        return true;
    }

    /** 自分のフィールド（namespace、this.namespace）か、引数の無い自分のメソッド（getNamespace()）の名前 */
    private static String ownMember(Expression e) {
        if (e instanceof NameExpr n) {
            return n.getNameAsString();
        }
        if (ownField(e) != null) {
            return ownField(e);
        }
        if (e instanceof MethodCallExpr m && m.getArguments().isEmpty()
                && (m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr)) {
            return m.getNameAsString();
        }
        return null;
    }

    /**
     * 式の値が決まる文字列なら、その値。文字列のリテラル、定数とそれらをつないだ式のほか、mapper の型の
     * {@code OrderMapper.class.getName()} も namespace の文字列にする。決まらなければ null
     */
    private String constant(CompilationUnit unit, Expression e, Node at) {
        if (e instanceof MethodCallExpr m && m.getArguments().isEmpty()
                && Set.of("getName", "getCanonicalName", "getTypeName").contains(m.getNameAsString())
                && m.getScope().isPresent() && m.getScope().get() instanceof com.github.javaparser.ast.expr.ClassExpr c) {
            Set<String> ns = namespaces(unit, Declarations.typeName(c.getType()));
            return ns.size() == 1 ? ns.iterator().next() : null;
        }
        if (e instanceof MethodCallExpr) {
            return null;
        }
        List<String> values = statementIds(unit, e, at);
        return values.size() == 1 ? values.get(0) : null;
    }

    /**
     * 共通の DAO のメソッドの呼び出し（orderDao.list("findByUser", p)）で、DAO が id の前に付ける namespace の値。
     * 呼び出す DAO の型から親クラスへたどり、フィールドの初期値、コンストラクターでフィールドに入れる値（子クラスが
     * super(session, "com.example.OrderMapper") で渡す値を含む）、メソッドが返す値を読む。決まらなければ空
     */
    private Set<String> headValues(CompilationUnit unit, MethodCallExpr call, IdWrapper w) {
        Cls receiver = receiverClass(unit, call);
        if (receiver == null) {
            return Set.of();
        }
        return memberValues(receiver, w.head(), w.headIsMethod(), null, 0);
    }

    /** DAO のメソッドを呼んだ式の、DAO の型の宣言。分からなければ null */
    private Cls receiverClass(CompilationUnit unit, MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        if (scope instanceof EnclosedExpr e) {
            scope = e.getInner();
        }
        if (scope == null || scope instanceof ThisExpr) {
            TypeDeclaration<?> own = call.findAncestor(TypeDeclaration.class).orElse(null);
            return own == null ? null : new Cls(unit, own);
        }
        String name = scope instanceof NameExpr n ? n.getNameAsString()
                : ownField(scope);
        if (name == null || name.isEmpty()) {
            return null;
        }
        String declared = declarations.declaredType(call, name, false);
        if (VAR_UNKNOWN.equals(declared) && scope instanceof NameExpr) {
            declared = varType(name, call);
        }
        String type = declared == null || declared.isEmpty() || declared.equals(VAR_UNKNOWN)
                // 親クラスで宣言したフィールドは見えないので、orderDao のような名前から型を推定する
                ? Character.toUpperCase(name.charAt(0)) + name.substring(1) : declared;
        return findClass(unit, type);
    }

    /** 型の名前から、読み込んだフォルダのクラスの宣言を探す */
    private Cls findClass(CompilationUnit unit, String type) {
        String written = type.replaceAll("<.*", "");
        String simple = written.substring(written.lastIndexOf('.') + 1);
        String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
        // import java.util.List のように、名指しの import がほかの型を指していれば、同じパッケージの同じ名前のクラスではない
        String imported = written.startsWith("java.") ? written : Imports.of(unit).single(simple);
        return sources.findType(simple, imported == null ? pkg : packageOfName(imported))
                .filter(l -> imported == null || l.type().getFullyQualifiedName().map(imported::equals).orElse(true))
                .map(l -> new Cls(l.unit(), l.type())).orElse(null);
    }

    /**
     * クラス c から親クラスへたどった、フィールドかメソッドの値。
     *
     * @param ctorArgs 子クラスが c のコンストラクターに super(...) で渡す値（コンストラクターごと、引数の位置ごと。
     *                 決まらない値は null）。c が呼び出した式の型そのもので、渡す値が分からなければ null
     */
    private Set<String> memberValues(Cls c, String name, boolean isMethod, List<List<String>> ctorArgs, int depth) {
        if (depth > 8) {
            return Set.of();
        }
        TypeDeclaration<?> t = c.type();
        if (isMethod) {
            for (MethodDeclaration md : t.getMethodsByName(name)) {
                if (!md.getParameters().isEmpty() || md.getBody().isEmpty()) {
                    continue;
                }
                List<com.github.javaparser.ast.stmt.ReturnStmt> returns =
                        md.findAll(com.github.javaparser.ast.stmt.ReturnStmt.class);
                if (returns.size() != 1 || returns.get(0).getExpression().isEmpty()) {
                    return Set.of();
                }
                Expression e = returns.get(0).getExpression().get();
                String value = constant(c.unit(), e, e);
                if (value != null) {
                    return Set.of(value);
                }
                String field = e instanceof MethodCallExpr ? null : ownMember(e);
                return field == null ? Set.of() : memberValues(c, field, false, ctorArgs, depth + 1);
            }
        } else if (t.getFieldByName(name).isPresent()) {
            Set<String> out = new LinkedHashSet<>();
            for (com.github.javaparser.ast.body.VariableDeclarator v : t.getFieldByName(name).get().getVariables()) {
                if (v.getNameAsString().equals(name) && v.getInitializer().isPresent()) {
                    String value = constant(c.unit(), v.getInitializer().get(), v);
                    return value == null ? Set.of() : Set.of(value);
                }
            }
            // コンストラクターで入れる値（this.namespace = namespace;）
            for (com.github.javaparser.ast.body.ConstructorDeclaration cd : t.getConstructors()) {
                for (com.github.javaparser.ast.expr.AssignExpr a
                        : cd.findAll(com.github.javaparser.ast.expr.AssignExpr.class)) {
                    String target = a.getTarget() instanceof NameExpr n ? n.getNameAsString()
                            : a.getTarget() instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr
                            ? f.getNameAsString() : null;
                    if (!name.equals(target)) {
                        continue;
                    }
                    // this.namespace = mapperClass.getName(); の mapperClass は、子クラスが super(OrderMapper.class) で渡す型
                    Expression value = a.getValue();
                    boolean className = value instanceof MethodCallExpr m && m.getArguments().isEmpty()
                            && Set.of("getName", "getCanonicalName", "getTypeName").contains(m.getNameAsString())
                            && m.getScope().isPresent();
                    int k = paramIndex(cd, className ? ((MethodCallExpr) value).getScope().get() : value);
                    if (k >= 0) {
                        for (List<String> args : ctorArgs == null ? List.<List<String>>of() : ctorArgs) {
                            String arg = k < args.size() ? args.get(k) : null;
                            if (arg != null && arg.startsWith(CLASS_ARG) == className) {
                                out.add(className ? arg.substring(CLASS_ARG.length()) : arg);
                            }
                        }
                    } else if (!className) {
                        String constant = constant(c.unit(), value, a);
                        if (constant != null) {
                            out.add(constant);
                        }
                    }
                }
            }
            return out;
        }
        // 親クラスへ。子クラスのコンストラクターが super(...) で渡す値を持っていく
        if (!(t instanceof ClassOrInterfaceDeclaration cd) || cd.isInterface() || cd.getExtendedTypes().isEmpty()) {
            return Set.of();
        }
        Cls parent = findClass(c.unit(), cd.getExtendedTypes(0).getNameWithScope());
        if (parent == null) {
            return Set.of();
        }
        List<List<String>> superArgs = new ArrayList<>();
        for (com.github.javaparser.ast.body.ConstructorDeclaration ctor : t.getConstructors()) {
            for (com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt sup
                    : ctor.findAll(com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt.class)) {
                if (sup.isThis()) {
                    continue;
                }
                List<List<String>> lists = new ArrayList<>();
                lists.add(new ArrayList<>());
                for (Expression arg : sup.getArguments()) {
                    int k = paramIndex(ctor, arg);
                    List<String> choices = new ArrayList<>();
                    if (k >= 0 && ctorArgs != null) {
                        for (List<String> args : ctorArgs) {
                            choices.add(k < args.size() ? args.get(k) : null);
                        }
                    } else if (k < 0) {
                        choices.add(ctorArgValue(c.unit(), arg, sup));
                    }
                    if (choices.isEmpty()) {
                        choices.add(null);
                    }
                    List<List<String>> next = new ArrayList<>();
                    for (List<String> l : lists) {
                        for (String ch : choices) {
                            if (next.size() < 50) {
                                List<String> copy = new ArrayList<>(l);
                                copy.add(ch);
                                next.add(copy);
                            }
                        }
                    }
                    lists = next;
                }
                superArgs.addAll(lists);
            }
        }
        return memberValues(parent, name, isMethod, superArgs, depth + 1);
    }

    /** 子クラスが super(...) で渡す型（OrderMapper.class）の印。値はそのあとの namespace */
    private static final String CLASS_ARG = "#class#";

    /** super(...) に渡す値。型（OrderMapper.class）は、その mapper の namespace に {@link #CLASS_ARG} を付けた値にする */
    private String ctorArgValue(CompilationUnit unit, Expression arg, Node at) {
        if (arg instanceof com.github.javaparser.ast.expr.ClassExpr c) {
            Set<String> ns = namespaces(unit, Declarations.typeName(c.getType()));
            return ns.size() == 1 ? CLASS_ARG + ns.iterator().next() : null;
        }
        String value = constant(unit, arg, at);
        return value == null || value.startsWith(CLASS_ARG) ? null : value;
    }

    /** 式がコンストラクターの引数そのものなら、その位置。そうでなければ -1 */
    private static int paramIndex(com.github.javaparser.ast.body.ConstructorDeclaration cd, Expression e) {
        if (e instanceof NameExpr n) {
            for (int i = 0; i < cd.getParameters().size(); i++) {
                if (cd.getParameter(i).getNameAsString().equals(n.getNameAsString())) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 文の id（namespace を省いた id や、途中までの namespace を付けた id）で終わる、すべての文 */
    private List<String> statementsEndingWith(String id) {
        List<String> out = new ArrayList<>();
        if (id.isEmpty()) {
            return out;
        }
        String suffix = id.startsWith(".") ? id : "." + id;
        for (Map.Entry<String, Set<String>> e : idsByNamespace.entrySet()) {
            for (String sid : e.getValue()) {
                String full = e.getKey() + "." + sid;
                if (full.endsWith(suffix)) {
                    out.add(full);
                }
            }
        }
        return out;
    }

    private void scan(Map<String, List<Caller>> out, Path file, String text) {
        Optional<CompilationUnit> unit;
        try {
            unit = sources.parseOnce(file);
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            return;
        }
        if (unit.isEmpty()) {
            return;
        }
        currentFile = file;
        sources.members().learn(file, unit.get());
        currentLines = text.split("\\r\\n|\\n|\\r", -1);
        declarations.clear();
        try {
            recordClasses(unit.get());
        } catch (RuntimeException e) {
            // クラスの情報が取れなくても、呼び出しは調べる
        }
        for (MethodCallExpr call : unit.get().findAll(MethodCallExpr.class)) {
            try {
                Map<String, String> found = targets(unit.get(), call);
                for (Map.Entry<String, String> t : found.entrySet()) {
                    Caller caller = callerAt(call);
                    addCaller(out, t.getKey(), t.getValue().isEmpty() ? caller : caller.withNote(t.getValue()));
                }
                if (found.isEmpty() && call.getScope().isPresent()) {
                    noteUnresolved(unit.get(), call.getScope().get(), call.getNameAsString(), call);
                }
                for (String fullId : reflectiveTargets(unit.get(), call)) {
                    addCaller(out, fullId, callerAt(call));
                }
                if (undeterminedSessionId(unit.get(), call)) {
                    undeterminedIds.add(callerAt(call));
                }
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                // 1 つの呼び出しで失敗しても、ほかの呼び出しは調べる
                noteFailed(call.getNameAsString(), call);
            }
        }
        // メソッド参照（ids.stream().map(userMapper::findById) や UserMapper::findById）
        for (MethodReferenceExpr ref : unit.get().findAll(MethodReferenceExpr.class)) {
            try {
                Collection<String> targets;
                if (ref.getScope() instanceof ThisExpr) {
                    // mapper インターフェースの default メソッドの this::selectMany（MyBatis Dynamic SQL の
                    // MyBatis3Utils.selectList(this::selectMany, ...) など）
                    String own = ref.findAncestor(TypeDeclaration.class)
                            .flatMap(t -> ((TypeDeclaration<?>) t).getFullyQualifiedName())
                            .map(n -> nestedByDotted.getOrDefault(n, n)).orElse(null);
                    targets = own != null && !commonDefaults.containsKey(own) && (idsByNamespace.containsKey(own)
                            || superOf.containsKey(own) || subsOf.containsKey(own))
                            ? callTargets(own, ref.getIdentifier()) : List.of();
                    if (targets.isEmpty() && libraryMappers.contains(own)
                            && !OBJECT_METHODS.contains(ref.getIdentifier())) {
                        String key = own + "#" + ref.getIdentifier();
                        Caller site = callerAt(ref);
                        libraryRefs.add(key);
                        libraryRefSites.add(site.relativePath() + ":" + site.line());
                        addCaller(unresolved, key, site);
                    }
                } else {
                    targets = mapperTargets(unit.get(), ref.getScope(), ref.getIdentifier(), ref);
                    DirectEntities.Found found = direct == null || !targets.isEmpty() ? null
                            : direct.find(unit.get(), ref, declarations.referenceArgumentType(ref));
                    if (found != null) {
                        targets = directTargets(found, ref);
                    } else if (targets.isEmpty()) {
                        noteUnresolved(unit.get(), ref.getScope(), ref.getIdentifier(), ref);
                    }
                }
                for (String fullId : targets) {
                    addCaller(out, fullId, callerAt(ref));
                }
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                // 1 つの参照で失敗しても、ほかの参照は調べる
                noteFailed(ref.getIdentifier(), ref);
            }
        }
    }

    /** ファイルのクラスの、親クラスの名前と、mapper の型のフィールドを記録する */
    private void recordClasses(CompilationUnit unit) {
        Imports imports = Imports.of(unit);
        for (TypeDeclaration<?> t : unit.findAll(TypeDeclaration.class)) {
            Optional<String> fqn = t.getFullyQualifiedName();
            if (fqn.isEmpty()) {
                continue;
            }
            String superName = t instanceof ClassOrInterfaceDeclaration c && !c.isInterface()
                    && c.getExtendedTypes().isNonEmpty() ? c.getExtendedTypes(0).getNameWithScope() : null;
            Map<String, String> fields = new HashMap<>();
            for (Map.Entry<String, String> f : Declarations.fields(t).entrySet()) {
                if (!f.getValue().isEmpty() && !f.getValue().equals(VAR_UNKNOWN)) {
                    Set<String> ns = namespaces(unit, f.getValue());
                    if (!ns.isEmpty()) {
                        fields.put(f.getKey(), ns.iterator().next());
                    }
                }
            }
            Map<String, String> methods = new HashMap<>();
            for (MethodDeclaration md : t.getMethods()) {
                if (md.getParameters().isEmpty()) {
                    Set<String> ns = namespaces(unit, Declarations.typeName(md.getType()));
                    if (!ns.isEmpty()) {
                        methods.putIfAbsent(md.getNameAsString(), ns.iterator().next());
                    }
                }
            }
            if (t instanceof RecordDeclaration) {
                // レコードの成分は、同じ名前のメソッドで取り出す
                fields.forEach(methods::putIfAbsent);
            }
            List<String> superArgs = new ArrayList<>();
            List<String> argNames = new ArrayList<>();
            List<String> typeParams = new ArrayList<>();
            if (t instanceof ClassOrInterfaceDeclaration c && !c.isInterface() && c.getExtendedTypes().isNonEmpty()) {
                for (Type arg : c.getExtendedTypes(0).getTypeArguments().orElse(new NodeList<>())) {
                    argNames.add(Declarations.typeName(arg));
                    Set<String> ns = namespaces(unit, Declarations.typeName(arg));
                    if (!ns.isEmpty()) {
                        superArgs.add(ns.iterator().next());
                    }
                }
            }
            List<String> bounds = new ArrayList<>();
            if (t instanceof ClassOrInterfaceDeclaration c) {
                for (com.github.javaparser.ast.type.TypeParameter tp : c.getTypeParameters()) {
                    typeParams.add(tp.getNameAsString());
                    bounds.add(tp.getTypeBound().isEmpty() ? "" : Declarations.typeName(tp.getTypeBound().get(0)));
                }
            }
            Map<String, Integer> typeVarFields = new HashMap<>();
            if (!typeParams.isEmpty()) {
                for (Map.Entry<String, String> f : Declarations.fields(t).entrySet()) {
                    int at = typeParams.indexOf(f.getValue());
                    if (at >= 0) {
                        typeVarFields.put(f.getKey(), at);
                    }
                }
            }
            classes.putIfAbsent(fqn.get(), new ClassInfo(imports, superName, fields, methods,
                    List.copyOf(superArgs), List.copyOf(argNames), List.copyOf(typeParams), List.copyOf(bounds),
                    typeVarFields));
            classesBySimple.computeIfAbsent(t.getNameAsString(), k -> new LinkedHashSet<>()).add(fqn.get());
        }
    }

    /**
     * mapper の名前が出てこない子クラスのファイルも調べる。親クラスで宣言した mapper のフィールドを使う呼び出しは、
     * 子クラスのファイルに mapper の名前が出てこない。子クラスの子クラスもたどれるように、見つからなくなるまで繰り返す
     */
    private void scanSubclasses(Map<String, List<Caller>> out, List<Path> candidates) {
        Set<Path> done = new HashSet<>();
        for (int round = 0; round < 5; round++) {
            Set<String> names = new LinkedHashSet<>();
            for (Map.Entry<String, ClassInfo> e : classes.entrySet()) {
                if (hasMapperFields(e.getKey(), 0)) {
                    names.add(e.getKey().substring(e.getKey().lastIndexOf('.') + 1));
                }
            }
            if (names.isEmpty()) {
                return;
            }
            Pattern extendsName = Pattern.compile("\\bextends\\s+(?:[\\w$]+\\.)*(?:"
                    + names.stream().map(Pattern::quote).collect(Collectors.joining("|")) + ")\\b");
            boolean found = false;
            for (Path file : candidates) {
                if (done.contains(file)) {
                    continue;
                }
                String text = sources.textOnce(file);
                if (extendsName.matcher(text).find()) {
                    done.add(file);
                    found = true;
                    scan(out, file, text);
                }
            }
            if (!found) {
                return;
            }
        }
    }

    private boolean hasMapperFields(String type, int depth) {
        ClassInfo info = classes.get(type);
        if (info == null || depth > 10) {
            return false;
        }
        return !info.mapperFields().isEmpty() || !info.mapperMethods().isEmpty()
                || !info.superArgNamespaces().isEmpty() || hasMapperFields(superOf(info), depth + 1);
    }

    /** 親クラスのパッケージ付きの名前。調べたクラスに無ければ null */
    private String superOf(ClassInfo info) {
        return info.superName() == null ? null : resolveClass(info.superName(), info.imports());
    }

    /**
     * ソースに書いた型の名前を、import とパッケージから、調べたクラスのパッケージ付きの名前にする。無ければ null。
     * import から決まらなくても、その単純名のクラスが 1 つだけなら、そのクラスとする。ただし、名指しの import が
     * ほかのクラスを指していれば null
     */
    private String resolveClass(String name, Imports imports) {
        if (classes.containsKey(name)) {
            return name;
        }
        String simple = name.substring(name.lastIndexOf('.') + 1);
        Set<String> candidates = classesBySimple.getOrDefault(simple, Set.of());
        String resolved = imports.resolve(simple, candidates::contains);
        if (resolved != null || imports.single(simple) != null) {
            return resolved;
        }
        return candidates.size() == 1 ? candidates.iterator().next() : null;
    }

    /** クラスか親クラスで宣言した、mapper の型のフィールドの namespace。無ければ null */
    private String inheritedField(String type, String field, int depth) {
        ClassInfo info = classes.get(type);
        if (info == null || depth > 10) {
            return null;
        }
        String ns = info.mapperFields().get(field);
        return ns != null ? ns : inheritedField(superOf(info), field, depth + 1);
    }

    /** クラスか親クラスで宣言した、引数の無い、mapper の型を返すメソッドの namespace。無ければ null */
    private String inheritedMethod(String type, String method, int depth) {
        ClassInfo info = classes.get(type);
        if (info == null || depth > 10) {
            return null;
        }
        String ns = info.mapperMethods().get(method);
        return ns != null ? ns : inheritedMethod(superOf(info), method, depth + 1);
    }

    /**
     * 宣言の見えない名前（親クラスのフィールド）か、宣言の見えない引数の無いメソッド（getBaseMapper()）の名前。
     * どちらでもなければ null
     */
    private String inheritedMapperName(Expression scope, Node at) {
        if (scope instanceof EnclosedExpr e) {
            return inheritedMapperName(e.getInner(), at);
        }
        if (scope instanceof MethodCallExpr m && m.getArguments().isEmpty()
                && (m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr)) {
            String type = typeOf(scope, at);
            return type == null || type.isEmpty() || type.equals(VAR_UNKNOWN) ? m.getNameAsString() : null;
        }
        return undeclaredName(scope, at);
    }

    /**
     * MyBatis-Plus の ServiceImpl&lt;UserMapper, User&gt; の baseMapper.selectById(id) のように、親クラスの型引数に書いた
     * ライブラリの mapper の、文の見つからないメソッドを呼ぶ所を記録する。子クラスがその名前のフィールドやメソッドを
     * 持っていれば除く
     */
    private void resolveLibraryPending() {
        for (Pending p : libraryPending) {
            for (String type : p.classes()) {
                if (inheritedField(type, p.member(), 0) != null || inheritedMethod(type, p.member(), 0) != null) {
                    break;
                }
                String ns = superArgNamespace(type, 0);
                if (ns != null) {
                    if (libraryMappers.contains(ns) && callTargets(ns, p.method()).isEmpty()) {
                        addCaller(unresolved, ns + "#" + p.method(), p.caller());
                    }
                    break;
                }
            }
        }
        libraryPending.clear();
    }

    /** 親クラスの型引数に書いた mapper が 1 つだけなら、その namespace。文があるかは見ない */
    private String superArgNamespace(String type, int depth) {
        ClassInfo info = classes.get(type);
        if (info == null || depth > 10) {
            return null;
        }
        if (info.superArgNamespaces().size() == 1) {
            return info.superArgNamespaces().get(0);
        }
        return superArgNamespace(superOf(info), depth + 1);
    }

    /**
     * 親クラスの型引数に書いた mapper（MyBatis-Plus の ServiceImpl&lt;UserMapper, User&gt; の UserMapper）。
     * 親クラスが型引数の型でフィールドや getter を宣言していて（baseMapper、getBaseMapper()）、親クラスのソースが
     * フォルダの外にあっても決められるように使う。型引数の mapper が 1 つだけで、method の文があるときだけ返す
     */
    private Set<String> superArgMapper(String type, String method, int depth) {
        ClassInfo info = classes.get(type);
        if (info == null || depth > 10) {
            return Set.of();
        }
        if (info.superArgNamespaces().size() == 1) {
            String ns = info.superArgNamespaces().get(0);
            return statementsOf(ns, method, 0).isEmpty() ? Set.of() : Set.of(ns);
        }
        return superArgMapper(superOf(info), method, depth + 1);
    }

    /**
     * 型がまだ決まらない式からの呼び出しを、すべてのクラスを調べたあとで決める。親クラスのフィールドかメソッドの型、
     * ほかのクラスのフィールドかメソッドの型、名前から推定した型、親クラスの型引数の mapper の順に探す
     */
    private void resolvePending(Map<String, List<Caller>> out) {
        for (Pending p : pending) {
            Set<String> namespaces = p.guessed();
            if (p.owner() != null) {
                String cls = resolveClass(p.owner(), p.imports());
                String ns = cls == null ? null
                        : p.viaMethod() ? inheritedMethod(cls, p.member(), 0) : inheritedField(cls, p.member(), 0);
                namespaces = ns == null ? Set.of() : Set.of(ns);
            } else {
                boolean found = false;
                for (String type : p.classes()) {
                    String ns = p.viaMethod() ? inheritedMethod(type, p.member(), 0) : inheritedField(type, p.member(), 0);
                    if (ns != null) {
                        namespaces = Set.of(ns);
                        found = true;
                        break;
                    }
                }
                for (int i = 0; !found && !p.typeName() && namespaces.isEmpty() && i < p.classes().size(); i++) {
                    namespaces = superArgMapper(p.classes().get(i), p.method(), 0);
                }
                for (int i = 0; !found && !p.typeName() && namespaces.isEmpty() && !p.viaMethod()
                        && i < p.classes().size(); i++) {
                    namespaces = typeVarField(p.classes().get(i), p.member());
                }
            }
            for (String ns : namespaces) {
                for (String fullId : callTargets(ns, p.method())) {
                    addCaller(out, fullId, p.caller());
                }
            }
        }
        pending.clear();
    }

    /** リフレクションでメソッドを探すメソッドの名前（dao.getClass().getMethod("insertList", List.class)） */
    private static final Set<String> REFLECT_METHODS = Set.of("getMethod", "getDeclaredMethod");

    /**
     * リフレクションで mapper のメソッドを探す呼び出し（{@code UserMapper.class.getMethod("insert", User.class)} や
     * {@code dao.getClass().getMethod("insertList", List.class)}）の呼び出し先の文。探したメソッドは、そのあとの
     * {@code invoke} で呼ぶものとする。{@code dao} が {@code Object} の型の引数なら、同じクラスの中でそのメソッドを
     * 呼んだ所で渡した値の型から mapper を決める。型が決まらなければ、型の決まらない呼び出しとして警告に出す
     */
    private Set<String> reflectiveTargets(CompilationUnit unit, MethodCallExpr call) {
        if (!REFLECT_METHODS.contains(call.getNameAsString()) || call.getArguments().isEmpty()
                || call.getScope().isEmpty()) {
            return Set.of();
        }
        String name = constant(unit, call.getArgument(0), call);
        if (name == null || !allIds.contains(name)) {
            return Set.of();
        }
        Set<String> types = new LinkedHashSet<>();
        Expression scope = call.getScope().get();
        if (scope instanceof com.github.javaparser.ast.expr.ClassExpr c) {
            types.add(Declarations.typeName(c.getType()));
        } else if (scope instanceof MethodCallExpr gc && gc.getNameAsString().equals("getClass")
                && gc.getArguments().isEmpty() && gc.getScope().isPresent()) {
            Expression target = gc.getScope().get();
            String type = typeOf(target, call);
            if (type != null && !type.isEmpty() && !type.equals(VAR_UNKNOWN) && !type.equals("Object")
                    && !type.equals("java.lang.Object")) {
                types.add(type);
            } else if (target instanceof NameExpr n) {
                types.addAll(argumentTypes(n.getNameAsString(), call));
            }
        } else {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String type : types) {
            for (String ns : namespaces(unit, typeVariableBound(type, call))) {
                result.addAll(callTargets(ns, name));
            }
        }
        // 型が決まって mapper でないもの（Controller.class.getMethod("update", ...)）は、文の呼び出しではない
        if (result.isEmpty() && types.isEmpty()) {
            untypedCalls.add(callerAt(call));
        }
        return result;
    }

    /**
     * メソッドの引数の名前 param に、同じクラスの中でそのメソッドを呼んだ所が渡した値の型。
     * 型の決まらない値を渡した所が 1 つでもあれば、すべての型は分からないので空
     */
    private Set<String> argumentTypes(String param, Node at) {
        MethodDeclaration md = at.findAncestor(MethodDeclaration.class).orElse(null);
        TypeDeclaration<?> owner = md == null ? null : md.findAncestor(TypeDeclaration.class).orElse(null);
        if (owner == null) {
            return Set.of();
        }
        int index = -1;
        for (int i = 0; i < md.getParameters().size(); i++) {
            if (md.getParameter(i).getNameAsString().equals(param)) {
                index = i;
            }
        }
        if (index < 0 || md.getParameter(index).isVarArgs()) {
            return Set.of();
        }
        Set<String> types = new LinkedHashSet<>();
        for (MethodCallExpr site : owner.findAll(MethodCallExpr.class)) {
            if (!site.getNameAsString().equals(md.getNameAsString())
                    || site.getArguments().size() != md.getParameters().size()
                    || site.getScope().isPresent() && !(site.getScope().get() instanceof ThisExpr)) {
                continue;
            }
            String type = typeOf(site.getArgument(index), site);
            if (type == null || type.isEmpty() || type.equals(VAR_UNKNOWN)) {
                return Set.of();
            }
            types.add(type);
        }
        return types;
    }

    /**
     * 呼び出しが呼ぶ文（namespace.id）から、確かな呼び出しなら空文字、呼ぶとは限らない呼び出しならその理由
     * （{@link Caller#NAMESPACE_UNKNOWN}）へ
     */
    private Map<String, String> targets(CompilationUnit unit, MethodCallExpr call) {
        Map<String, String> result = new LinkedHashMap<>();
        String method = call.getNameAsString();
        for (IdWrapper w : wrappersOf(call)) {
            if (w.index() >= call.getArguments().size()) {
                continue;
            }
            // 共通の DAO が id の前に付ける namespace。決まらなければ null
            List<String> prefixes = null;
            if (!w.unknown() && w.head() == null) {
                prefixes = List.of(w.tail());
            } else if (!w.unknown()) {
                Set<String> heads = headValues(unit, call, w);
                if (!heads.isEmpty()) {
                    prefixes = heads.stream().map(h -> h + w.tail()).toList();
                }
            }
            for (String id : statementIds(unit, call.getArgument(w.index()), call)) {
                if (prefixes == null) {
                    // namespace が分からないので、その id で終わる文をすべて候補にする（漏らさないため）
                    for (String fullId : statementsEndingWith(id)) {
                        result.putIfAbsent(fullId, Caller.NAMESPACE_UNKNOWN);
                    }
                    continue;
                }
                for (String prefix : prefixes) {
                    String full = prefix + id;
                    int dot = full.lastIndexOf('.');
                    if (dot > 0) {
                        Set<String> stmts = statementsOf(full.substring(0, dot), full.substring(dot + 1), 0);
                        stmts.forEach(f -> result.put(f, ""));
                        if (stmts.isEmpty() && DOTTED_ID.matcher(full).matches()
                                && (idsByNamespace.containsKey(full.substring(0, dot)) || sessionReceiver(call))) {
                            // 読み込んだ mapper に無い id か、読み込んでいない namespace（jar の中の mapper など）の id
                            addCaller(unresolved, full, callerAt(call));
                        }
                    } else if (namespacesById.getOrDefault(full, Set.of()).size() == 1) {
                        // MyBatis は、namespace を省いた id でも、その id の文が 1 つだけなら探せる（2 つ以上ならエラーにする）
                        result.put(namespacesById.get(full).iterator().next() + "." + full, "");
                    } else if (!namespacesById.containsKey(full) && BARE_ID.matcher(full).matches() && sessionReceiver(call)) {
                        addCaller(unresolved, full, callerAt(call));
                    }
                }
            }
        }
        if (call.getScope().isPresent() && !(call.getScope().get() instanceof ThisExpr)) {
            mapperTargets(unit, call.getScope().get(), method, call).forEach(f -> result.put(f, ""));
        } else {
            // mapper インターフェースの default メソッドから、同じ mapper の文を呼ぶ（update(m) や this.insert(m)）
            String own = call.findAncestor(TypeDeclaration.class)
                    .flatMap(t -> ((TypeDeclaration<?>) t).getFullyQualifiedName())
                    .map(n -> nestedByDotted.getOrDefault(n, n)).orElse(null);
            // 共通の mapper インターフェースの default メソッドの中の呼び出しは、default メソッドを呼んだ所の呼び出し元にする
            if (own != null && !commonDefaults.containsKey(own)
                    && (idsByNamespace.containsKey(own) || superOf.containsKey(own) || subsOf.containsKey(own))) {
                callTargets(own, method).forEach(f -> result.put(f, ""));
            }
        }
        if (!serviceImpls.isEmpty() && (MybatisPlusMethods.SERVICE_METHODS.containsKey(method)
                || MybatisPlusMethods.SERVICE_CHAINS.contains(method))) {
            serviceTargets(unit, call, result);
        }
        if (result.isEmpty() && call.getScope().isPresent()) {
            chainTargets(unit, call, result);
        }
        if (result.isEmpty() && direct != null) {
            DirectEntities.Found found = direct.find(unit, call, e -> typeOf(e, call), declarations);
            if (found != null) {
                directTargets(found, call).forEach(f -> result.put(f, ""));
            }
        }
        return result;
    }

    /** Db と ActiveRecord の呼び出しが実行する文。エンティティか文が分からなければ、SQL の見つからない呼び出しにする */
    private Set<String> directTargets(DirectEntities.Found found, Node at) {
        Set<String> out = new LinkedHashSet<>();
        for (String ns : found.entities()) {
            found.methods().forEach(m -> out.addAll(callTargets(ns, m)));
        }
        // 共通の mapper の default メソッドの中の Db.saveBatch(list) は、default メソッドを呼んだ所の呼び出し元にする
        boolean common = at.findAncestor(TypeDeclaration.class).flatMap(t -> ((TypeDeclaration<?>) t).getFullyQualifiedName())
                .filter(commonDefaults::containsKey).isPresent();
        if (out.isEmpty() && !common) {
            addCaller(unresolved, found.label(), callerAt(at));
        }
        return out;
    }

    /**
     * MyBatis-Plus のサービスの型の変数か、サービスのクラスの中から、サービスが受け継ぐメソッドを呼んだ所を、実装の
     * クラスの mapper の文の呼び出し元にする（userService.getById(id) は UserMapper.selectById）。文の無いものと、
     * lambdaQuery() のように続けて呼ぶメソッドで文が決まるものは、SQL の見つからない呼び出しにする
     */
    private void serviceTargets(CompilationUnit unit, MethodCallExpr call, Map<String, String> result) {
        Expression scope = call.getScope().orElse(null);
        String service;
        if (scope == null || scope instanceof ThisExpr || isSuper(scope)) {
            service = call.findAncestor(TypeDeclaration.class)
                    .flatMap(t -> ((TypeDeclaration<?>) t).getFullyQualifiedName())
                    .filter(serviceImpls::containsKey).orElse(null);
        } else {
            List<Expression> alternatives = Declarations.alternatives(scope);
            if (alternatives.size() > 1) {
                // (admin ? adminService : userService).find() は、どちらのサービスの呼び出しでもあるとする
                for (Expression alternative : alternatives) {
                    String s = serviceType(unit, alternative, call);
                    if (s != null) {
                        serviceTargets(unit, call, s, result);
                    } else {
                        noteBareService(alternative, call);
                    }
                }
                return;
            }
            service = serviceType(unit, scope, call);
        }
        if (service == null) {
            if (scope != null) {
                noteBareService(scope, call);
            }
            return;
        }
        serviceTargets(unit, call, service, result);
    }

    /** IService&lt;User&gt; 型の変数から呼ぶところは、どのサービスか決まらないので、型の決まらない呼び出しとして記録する */
    private void noteBareService(Expression scope, MethodCallExpr call) {
        if (MybatisPlusMethods.SERVICE_METHODS.containsKey(call.getNameAsString()) && !stubbedByMock(call)) {
            String type = typeOf(scope, call);
            if (type != null && type.replaceAll("<.*", "").matches("(?:com\\.baomidou\\..*\\.)?(?:IService|ServiceImpl)")
                    && !untypedCalls.contains(callerAt(call))) {
                untypedCalls.add(callerAt(call));
            }
        }
    }

    private void serviceTargets(CompilationUnit unit, MethodCallExpr call, String service, Map<String, String> result) {
        String method = call.getNameAsString();
        int args = call.getArguments().size();
        if (MybatisPlusMethods.SERVICE_CHAINS.contains(method)
                && (args == 0 || !MybatisPlusMethods.SERVICE_METHODS.containsKey(method))) {
            boolean own = serviceImpls.get(service).keySet().stream()
                    .anyMatch(c -> overrides(c, method + "/" + args, 0));
            // 続けて list() などを呼んでいれば、そこで文を決める（chainTargets）
            if (!own && !endsChain(call)) {
                addCaller(unresolved, service + "#" + method, callerAt(call));
            }
            return;
        }
        for (Map.Entry<String, List<String>> e : serviceCalls(service, method, args).entrySet()) {
            Set<String> found = new LinkedHashSet<>();
            for (String mapperMethod : e.getValue()) {
                found.addAll(callTargets(e.getKey(), mapperMethod));
            }
            found.forEach(f -> result.put(f, ""));
            if (found.isEmpty()) {
                addCaller(unresolved, e.getKey() + "#" + e.getValue().get(0), callerAt(call));
            }
        }
    }

    /**
     * Wrapper を組み立ててから文を実行する呼び出し（userService.lambdaQuery().eq(...).list()、
     * ChainWrappers.lambdaQueryChain(userMapper).list()、new LambdaQueryChainWrapper&lt;&gt;(userMapper).one()、
     * mapper の default メソッドが返す自前の XxxChainWrapper の exists() など）の最後のメソッドを、
     * 組み立てを始めたサービスか mapper の文の呼び出し元にする。文の見つからないものは SQL の見つからない呼び出しにする
     */
    private void chainTargets(CompilationUnit unit, MethodCallExpr call, Map<String, String> result) {
        if (!MybatisPlusMethods.CHAIN_ENDS.containsKey(call.getNameAsString())
                && !ownChainEnds().contains(call.getNameAsString())) {
            return;
        }
        ChainStart start = chainStart(unit, call.getScope().get(), call, 0);
        if (start == null) {
            return;
        }
        List<String> mapperMethods = chainMapperMethods(start.wrapper(), call.getNameAsString(),
                call.getArguments().size());
        if (mapperMethods.isEmpty()) {
            return;
        }
        for (String ns : start.namespaces()) {
            Set<String> found = new LinkedHashSet<>();
            for (String mapperMethod : mapperMethods) {
                found.addAll(callTargets(ns, mapperMethod));
            }
            found.forEach(f -> result.put(f, ""));
            if (found.isEmpty()) {
                addCaller(unresolved, ns + "#" + mapperMethods.get(0), callerAt(call));
            }
        }
    }

    /**
     * Wrapper を組み立て始めた所。namespaces はその mapper の namespace、wrapper は組み立てるクラスの単純名
     * （MyBatis-Plus のクラスなら null）
     */
    private record ChainStart(Set<String> namespaces, String wrapper) {
    }

    /**
     * 式が、Wrapper を組み立て始めた所から続けて条件を足した式なら、組み立て始めた所。違えば null。
     * ローカル変数に入れた Wrapper は、その変数の初期値からたどる
     */
    private ChainStart chainStart(CompilationUnit unit, Expression e, Node at, int depth) {
        if (depth > 80) {
            return null;
        }
        if (e instanceof EnclosedExpr en) {
            return chainStart(unit, en.getInner(), at, depth + 1);
        }
        if (e instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o) {
            String name = o.getType().getNameAsString();
            if (!name.endsWith(MybatisPlusMethods.CHAIN_WRAPPER_SUFFIX) || o.getArguments().isEmpty()) {
                return null;
            }
            Set<String> ns = mapperNamespaces(unit, o.getArgument(0), at);
            return ns.isEmpty() ? null : new ChainStart(ns, ownChainWrapper(name) ? name : null);
        }
        if (e instanceof NameExpr n) {
            com.github.javaparser.ast.body.VariableDeclarator v = localVariable(n.getNameAsString(), at);
            if (v == null || v.getInitializer().isEmpty() || !(v.getType().isVarType()
                    || v.getType() instanceof ClassOrInterfaceType c
                    && c.getNameAsString().endsWith(MybatisPlusMethods.CHAIN_WRAPPER_SUFFIX))) {
                return null;
            }
            return chainStart(unit, v.getInitializer().get(), at, depth + 1);
        }
        if (!(e instanceof MethodCallExpr m)) {
            return null;
        }
        String name = m.getNameAsString();
        Expression scope = m.getScope().orElse(null);
        if (MybatisPlusMethods.CHAIN_FACTORIES.contains(name) && m.getArguments().size() == 1
                && isChainWrappers(scope)) {
            Set<String> ns = mapperNamespaces(unit, m.getArgument(0), at);
            return ns.isEmpty() ? null : new ChainStart(ns, null);
        }
        if (MybatisPlusMethods.SERVICE_CHAINS.contains(name) && m.getArguments().isEmpty() && !serviceImpls.isEmpty()) {
            String service = scope == null || scope instanceof ThisExpr || isSuper(scope)
                    ? at.findAncestor(TypeDeclaration.class)
                            .flatMap(t -> ((TypeDeclaration<?>) t).getFullyQualifiedName())
                            .filter(serviceImpls::containsKey).orElse(null)
                    : serviceType(unit, scope, at);
            if (service != null) {
                Set<String> ns = new LinkedHashSet<>();
                serviceImpls.get(service).values().forEach(ns::addAll);
                return ns.isEmpty() ? null : new ChainStart(ns, null);
            }
        }
        if (scope == null || scope instanceof ThisExpr) {
            return null;
        }
        Set<String> entityNamespaces = direct == null ? Set.of() : direct.chainStart(unit, m, x -> typeOf(x, at), declarations);
        if (!entityNamespaces.isEmpty()) {
            return new ChainStart(entityNamespaces, null);
        }
        if (commonDefaultNames.contains(name)) {
            // userMapper.lambda() のように、共通の mapper の default メソッドが組み立てるクラスを返す
            Set<String> ns = mapperNamespaces(unit, scope, at);
            for (String n : ns) {
                for (MethodDeclaration d : commonDefaultsOf(n, name)) {
                    String type = d.getType() instanceof ClassOrInterfaceType c ? c.getNameAsString() : "";
                    if (type.endsWith(MybatisPlusMethods.CHAIN_WRAPPER_SUFFIX)) {
                        return new ChainStart(ns, ownChainWrapper(type) ? type : null);
                    }
                }
            }
        }
        return chainStart(unit, scope, at, depth + 1);
    }

    /** 式の型が mapper なら、その namespace */
    private Set<String> mapperNamespaces(CompilationUnit unit, Expression e, Node at) {
        String type = typeOf(e, at);
        if (type == null || type.isEmpty() || type.equals(VAR_UNKNOWN)) {
            return Set.of();
        }
        Set<String> ns = new LinkedHashSet<>(namespaces(unit, typeVariableBound(type, at)));
        ns.removeIf(n -> !idsByNamespace.containsKey(n) && !superOf.containsKey(n) && !subsOf.containsKey(n));
        return ns;
    }

    /** 式が ChainWrappers のクラスか */
    private static boolean isChainWrappers(Expression scope) {
        if (scope instanceof FieldAccessExpr f) {
            return f.toString().equals(MybatisPlusMethods.CHAIN_WRAPPERS_CLASS);
        }
        if (!(scope instanceof NameExpr n) || !n.getNameAsString().equals("ChainWrappers")) {
            return false;
        }
        return scope.findCompilationUnit().map(u -> Imports.of(u)
                .resolve("ChainWrappers", MybatisPlusMethods.CHAIN_WRAPPERS_CLASS::equals)).isPresent();
    }

    /** at を含むメソッドか、ラムダの外のメソッドで宣言したローカル変数。無ければ null */
    private static com.github.javaparser.ast.body.VariableDeclarator localVariable(String name, Node at) {
        Optional<CallableDeclaration> callable = at.findAncestor(CallableDeclaration.class);
        if (callable.isEmpty()) {
            return null;
        }
        com.github.javaparser.ast.body.VariableDeclarator found = null;
        for (com.github.javaparser.ast.body.VariableDeclarator v
                : callable.get().findAll(com.github.javaparser.ast.body.VariableDeclarator.class)) {
            if (v.getNameAsString().equals(name)
                    && v.getParentNode().filter(p -> !(p instanceof com.github.javaparser.ast.body.FieldDeclaration))
                    .isPresent()) {
                if (found != null) {
                    // 同じ名前の変数が 2 つあれば、どちらか決めない
                    return null;
                }
                found = v;
            }
        }
        return found;
    }

    /** 組み立てるクラスが読み込んだフォルダに書いたクラスか */
    private boolean ownChainWrapper(String simpleName) {
        return ownChainWrappers.contains(simpleName) && sources.findType(simpleName, null).isPresent();
    }

    /** 読み込んだフォルダに書いた、名前が ChainWrapper で終わるクラスのメソッドの名前 */
    private Set<String> ownChainEnds() {
        if (ownChainEnds == null) {
            ownChainEnds = new HashSet<>();
            for (String name : ownChainWrappers) {
                sources.findType(name, null).ifPresent(t -> t.type().getMethods()
                        .forEach(m -> ownChainEnds.add(m.getNameAsString())));
            }
        }
        return ownChainEnds;
    }

    /**
     * 組み立てるクラスの最後に呼んだメソッド（end）が、mapper で実行するメソッドの名前。MyBatis-Plus のクラス（wrapper が null）は
     * {@link MybatisPlusMethods#CHAIN_ENDS} から、自前のクラスはそのメソッドの中で mapper のフィールドから呼ぶメソッド
     * （crudMapper.selectList(this) の selectList）から決める
     */
    private List<String> chainMapperMethods(String wrapper, String end, int args) {
        if (wrapper == null) {
            return MybatisPlusMethods.CHAIN_ENDS.getOrDefault(end, List.of());
        }
        Optional<JavaSources.TypeLocation> type = sources.findType(wrapper, null);
        if (type.isEmpty()) {
            return List.of();
        }
        Set<String> fields = new HashSet<>();
        for (com.github.javaparser.ast.body.FieldDeclaration f : type.get().type().getFields()) {
            // mapper の型のフィールドだけを見る（BaseMapperPlus<T, V> crudMapper）
            String fieldType = f.getElementType() instanceof ClassOrInterfaceType c ? c.getNameAsString() : "";
            if (namespacesBySimple.containsKey(fieldType) || fieldType.endsWith("Mapper")) {
                f.getVariables().forEach(v -> fields.add(v.getNameAsString()));
            }
        }
        Set<String> out = new LinkedHashSet<>();
        collectWrapperCalls(type.get().type(), end, args, fields, out, new HashSet<>());
        return new ArrayList<>(out);
    }

    /** 自前の組み立てるクラスの method の中で、フィールドの mapper から呼ぶメソッドの名前を集める。自分のメソッドは中も見る */
    private static void collectWrapperCalls(TypeDeclaration<?> type, String method, int args, Set<String> fields,
                                            Set<String> out, Set<String> seen) {
        if (seen.size() > 20 || !seen.add(method + "/" + args)) {
            return;
        }
        for (MethodDeclaration m : type.getMethodsByName(method)) {
            if (args >= 0 && m.getParameters().size() != args
                    && m.getParameters().stream().noneMatch(p -> p.isVarArgs())) {
                continue;
            }
            for (MethodCallExpr inner : m.findAll(MethodCallExpr.class)) {
                Expression scope = inner.getScope().orElse(null);
                String field = scope instanceof NameExpr n ? n.getNameAsString()
                        : scope instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr ? f.getNameAsString()
                        : null;
                if (field != null && fields.contains(field)) {
                    out.add(inner.getNameAsString());
                } else if (scope == null || scope instanceof ThisExpr) {
                    collectWrapperCalls(type, inner.getNameAsString(), -1, fields, out, seen);
                }
            }
        }
    }

    /**
     * サービスの lambdaQuery() などから続けて呼ぶ式の最後が、文を実行するメソッド（list() など）か。
     * ローカル変数に入れたときは、その変数から文を実行するメソッドを呼んでいるか
     */
    private static boolean endsChain(MethodCallExpr start) {
        Node top = start;
        while (top.getParentNode().orElse(null) instanceof MethodCallExpr p && p.getScope().isPresent()
                && p.getScope().get() == top) {
            top = p;
        }
        if (top != start && MybatisPlusMethods.CHAIN_ENDS.containsKey(((MethodCallExpr) top).getNameAsString())) {
            return true;
        }
        if (!(top.getParentNode().orElse(null) instanceof com.github.javaparser.ast.body.VariableDeclarator v)) {
            return false;
        }
        String name = v.getNameAsString();
        return start.findAncestor(CallableDeclaration.class).map(c -> c.findAll(MethodCallExpr.class).stream()
                .anyMatch(m -> MybatisPlusMethods.CHAIN_ENDS.containsKey(m.getNameAsString())
                        && innermostScope(m) instanceof NameExpr n && n.getNameAsString().equals(name)))
                .orElse(false);
    }

    /** a.b().c().d() の a */
    private static Expression innermostScope(MethodCallExpr call) {
        Expression e = call.getScope().orElse(null);
        while (e instanceof MethodCallExpr m && m.getScope().isPresent()) {
            e = m.getScope().get();
        }
        return e;
    }

    /**
     * SqlSession のメソッドに渡した文の id の候補。文字列のリテラルのほか、定数やローカル変数を + でつないだ式と、
     * String.format などで組み立てる式も評価する。
     * 条件演算子は両方の値を候補にする。値の分からない部分（メソッドの引数など）を含む式は、候補にしない
     */
    private List<String> statementIds(CompilationUnit unit, Expression arg, Node at) {
        return statementIds(evaluator, unit, arg, at);
    }

    /** {@link #statementIds(CompilationUnit, Expression, Node)} の本体。値をたどる処理（VariableTracer）からも使う */
    static List<String> statementIds(ExprEvaluator evaluator, CompilationUnit unit, Expression arg, Node at) {
        if (arg instanceof StringLiteralExpr s) {
            return List.of(s.asString());
        }
        if (arg instanceof EnclosedExpr e) {
            return statementIds(evaluator, unit, e.getInner(), at);
        }
        if (arg instanceof ConditionalExpr c) {
            List<String> both = new ArrayList<>(statementIds(evaluator, unit, c.getThenExpr(), at));
            both.addAll(statementIds(evaluator, unit, c.getElseExpr(), at));
            return both;
        }
        // 一部を条件演算子で選ぶ id（NS + (admin ? "findAll" : "findMine")）は、左と右の値の組み合わせのすべて
        if (arg instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS
                && b.findFirst(ConditionalExpr.class).isPresent()) {
            List<String> left = statementIds(evaluator, unit, b.getLeft(), at);
            List<String> right = left.isEmpty() ? List.of() : statementIds(evaluator, unit, b.getRight(), at);
            List<String> out = new ArrayList<>();
            for (String l : left) {
                for (String r : right) {
                    if (out.size() < MAX_ID_CANDIDATES) {
                        out.add(l + r);
                    }
                }
            }
            return out;
        }
        // String.format("%s.find", NS) や String.join(".", NS, "find")、StringBuilder の toString() も評価する
        if (!(arg instanceof BinaryExpr || arg instanceof NameExpr || arg instanceof FieldAccessExpr
                || arg instanceof MethodCallExpr)) {
            return List.of();
        }
        TypeDeclaration<?> type = at.findAncestor(TypeDeclaration.class).orElse(null);
        evaluator.takeGuessed();
        evaluator.takeBranched();
        List<String> values;
        try {
            // flag ? NS + ".a" : NS + ".b" は、両方の id を候補にする
            ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, type, ExprEvaluator.callableOf(at));
            values = evaluator.eachIfBranch(() -> evaluator.eval(arg, ctx));
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            evaluator.takeGuessed();
            evaluator.takeBranched();
            return List.of();
        }
        boolean guessed = evaluator.takeGuessed();
        boolean branched = evaluator.takeBranched();
        return guessed || branched ? List.of() : values;
    }

    /** scope の式の型が mapper なら、method の名前の文（namespace.id）。 */
    private Set<String> mapperTargets(CompilationUnit unit, Expression scope, String method, Node at) {
        if (!allIds.contains(method) && !commonDefaultNames.contains(method)) {
            return Set.of();
        }
        // (admin ? adminMapper : userMapper).find() と switch 式は、値になりうるすべての式の型の文にする
        List<Expression> alternatives = Declarations.alternatives(scope);
        if (alternatives.size() > 1) {
            Set<String> all = new LinkedHashSet<>();
            for (Expression alternative : alternatives) {
                all.addAll(mapperTargets(unit, alternative, method, at));
            }
            return all;
        }
        // 宣言の見つからない名前は、親クラスのフィールドかもしれないので、すべてのファイルを調べてから決める
        String undeclared = undeclaredName(scope, at);
        if (undeclared != null) {
            // ServiceImpl の baseMapper は、名前から BaseMapper の型と推定すると、BaseMapper を継承したすべての
            // mapper になるので推定しない。親クラスの型引数の mapper から決める
            String guess = BASE_MAPPER_NAMES.contains(undeclared) ? null : guessFromName(undeclared);
            pending.add(new Pending(callerAt(at), enclosingClasses(at), undeclared, false, method,
                    guess == null ? Set.of() : namespaces(unit, guess), null, Imports.NONE,
                    guess == null && isTypeName(unit, undeclared)));
            return Set.of();
        }
        String type = typeOf(scope, at);
        if (type == null || type.isEmpty()) {
            Pending member = memberPending(unit, scope, method, at);
            if (member != null) {
                pending.add(member);
            }
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String t : returnTypeCandidates(scope, type, at)) {
            for (String ns : namespaces(unit, typeVariableBound(t, at))) {
                result.addAll(callTargets(ns, method));
            }
        }
        if (result.isEmpty()) {
            TypeVariableCall tv = typeVariableCall(unit, type, method, at);
            if (tv != null) {
                typeVariableCalls.add(tv);
            }
        }
        return result;
    }

    /**
     * 型の分からない式が、フィールドかメソッドの mapper なら、すべてのクラスを調べたあとで決める呼び出しにする。
     * 親クラスのメソッド（getBaseMapper()）と、ほかのオブジェクトのフィールドやメソッド（holder.userMapper、
     * deps.userMapper()）。それ以外は null
     */
    private Pending memberPending(CompilationUnit unit, Expression scope, String method, Node at) {
        if (scope instanceof EnclosedExpr e) {
            return memberPending(unit, e.getInner(), method, at);
        }
        Imports imports = Imports.of(unit);
        if (scope instanceof MethodCallExpr m && m.getArguments().isEmpty()) {
            if (m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr || isSuper(m.getScope().get())) {
                return new Pending(callerAt(at), enclosingClasses(at), m.getNameAsString(), true, method, Set.of(),
                        null, imports);
            }
            String owner = ownerType(m.getScope().get(), at);
            return owner == null || owner.isEmpty() ? null : new Pending(callerAt(at), List.of(), m.getNameAsString(),
                    true, method, Set.of(), owner, imports);
        }
        if (scope instanceof FieldAccessExpr f && !(f.getScope() instanceof ThisExpr) && ownField(f) == null) {
            String owner = ownerType(f.getScope(), at);
            return owner == null || owner.isEmpty() ? null : new Pending(callerAt(at), List.of(), f.getNameAsString(),
                    false, method, Set.of(), owner, imports);
        }
        return null;
    }

    /**
     * フィールドやメソッドを持つ側の式の型の名前。変数ならその型、宣言の無い大文字で始まる名前なら、static の
     * フィールドやメソッドを持つクラスの名前（Mappers.user() の Mappers）とする
     */
    private String ownerType(Expression owner, Node at) {
        String type = typeOf(owner, at);
        if ((type == null || type.isEmpty()) && owner instanceof NameExpr n
                && (Character.isUpperCase(n.getNameAsString().charAt(0)) || isTypeName(at, n.getNameAsString()))
                && declarations.declaredType(at, n.getNameAsString(), false) == null) {
            return n.getNameAsString();
        }
        return type;
    }

    /** 式の型の名前（単純名か、パッケージ付きの名前）。分からなければ null。 */
    private String typeOf(Expression scope, Node at) {
        if (scope instanceof EnclosedExpr e) {
            return typeOf(e.getInner(), at);
        }
        if (scope instanceof ThisExpr t && t.getTypeName().isEmpty()) {
            // SpringUtils.getAopProxy(this) の this は、書いたクラスの型
            return at.findAncestor(TypeDeclaration.class).map(d -> ((TypeDeclaration<?>) d).getNameAsString())
                    .orElse(null);
        }
        if (scope instanceof TypeExpr t) {
            // itemMapper::findById の itemMapper も、構文の上では型の名前として読まれるので、まず変数として探す
            if (t.getType() instanceof ClassOrInterfaceType c && c.getScope().isEmpty()) {
                String name = c.getNameAsString();
                String declared = declarations.declaredType(at, name, false);
                if (declared != null && !declared.equals(VAR_UNKNOWN)) {
                    return declared;
                }
                String initialized = VAR_UNKNOWN.equals(declared) ? varType(name, at) : null;
                if (initialized != null) {
                    return initialized;
                }
                if (declared == null && namespacesBySimple.containsKey(name)) {
                    return name;
                }
                return guessFromName(name);
            }
            return Declarations.typeName(t.getType());
        }
        if (scope instanceof NameExpr n) {
            String declared = declarations.declaredType(at, n.getNameAsString(), false);
            if (declared != null && !declared.equals(VAR_UNKNOWN)) {
                return declared;
            }
            String initialized = VAR_UNKNOWN.equals(declared) ? varType(n.getNameAsString(), at) : null;
            if (initialized != null) {
                return initialized;
            }
            // 親クラスで宣言したフィールドは見えないので、userMapper のような名前から型を推定する
            return guessFromName(n.getNameAsString());
        }
        if (ownField(scope) != null) {
            String declared = declarations.declaredType(at, ownField(scope), true);
            return declared != null && !declared.equals(VAR_UNKNOWN) ? declared : guessFromName(ownField(scope));
        }
        if (scope instanceof ConditionalExpr c) {
            // (admin ? adminMapper : userMapper).find() は、型の分かる方の型にする。文の呼び出し元は mapperTargets で
            // 両方の型から探す
            String then = typeOf(c.getThenExpr(), at);
            return then != null && !then.isEmpty() ? then : typeOf(c.getElseExpr(), at);
        }
        if (scope instanceof com.github.javaparser.ast.expr.ArrayAccessExpr a) {
            return declarations.arrayElementTypeName(a);
        }
        if (scope instanceof MethodCallExpr helper && declarations.typedArgument(helper) != null) {
            // Beans.proxy(userMapper).find() は、渡した userMapper の型
            return typeOf(declarations.typedArgument(helper), at);
        }
        String value = declarations.valueType(scope);
        // getMapper(UserMapper.class) は、同じクラスに <T> T getMapper(Class<T>) を書いていても引数の型にする
        if (value == null && scope instanceof MethodCallExpr m
                && (m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr)) {
            List<String> own = declarations.returnTypeNames(m);
            return own.isEmpty() ? ownReturnType(m, at) : own.get(0);
        }
        if (value == null && scope instanceof MethodCallExpr m) {
            // List<UserMapper> mappers の mappers.get(0)
            String element = declarations.elementTypeName(m);
            if (element != null && !element.isEmpty()) {
                return element;
            }
            // Bootstrap.getInstance().getLogMapper().find() の getLogMapper() のような、ほかのクラスのメソッドの戻り値。
            // 受け継いだメソッドと、型引数で決まる戻り値（Result<UserMapper> の getData()）も決める
            List<String> names = declarations.returnTypeNames(m);
            String returned = names.isEmpty() ? otherReturnType(m, at) : names.get(0);
            return returned != null ? returned : element;
        }
        // var x = holder.mapper; の holder.mapper など
        return value != null ? value : declarations.expressionTypeName(scope);
    }

    /** var m = holder.mapper(); の m のような、型を書かずに宣言した変数の初期値の式の型。分からなければ null */
    private String varType(String name, Node at) {
        Expression init = declarations.varInitializer(at, name);
        String type = init == null ? null : typeOf(init, init);
        return type == null || type.isEmpty() || type.equals(VAR_UNKNOWN) ? null : type;
    }

    /**
     * holder.getUserMapper() や Bootstrap.getInstance().getUserMapper() のように、ほかのクラスで宣言したメソッドの
     * 戻り値の型。呼び出した式の型のクラスから、名前と引数の数の合うメソッドを探す。戻り値の型が mapper なら、
     * そのメソッドを書いたファイルの import とパッケージから namespace にする。分からなければ null
     */
    private String otherReturnType(MethodCallExpr call, Node at) {
        List<String> types = otherReturnTypes(call, at);
        return types.isEmpty() ? null : types.get(0);
    }

    /** {@link #otherReturnType} の、引数の数の同じオーバーロードの戻り値の型をすべて返すもの。 */
    private List<String> otherReturnTypes(MethodCallExpr call, Node at) {
        Expression scope = call.getScope().orElse(null);
        CompilationUnit unit = at.findCompilationUnit().orElse(null);
        if (scope == null || scope instanceof ThisExpr || unit == null) {
            return List.of();
        }
        String owner;
        if (scope instanceof NameExpr n
                && (Character.isUpperCase(n.getNameAsString().charAt(0)) || isTypeName(at, n.getNameAsString()))
                && declarations.declaredType(at, n.getNameAsString(), false) == null) {
            // Bootstrap.getInstance() のような static メソッドの呼び出し
            owner = n.getNameAsString();
        } else {
            owner = typeOf(scope, at);
        }
        if (owner == null || owner.isEmpty() || owner.equals(VAR_UNKNOWN)) {
            return List.of();
        }
        Cls cls = findClass(unit, owner);
        return cls == null ? List.of() : returnTypes(cls, call);
    }

    /**
     * クラス cls で宣言した、呼び出しと名前と引数の数の合うメソッドの戻り値の型。引数の数の同じオーバーロードが
     * 違う型を返せば、そのすべて（引数の型からは 1 つに決めない）
     */
    private List<String> returnTypes(Cls cls, MethodCallExpr call) {
        List<Type> returned = new ArrayList<>();
        for (MethodDeclaration md : cls.type().getMethodsByName(call.getNameAsString())) {
            if (md.getParameters().size() == call.getArguments().size()) {
                returned.add(md.getType());
            }
        }
        if (returned.isEmpty()) {
            Type accessor = recordAccessorType(cls.type(), call);
            if (accessor != null) {
                returned.add(accessor);
            }
        }
        List<String> out = new ArrayList<>();
        for (Type r : returned) {
            String type = Declarations.typeName(r).replaceAll("<.*", "");
            if (type.isEmpty()) {
                continue;
            }
            if (!type.contains(".")) {
                String mapper = Imports.of(cls.unit()).resolve(type, t -> idsByNamespace.containsKey(t)
                        || superOf.containsKey(t) || subsOf.containsKey(t) || nestedByDotted.containsKey(t));
                type = mapper != null ? mapper : type;
            }
            if (!out.contains(type)) {
                out.add(type);
            }
        }
        return out;
    }

    /**
     * 式の型 type が、ほかのクラスのメソッドの戻り値から決めたものなら、引数の数の同じオーバーロードの戻り値の型を
     * すべて返す（呼び出しの木と同じく、候補をすべて残す）。そうでなければ type だけ
     */
    private List<String> returnTypeCandidates(Expression scope, String type, Node at) {
        if (!(scope instanceof MethodCallExpr m)) {
            return List.of(type);
        }
        if (m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr) {
            List<String> own = declarations.returnTypeNames(m);
            return own.contains(type) ? own : List.of(type);
        }
        if (type.equals(declarations.elementTypeName(m))) {
            // 入れ物から取り出した値と、渡した値の型で 1 つに絞れたオーバーロード
            return List.of(type);
        }
        List<String> types = declarations.returnTypeNames(m);
        if (types.isEmpty()) {
            types = otherReturnTypes(m, at);
        }
        return types.size() > 1 && types.contains(type) ? types : List.of(type);
    }

    /**
     * レコードの成分の取り出し（record Repo(UserMapper mapper) の mapper()）の、成分の型。t がレコードでないか、
     * 同じ名前の成分が無ければ null。同じ名前のメソッドを書いたレコードでは、呼び出し側がそのメソッドを先に探す
     */
    private static Type recordAccessorType(TypeDeclaration<?> t, MethodCallExpr call) {
        if (!(t instanceof RecordDeclaration r) || !call.getArguments().isEmpty()) {
            return null;
        }
        for (com.github.javaparser.ast.body.Parameter p : r.getParameters()) {
            if (p.getNameAsString().equals(call.getNameAsString())) {
                return p.getType();
            }
        }
        return null;
    }

    /** getUserMapper().findById(id) の getUserMapper() のように、同じクラスか外側のクラスで宣言したメソッドの戻り値の型 */
    private static String ownReturnType(MethodCallExpr call, Node at) {
        for (Node n = at; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> t) {
                for (MethodDeclaration md : t.getMethodsByName(call.getNameAsString())) {
                    if (md.getParameters().size() == call.getArguments().size()) {
                        String type = Declarations.typeName(md.getType());
                        return type.isEmpty() ? null : type;
                    }
                }
                Type component = recordAccessorType(t, call);
                if (component != null) {
                    String type = Declarations.typeName(component);
                    return type.isEmpty() ? null : type;
                }
            }
        }
        return null;
    }

    /** type がメソッドの型変数（&lt;M extends BaseMapper&lt;T&gt;&gt;）の名前なら、その上限の型の名前。そうでなければ type */
    private static String typeVariableBound(String type, Node at) {
        for (Node n = at; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof CallableDeclaration<?> c) {
                for (com.github.javaparser.ast.type.TypeParameter tp : c.getTypeParameters()) {
                    if (tp.getNameAsString().equals(type)) {
                        return tp.getTypeBound().isEmpty() ? type : Declarations.typeName(tp.getTypeBound().get(0));
                    }
                }
            }
        }
        return type;
    }

    /** type がクラスの型変数（class Crud&lt;T, M extends BaseMapper&lt;T&gt;&gt; の M）で、上限が mapper なら、その呼び出し */
    private TypeVariableCall typeVariableCall(CompilationUnit unit, String type, String method, Node at) {
        for (Node n = at; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof ClassOrInterfaceDeclaration c) {
                NodeList<com.github.javaparser.ast.type.TypeParameter> params = c.getTypeParameters();
                for (int i = 0; i < params.size(); i++) {
                    if (!params.get(i).getNameAsString().equals(type)) {
                        continue;
                    }
                    if (params.get(i).getTypeBound().isEmpty()) {
                        return null;
                    }
                    Set<String> bounds = namespaces(unit, Declarations.typeName(params.get(i).getTypeBound().get(0)));
                    String cls = c.getFullyQualifiedName().orElse(null);
                    return bounds.isEmpty() || cls == null ? null
                            : new TypeVariableCall(callerAt(at), cls, i, bounds, method);
                }
            }
        }
        return null;
    }

    /**
     * 型変数の型の変数からの呼び出しを決める。子クラスが型引数に書いた mapper（ItemService extends
     * Crud&lt;Item, ItemMapper&gt; の ItemMapper）の文にする。型引数に書いた型が分からない子クラスがあるときや、
     * 子クラスが見つからないときは、上限の mapper を継承したすべての mapper の文にする
     */
    private void resolveTypeVariableCalls(Map<String, List<Caller>> out) {
        for (TypeVariableCall tv : typeVariableCalls) {
            Set<String> bound = bindingsOf(tv.cls(), tv.index(), 0);
            Set<String> namespaces = bound == null || bound.isEmpty() ? tv.bounds() : bound;
            for (String ns : namespaces) {
                for (String fullId : callTargets(ns, tv.method())) {
                    addCaller(out, fullId, tv.caller());
                }
            }
        }
        typeVariableCalls.clear();
    }

    /**
     * 親クラスで型変数の型で宣言したフィールド（abstract class Crud&lt;T, M extends BaseMapper&lt;T&gt;&gt; の M mapper）を、
     * 子クラス type から使うときの mapper の namespace。type から親へたどった型引数で決め、決まらなければ型変数の上限
     */
    private Set<String> typeVarField(String type, String field) {
        List<String> path = new ArrayList<>();
        for (String t = type; t != null && path.size() < 10; t = superOf(classes.get(t))) {
            ClassInfo info = classes.get(t);
            if (info == null) {
                return Set.of();
            }
            path.add(t);
            Integer index = info.typeVarFields().get(field);
            if (info.mapperFields().containsKey(field)) {
                return Set.of();
            }
            if (index == null) {
                continue;
            }
            Set<String> bounds = namespacesFor(info.typeParamBounds().get(index), info.imports());
            if (bounds.isEmpty()) {
                return Set.of();
            }
            // 宣言したクラスから、呼び出しを書いたクラスへ、型引数をたどる
            int at = index;
            for (int i = path.size() - 2; i >= 0; i--) {
                ClassInfo child = classes.get(path.get(i));
                if (at >= child.superArgs().size()) {
                    return bounds;
                }
                String arg = child.superArgs().get(at);
                int own = child.typeParams().indexOf(arg);
                if (own < 0) {
                    Set<String> ns = namespacesFor(arg, child.imports());
                    return ns.isEmpty() ? bounds : ns;
                }
                at = own;
            }
            // 呼び出しを書いたクラスも型変数のまま。その子クラスが書いた型引数で決める
            Set<String> bound = bindingsOf(type, at, 0);
            return bound == null || bound.isEmpty() ? bounds : bound;
        }
        return Set.of();
    }

    /** cls の index 番目の型変数に、子クラスが型引数で書いた mapper の namespace。分からない子クラスがあれば null */
    private Set<String> bindingsOf(String cls, int index, int depth) {
        if (depth > 10) {
            return null;
        }
        Set<String> result = new LinkedHashSet<>();
        for (Map.Entry<String, ClassInfo> e : classes.entrySet()) {
            ClassInfo info = e.getValue();
            if (info.superName() == null || !cls.equals(superOf(info))) {
                continue;
            }
            if (index >= info.superArgs().size()) {
                return null;
            }
            String arg = info.superArgs().get(index);
            int own = info.typeParams().indexOf(arg);
            if (own >= 0) {
                // 型変数をそのまま渡す、途中の親クラス（class Mid<M extends BaseMapper<?>> extends Crud<Object, M>）
                Set<String> deeper = bindingsOf(e.getKey(), own, depth + 1);
                if (deeper == null) {
                    return null;
                }
                result.addAll(deeper);
                continue;
            }
            Set<String> ns = namespacesFor(arg, info.imports());
            if (ns.isEmpty()) {
                return null;
            }
            result.addAll(ns);
        }
        return result;
    }

    /** 型の名前を import とパッケージから namespace に結び付ける（ファイルの構文木の無いとき） */
    private Set<String> namespacesFor(String type, Imports imports) {
        if (type.contains(".")) {
            return idsByNamespace.containsKey(type) || superOf.containsKey(type) || subsOf.containsKey(type)
                    ? Set.of(type) : Set.of();
        }
        Set<String> candidates = namespacesBySimple.getOrDefault(type, Set.of());
        String resolved = imports.resolve(type, candidates::contains);
        if (resolved != null) {
            return Set.of(resolved);
        }
        return imports.single(type) == null && candidates.size() == 1 ? candidates : Set.of();
    }

    /** at を書いたファイルで、name がクラスの名前か（{@link #isTypeName(CompilationUnit, String)}） */
    private boolean isTypeName(Node at, String name) {
        CompilationUnit unit = at.findCompilationUnit().orElse(null);
        return unit != null && isTypeName(unit, name);
    }

    /**
     * ResourceUtil.query() の ResourceUtil のように、名指しの import、同じパッケージ、* の import、同じファイルか
     * java.lang のクラスの名前か。小文字で始まるクラスの名前（JeecgBoot の oConvertUtils）も含める。mapper の名前は含めない
     */
    private boolean isTypeName(CompilationUnit unit, String name) {
        if (name.isEmpty() || namespacesBySimple.containsKey(name)) {
            return false;
        }
        Imports imports = Imports.of(unit);
        if (imports.single(name) != null
                || imports.resolve(name, n -> sources.hasTypeFile(n.substring(0, Math.max(0, n.lastIndexOf('.'))), name)) != null
                || JavaSources.typeIn(unit, name) != null) {
            return true;
        }
        return JAVA_LANG_TYPES.computeIfAbsent(name, n -> {
            try {
                Class.forName("java.lang." + n, false, null);
                return true;
            } catch (ClassNotFoundException | LinkageError e) {
                return false;
            }
        });
    }

    /** 変数・引数・フィールドの宣言が見つからない名前。宣言があれば null */
    private String undeclaredName(Expression scope, Node at) {
        if (scope instanceof EnclosedExpr e) {
            return undeclaredName(e.getInner(), at);
        }
        if (scope instanceof NameExpr n) {
            return declarations.declaredType(at, n.getNameAsString(), false) == null ? n.getNameAsString() : null;
        }
        if (ownField(scope) != null && !(((FieldAccessExpr) scope).getScope() instanceof ThisExpr t
                && t.getTypeName().isPresent())) {
            return declarations.declaredType(at, ownField(scope), true) == null ? ownField(scope) : null;
        }
        if (scope instanceof TypeExpr t && t.getType() instanceof ClassOrInterfaceType c && c.getScope().isEmpty()) {
            String name = c.getNameAsString();
            return declarations.declaredType(at, name, false) == null && !namespacesBySimple.containsKey(name)
                    ? name : null;
        }
        return null;
    }

    /** this か super のフィールド（this.userMapper、Outer.this.userMapper、super.userMapper）の名前。そうでなければ null */
    private static String ownField(Expression e) {
        if (e instanceof FieldAccessExpr f && (f.getScope() instanceof ThisExpr || isSuper(f.getScope()))) {
            return f.getNameAsString();
        }
        return null;
    }

    private static boolean isSuper(Expression e) {
        return e instanceof com.github.javaparser.ast.expr.SuperExpr s && s.getTypeName().isEmpty();
    }

    /** 呼び出しを書いたクラスと、その外側のクラス（パッケージ付きの名前）。内側から順に */
    private static List<String> enclosingClasses(Node at) {
        List<String> out = new ArrayList<>();
        for (Node n = at; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> t) {
                t.getFullyQualifiedName().ifPresent(out::add);
            }
        }
        return out;
    }

    private String guessFromName(String name) {
        if (name.isEmpty()) {
            return null;
        }
        String upper = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        return namespacesBySimple.containsKey(upper) ? upper : null;
    }

    /** 型の名前を import とパッケージから namespace に結び付ける。 */
    private Set<String> namespaces(CompilationUnit unit, String type) {
        if (type.contains(".")) {
            if (idsByNamespace.containsKey(type) || superOf.containsKey(type) || subsOf.containsKey(type)) {
                return Set.of(type);
            }
            if (nestedByDotted.containsKey(type)) {
                return Set.of(nestedByDotted.get(type));
            }
            // 外側のクラスの名前を付けた入れ子のインターフェース（Outer.InnerMapper）
            Set<String> nested = new LinkedHashSet<>();
            for (Map.Entry<String, String> e : nestedByDotted.entrySet()) {
                if (e.getKey().endsWith("." + type)) {
                    nested.add(e.getValue());
                }
            }
            return nested;
        }
        Set<String> candidates = namespacesBySimple.getOrDefault(type, Set.of());
        if (candidates.isEmpty()) {
            return candidates;
        }
        // 同じファイルに書いた同じ単純名の型は、import より優先する。入れ子の mapper インターフェース（Outer.InnerMapper）か、
        // mapper ではないクラス（MapStruct の UserMapper など）
        List<TypeDeclaration> own = JavaSources.typeIn(unit, type) == null ? List.of()
                : unit.findAll(TypeDeclaration.class, t -> t.getNameAsString().equals(type));
        for (TypeDeclaration<?> t : own) {
            String ns = namespaceOf(t.getFullyQualifiedName().orElse(""), candidates);
            if (ns != null) {
                return Set.of(ns);
            }
        }
        if (!own.isEmpty()) {
            return Set.of();
        }
        // 名指しの import、同じパッケージ、* の import の順に探す。名指しの import か同じパッケージのファイルが
        // ほかのクラス（MapStruct の UserMapper など）なら、mapper ではない
        Imports imports = Imports.of(unit);
        String single = imports.single(type);
        if (single != null) {
            String ns = namespaceOf(single, candidates);
            return ns == null ? Set.of() : Set.of(ns);
        }
        String samePackage = namespaceOf(imports.samePackage(type), candidates);
        if (samePackage != null) {
            return Set.of(samePackage);
        }
        if (sources.hasTypeFile(imports.pkg(), type)) {
            return Set.of();
        }
        for (String star : imports.stars()) {
            String ns = namespaceOf(star + "." + type, candidates);
            if (ns != null) {
                return Set.of(ns);
            }
        }
        return candidates;
    }

    /** 型の名前（入れ子の型は Outer.Inner の形）の namespace。candidates に無ければ null */
    private String namespaceOf(String name, Set<String> candidates) {
        if (candidates.contains(name)) {
            return name;
        }
        String nested = nestedByDotted.get(name);
        return nested != null && candidates.contains(nested) ? nested : null;
    }

    /** いま調べているファイルの、呼び出しの場所 */
    private Caller callerAt(Node call) {
        int line = call.getBegin().map(p -> p.line).orElse(0);
        return new Caller(currentFile, sources.relative(currentFile), line, enclosingName(call),
                SqlText.codeLine(currentLines, line));
    }

    private static void addCaller(Map<String, List<Caller>> out, String fullId, Caller caller) {
        List<Caller> list = out.computeIfAbsent(fullId, k -> new ArrayList<>());
        for (Caller c : list) {
            // 1 行にいくつものメソッドを書いたファイルでは、同じ行でもメソッドが違えば別の呼び出し元にする
            if (c.file().equals(caller.file()) && c.line() == caller.line() && c.method().equals(caller.method())) {
                return;
            }
        }
        list.add(caller);
    }

    /** 呼び出しを書いた場所の名前。「クラス.メソッド」の形。 */
    private static String enclosingName(Node node) {
        String type = node.findAncestor(TypeDeclaration.class).map(t -> t.getNameAsString()).orElse("");
        String method = node.findAncestor(CallableDeclaration.class).map(c -> c.getNameAsString()).orElse("");
        if (method.isEmpty()) {
            // フィールドの初期値（Runnable task = () -> ...;）は、フィールドの名前
            Optional<com.github.javaparser.ast.body.FieldDeclaration> field =
                    node.findAncestor(com.github.javaparser.ast.body.FieldDeclaration.class);
            if (field.isPresent()) {
                for (com.github.javaparser.ast.body.VariableDeclarator v : field.get().getVariables()) {
                    if (Declarations.contains(v, node)) {
                        return type.isEmpty() ? v.getNameAsString() : type + "." + v.getNameAsString();
                    }
                }
            }
            return type;
        }
        return type.isEmpty() ? method : type + "." + method;
    }
}
