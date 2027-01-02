package javasqlsearch.javasrc;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import javasqlsearch.model.XmlBean;

/**
 * フォルダの下の Java のソース。ファイル名（クラスの単純名）で引けるようにし、必要になったファイルだけを解析する。
 * Provider クラスや定数のクラスを、名前から探すのに使う。
 */
public final class JavaSources {

    private final Path root;
    private final Map<String, List<Path>> bySimpleName = new HashMap<>();
    /** 読み込んだすべての Java のファイル */
    private final List<Path> allFiles;
    /** パッケージのフォルダのファイルから探した、入れ子のクラス。キーは「パッケージ#単純名」 */
    private final Map<String, Optional<TypeLocation>> nested = new HashMap<>();
    private final Map<Path, Optional<CompilationUnit>> parsed = new HashMap<>();
    private final Map<Path, String> texts = new HashMap<>();
    private final Map<CompilationUnit, Path> fileOf = new java.util.IdentityHashMap<>();
    private final JavaParser parser;
    private final Consumer<String> warn;
    /** 設定ファイルの値を、${名前} を含む文字列から引く。{@link #settings(java.util.function.Function)} で渡す */
    private java.util.function.Function<String, List<String>> settings = text -> List.of();

    public JavaSources(Path root, List<Path> files, Consumer<String> warn) {
        this.root = root;
        this.warn = warn;
        this.allFiles = files;
        for (Path f : files) {
            String name = f.getFileName().toString();
            String simple = name.substring(0, name.length() - ".java".length());
            bySimpleName.computeIfAbsent(simple, k -> new ArrayList<>()).add(f);
        }
        this.parser = new JavaParser(WithoutValidation.configure(new ParserConfiguration().setAttributeComments(false)));
    }

    private final Ledger ledger = new Ledger();

    /** 文にした SQL と、警告に出した所の控え */
    public Ledger ledger() {
        return ledger;
    }

    /** 設定ファイルの値の引き方（core.SettingValues）を渡す。渡さなければ、設定ファイルの値は分からないことにする */
    public void settings(java.util.function.Function<String, List<String>> lookup) {
        settings = lookup;
    }

    /** ${名前} を含む文字列に、設定ファイルの値を入れたもの。1 つに決まらなければすべて返し、分からなければ空にする */
    List<String> settings(String text) {
        return settings.apply(text);
    }

    /** Spring の XML の設定ファイルで登録した Bean のうち、文字列を入れるもの。クラスの名前ごと */
    private Map<String, List<XmlBean>> beans = Map.of();

    /** Spring の XML の設定ファイルで登録した Bean を渡す。渡さなければ、XML で入れる値は分からないことにする */
    public void beans(List<XmlBean> all) {
        beans = all.stream().filter(b -> !b.propertyValues().isEmpty() || !b.constructorValues().isEmpty())
                .collect(java.util.stream.Collectors.groupingBy(XmlBean::className, java.util.LinkedHashMap::new,
                        java.util.stream.Collectors.toList()));
    }

    Map<String, List<XmlBean>> beans() {
        return beans;
    }

    /** {@link #parseOnce} で読んだ構文木に付ける、ファイルの場所 */
    private static final DataKey<Path> FILE = new DataKey<>() {
    };

    public Path root() {
        return root;
    }

    public String relative(Path file) {
        return root.relativize(file).toString();
    }

    /** ソースの文字列。文字コードは {@link #decode} で決める。 */
    public String text(Path file) {
        return texts.computeIfAbsent(file, f -> {
            try {
                return decode(Files.readAllBytes(f));
            } catch (IOException e) {
                warn.accept(relative(f) + ": 読み込めません: " + e.getMessage());
                return "";
            }
        });
    }

    /** ソースの文字列を、残さずに読む（すでに読んでいれば、その文字列を返す）。中身を少し調べるだけのときに使う。 */
    public String textOnce(Path file) {
        String cached = texts.get(file);
        if (cached != null) {
            return cached;
        }
        try {
            return decode(Files.readAllBytes(file));
        } catch (IOException e) {
            warn.accept(relative(file) + ": 読み込めません: " + e.getMessage());
            return "";
        }
    }

    /**
     * 文字コードを書いていないファイルを文字列にする。BOM のある UTF-16 と、UTF-8 として読めるものはそのとおりに読む。
     * 読めなければ Windows-31J（Shift_JIS）か EUC-JP として読む
     */
    public static String decode(byte[] bytes) {
        if (bytes.length >= 2 && ((bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF
                || (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE)) {
            return new String(bytes, StandardCharsets.UTF_16);
        }
        // BOM の無い UTF-16 は、先頭の英字（package や import）の片方のバイトが 0 になる
        if (bytes.length >= 4 && bytes[0] == 0 && bytes[1] != 0 && bytes[2] == 0 && bytes[3] != 0) {
            return new String(bytes, StandardCharsets.UTF_16BE);
        }
        if (bytes.length >= 4 && bytes[0] != 0 && bytes[1] == 0 && bytes[2] != 0 && bytes[3] == 0) {
            return new String(bytes, StandardCharsets.UTF_16LE);
        }
        int offset = bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF ? 3 : 0;
        String utf8 = strict(bytes, offset, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return utf8;
        }
        String sjis = strict(bytes, 0, WINDOWS_31J);
        String euc = strict(bytes, 0, Charset.forName("EUC-JP"));
        if (euc != null && (sjis == null || looksEuc(euc, sjis))) {
            return euc;
        }
        if (sjis != null) {
            return sjis;
        }
        // 一部のバイトだけがおかしいファイルは、読めない文字の少ないほうにする
        String brokenUtf8 = new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8);
        String brokenSjis = new String(bytes, WINDOWS_31J);
        return unreadable(brokenUtf8) <= unreadable(brokenSjis) ? brokenUtf8 : brokenSjis;
    }

    private static final Charset WINDOWS_31J = Charset.forName("windows-31j");

    /**
     * どちらの文字コードでも読めるバイトの並びが、EUC-JP らしいか。EUC-JP の文は Windows-31J として読むと半角カナの混じった
     * 並びになる。Windows-31J の半角カナだけの文も EUC-JP として読めてしまうので、EUC-JP として読んだときに、かなと
     * 句読点が多いか、Windows-31J として読んだときに半角カナのほかの文字も混じるときだけ、EUC-JP とする
     */
    private static boolean looksEuc(String euc, String sjis) {
        long half = sjis.chars().filter(c -> c >= 0xFF61 && c <= 0xFF9F).count();
        long wide = sjis.chars().filter(c -> c > 0x7F && !(c >= 0xFF61 && c <= 0xFF9F)).count();
        long kana = euc.chars().filter(c -> c >= 0x3000 && c <= 0x30FE).count();
        long all = euc.chars().filter(c -> c > 0x7F).count();
        return half > 0 && (wide > 0 || kana * 3 >= all);
    }

    /** UTF-8 として読めて、UTF-8 の漢字やかな（3 バイトの文字）を含むか。ほかの文字コードの文が偶然こうなることはまずない */
    public static boolean japaneseUtf8(byte[] bytes) {
        String text = strict(bytes, 0, StandardCharsets.UTF_8);
        return text != null && text.chars().anyMatch(c -> c >= 0x3000 && c != 0xFEFF);
    }

    private static long unreadable(String text) {
        return text.chars().filter(c -> c == 0xFFFD).count();
    }

    /** その文字コードで読んだ文字列。読めない文字があれば null */
    private static String strict(byte[] bytes, int offset, Charset charset) {
        CharsetDecoder decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return null;
        }
    }

    /** UTF-8 として読めないバイトがあるか */
    public static boolean brokenUtf8(byte[] bytes) {
        return strict(bytes, 0, StandardCharsets.UTF_8) == null;
    }

    /**
     * ソースを解析する。Java 22 の名前の無い変数（catch (Exception _)、case Point(int x, _)）は、使っている JavaParser が
     * 読めないので、読めなかったときだけ、文字列とコメントの外の _ を同じ長さの名前 $ に置き換えて読み直す（行と列は変わらない）
     */
    private ParseResult<CompilationUnit> parseText(String text) {
        try {
            ParseResult<CompilationUnit> r = parseSource(text);
            r.getResult().ifPresent(JavaSources::spellOutString);
            return r;
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            // 構文解析器が例外を投げるファイルも、読めないファイルとして警告に出す
            String message = e instanceof StackOverflowError ? "式やブロックの入れ子が深すぎます" : e.toString();
            return new ParseResult<>(null, List.of(new com.github.javaparser.Problem(message, null, e)), null);
        }
    }

    /**
     * import static java.lang.String.format; で取り込んだ format("...", a) を、String.format("...", a) に直す。
     * String のメソッドは、どの処理も String と書いた呼び出しとして読む
     */
    private static void spellOutString(CompilationUnit unit) {
        Imports imports = Imports.of(unit);
        boolean all = imports.staticStars().contains("java.lang.String");
        if (!all && imports.staticSingles().stream().noneMatch(i -> i.startsWith("java.lang.String."))) {
            return;
        }
        for (MethodCallExpr m : unit.findAll(MethodCallExpr.class, c -> c.getScope().isEmpty())) {
            String name = m.getNameAsString();
            // 同じ名前の自分のメソッドがあれば、そちらを呼ぶ
            if ((all || imports.staticSingles().contains("java.lang.String." + name))
                    && Set.of("format", "join", "valueOf", "copyValueOf").contains(name)
                    && unit.findFirst(MethodDeclaration.class, d -> d.getNameAsString().equals(name)).isEmpty()) {
                NameExpr string = new NameExpr("String");
                m.getName().getRange().ifPresent(string::setRange);
                string.getName().setRange(string.getRange().orElse(null));
                m.setScope(string);
            }
        }
    }

    private ParseResult<CompilationUnit> parseSource(String text) {
        ParseResult<CompilationUnit> r = parser.parse(text);
        if (r.isSuccessful() || r.getProblems().stream().noneMatch(p -> p.getMessage().contains("'_' is a reserved keyword"))) {
            return r;
        }
        ParseResult<CompilationUnit> retry = parser.parse(replaceUnderscores(text));
        return retry.isSuccessful() ? retry : r;
    }

    /** 文字列、文字、テキストブロック、コメントの外にある、1 文字だけの名前 _ を $ にする */
    static String replaceUnderscores(String text) {
        StringBuilder sb = new StringBuilder(text);
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (text.startsWith("//", i)) {
                int end = text.indexOf('\n', i);
                i = end < 0 ? n : end;
            } else if (text.startsWith("/*", i)) {
                int end = text.indexOf("*/", i + 2);
                i = end < 0 ? n : end + 2;
            } else if (text.startsWith("\"\"\"", i)) {
                int end = text.indexOf("\"\"\"", i + 3);
                while (end > 0 && text.charAt(end - 1) == '\\') {
                    end = text.indexOf("\"\"\"", end + 1);
                }
                i = end < 0 ? n : end + 3;
            } else if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < n && text.charAt(j) != c && text.charAt(j) != '\n') {
                    j += text.charAt(j) == '\\' ? 2 : 1;
                }
                i = j + 1;
            } else {
                if (c == '_' && (i == 0 || !Character.isJavaIdentifierPart(text.charAt(i - 1)))
                        && (i + 1 >= n || !Character.isJavaIdentifierPart(text.charAt(i + 1)))) {
                    sb.setCharAt(i, '$');
                }
                i++;
            }
        }
        return sb.toString();
    }

    /** ファイルを解析する。解析できなければ警告を出して空を返す。 */
    public Optional<CompilationUnit> parse(Path file) {
        return parsed.computeIfAbsent(file, f -> {
            ParseResult<CompilationUnit> r = parseText(text(f));
            if (r.isSuccessful() && r.getResult().isPresent()) {
                fileOf.put(r.getResult().get(), f);
                indexTypes(r.getResult().get());
                return r.getResult();
            }
            String problem = r.getProblems().isEmpty() ? "" : r.getProblems().get(0).getVerboseMessage();
            int nl = problem.indexOf('\n');
            warn.accept(relative(f) + ": Java のソースとして解析できません: " + (nl > 0 ? problem.substring(0, nl) : problem));
            return Optional.empty();
        });
    }

    /**
     * 解析した結果を残さずにファイルを解析する（すでに解析済みなら、その結果を返す）。
     * 呼び出し元を探すときのように、多くのファイルを一度だけ読むときに使い、構文木をメモリに溜めない。
     * 解析できなければ警告を出して空を返す。
     */
    public Optional<CompilationUnit> parseOnce(Path file) {
        Optional<CompilationUnit> cached = parsed.get(file);
        if (cached != null) {
            return cached;
        }
        ParseResult<CompilationUnit> r = parseText(textOnce(file));
        if (r.isSuccessful() && r.getResult().isPresent()) {
            r.getResult().get().setData(FILE, file);
            indexTypes(r.getResult().get());
            return r.getResult();
        }
        String problem = r.getProblems().isEmpty() ? "" : r.getProblems().get(0).getVerboseMessage();
        int nl = problem.indexOf('\n');
        warn.accept(relative(file) + ": Java のソースとして解析できません: " + (nl > 0 ? problem.substring(0, nl) : problem));
        parsed.put(file, Optional.empty());
        return Optional.empty();
    }

    /**
     * パッケージのフォルダに、その単純名のファイルがあるか。ファイルの場所で決め、無ければ package の行で決める。
     * パッケージの無いファイルでは、読み込んだフォルダの直下のファイルだけを見る
     */
    public boolean hasTypeFile(String pkg, String simpleName) {
        return typeFile(pkg, simpleName) != null;
    }

    /** パッケージのフォルダにある、その単純名のファイル。{@link #hasTypeFile} と同じ決まりで探す。無ければ null */
    Path typeFile(String pkg, String simpleName) {
        if (!bySimpleName.containsKey(simpleName)) {
            return null;
        }
        return typeFiles.computeIfAbsent(pkg + "#" + simpleName, k -> Optional.ofNullable(searchTypeFile(pkg, simpleName)))
                .orElse(null);
    }

    /** {@link #typeFile} の結果。同じ型を何度も引くので、フォルダの比べ直しを省く */
    private final Map<String, Optional<Path>> typeFiles = new java.util.concurrent.ConcurrentHashMap<>();

    private Path searchTypeFile(String pkg, String simpleName) {
        for (Path f : bySimpleName.getOrDefault(simpleName, List.of())) {
            if (inPackageDir(folder(f), pkg.replace('.', '/'))) {
                return f;
            }
        }
        // フォルダの名前がパッケージと違うファイル（javac は確かめない）は、package の行で決める
        return bySimpleName.getOrDefault(simpleName, List.of()).stream().filter(f -> !pkg.isEmpty() && writtenPackage(f).equals(pkg))
                .findFirst().orElse(null);
    }

    private final Map<Path, String> writtenPackages = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.regex.Pattern PACKAGE = java.util.regex.Pattern.compile(
            "(?m)(?:^\\uFEFF?|;|\\*/)[ \\t]*package\\s+([\\w.$]+)\\s*;");

    /** ファイルの package の行のパッケージ。無ければ空 */
    private String writtenPackage(Path file) {
        return writtenPackages.computeIfAbsent(file, f -> {
            java.util.regex.Matcher m = PACKAGE.matcher(textOnce(f));
            return m.find() ? m.group(1) : "";
        });
    }

    /**
     * ファイルのあるフォルダ。区切りは / にする。パッケージの途中のフォルダ
     * （src/main/java/com/example）を読み込むこともあるので、読み込んだフォルダより上の名前も残す。
     * javac はフォルダの名前を確かめないので、「example.app/model」のように「.」を含むフォルダも同じに扱う
     */
    private static String folder(Path f) {
        Path parent = f.toAbsolutePath().normalize().getParent();
        return parent == null ? "" : slashed(parent);
    }

    private static String slashed(Path folder) {
        return "/" + folder.toString().replace('\\', '/').replace('.', '/');
    }

    private boolean inPackageDir(String folder, String dir) {
        return dir.isEmpty() ? folder.equals(slashed(root.toAbsolutePath().normalize())) : folder.endsWith("/" + dir);
    }

    /** ファイルの名前と違う型の名前から、その型を書いたファイル。はじめて使うときに、すべてのファイルの文字列から作る */
    private Map<String, List<Path>> otherTypes;
    private static final List<String> TYPE_WORDS = List.of("class", "interface", "enum", "record");

    /** ほかのファイルに書いた型のメンバーの型。読んだ型の情報を、呼び出し元の検索と呼び出しの木などで使い回す */
    private final MemberTypes members = new MemberTypes(this);

    MemberTypes members() {
        return members;
    }

    /** ほかのファイルで、型 type のフィールド name を使っている式。フィールドごとに覚える */
    List<Expression> usesOf(TypeDeclaration<?> type, String name) {
        return uses.computeIfAbsent(type.getFullyQualifiedName().orElse(type.getNameAsString()) + "#" + name, k -> {
            List<Expression> out = new ArrayList<>();
            String simple = type.getNameAsString();
            CompilationUnit own = type.findCompilationUnit().orElse(null);
            for (Path f : allFiles) {
                String text = textOnce(f);
                CompilationUnit unit = text.contains(name) && text.contains(simple) ? parseOnce(f).orElse(null) : null;
                if (unit == null) {
                    continue;
                }
                // 同じファイルのほかの型からの Cols.ALL も調べる。型の中は、呼び出す側が別に調べる
                unit.findAll(FieldAccessExpr.class, x -> x.getNameAsString().equals(name)
                        && (x.getScope().toString().equals(simple) || x.getScope().toString().endsWith("." + simple)))
                        .forEach(out::add);
                // static import したものと、継承したクラスから使うもの
                if (unit != own && (Imports.of(unit).staticTypes(name).stream().anyMatch(t -> t.endsWith("." + simple))
                        || unit.findFirst(ClassOrInterfaceDeclaration.class, c -> java.util.stream.Stream
                                .concat(c.getExtendedTypes().stream(), c.getImplementedTypes().stream())
                                .anyMatch(t -> t.getNameAsString().equals(simple))).isPresent())) {
                    out.addAll(unit.findAll(NameExpr.class, x -> x.getNameAsString().equals(name)));
                }
            }
            return out;
        });
    }

    /** 型 type の変数を通して、フィールド v に値を入れる式（holder.sql = "..."）。フィールドごとに覚える */
    List<AssignExpr> assignsOf(TypeDeclaration<?> type, VariableDeclarator v) {
        String name = v.getNameAsString();
        String full = type.getFullyQualifiedName().orElse(null);
        if (full == null || v.getParentNode().orElse(null) instanceof FieldDeclaration f && f.isFinal()) {
            return List.of();
        }
        return assigns.computeIfAbsent(full + "#" + name, k -> {
            List<AssignExpr> out = new ArrayList<>();
            CompilationUnit own = type.findCompilationUnit().orElse(null);
            boolean hidden = v.getParentNode().orElse(null) instanceof FieldDeclaration f && f.isPrivate();
            java.util.regex.Pattern written = java.util.regex.Pattern.compile("\\.\\s*" + java.util.regex.Pattern.quote(name) + "\\s*\\+?=[^=]");
            for (CompilationUnit unit : hidden ? java.util.Collections.singletonList(own) : writing(written, false)) {
                for (AssignExpr a : unit == null ? List.<AssignExpr>of() : unit.findAll(AssignExpr.class,
                        x -> x.getTarget() instanceof FieldAccessExpr t && t.getNameAsString().equals(name) && !t.getScope().isThisExpr())) {
                    Declarations declarations = new Declarations();
                    declarations.withInheritedFields(members);
                    Expression scope = ((FieldAccessExpr) a.getTarget()).getScope();
                    String holder = declarations.expressionTypeName(scope);
                    // 変数でなければ、Holder.SQL = "..." のように、型の名前で書いた static のフィールド
                    String found = holder != null && !holder.isEmpty() ? members.projectType(a, holder.replaceAll("<.*", ""))
                            : scope instanceof NameExpr || scope instanceof FieldAccessExpr ? members.projectType(a, scope.toString()) : null;
                    if (found != null && members.lineage(found).contains(full)) {
                        out.add(a);
                    }
                }
            }
            type.findAll(AssignExpr.class, a -> byInner(a, type, name)).forEach(out::add);
            if (!hidden && v.getParentNode().orElse(null) instanceof FieldDeclaration f && f.isStatic()) {
                addFromSubclasses(type, name, out);
            }
            return out;
        });
    }

    /**
     * 型 type の中に書いたクラスか、フィールドの初期値のラムダと無名クラスから、type のフィールド name に値を入れる式
     * （sql = "..."、Outer.this.sql = "..."）か。type のメソッドとコンストラクターの中の式は含めない
     */
    private static boolean byInner(AssignExpr a, TypeDeclaration<?> type, String name) {
        boolean qualified = a.getTarget() instanceof FieldAccessExpr f && f.getNameAsString().equals(name)
                && f.getScope() instanceof ThisExpr t && t.getTypeName().filter(x -> x.getIdentifier().equals(type.getNameAsString())).isPresent();
        if (!qualified && !(a.getTarget() instanceof NameExpr && ExprEvaluator.isVar(a.getTarget(), ExprEvaluator.FIELD + name))) {
            return false;
        }
        Node member = a;
        for (Node n = a; n != type; n = n.getParentNode().orElseThrow()) {
            boolean own = n instanceof TypeDeclaration<?> t ? t.getFieldByName(name).isPresent()
                    : n instanceof ObjectCreationExpr o && o.getAnonymousClassBody().stream().flatMap(List::stream)
                            .anyMatch(b -> b instanceof FieldDeclaration f && f.getVariables().stream()
                                    .anyMatch(x -> x.getNameAsString().equals(name)));
            if (own && !qualified) {
                return false;
            }
            member = n;
        }
        return !ExprEvaluator.isCallable((BodyDeclaration<?>) member);
    }

    /** 子クラスが、親クラス type の static のフィールド name に、名前だけを書いて値を入れる式を足す */
    private void addFromSubclasses(TypeDeclaration<?> type, String name, List<AssignExpr> out) {
        String full = type.getFullyQualifiedName().orElse(null);
        Path file = type.findCompilationUnit().flatMap(u -> locate(u, type)).map(TypeLocation::file).orElse(null);
        for (Path f : file == null ? List.<Path>of() : inheritors().subclassFiles(file)) {
            CompilationUnit unit = textOnce(f).contains(name) ? parseOnce(f).orElse(null) : null;
            for (AssignExpr a : unit == null ? List.<AssignExpr>of() : unit.findAll(AssignExpr.class,
                    x -> x.getTarget() instanceof NameExpr && ExprEvaluator.isVar(x.getTarget(), ExprEvaluator.FIELD + name))) {
                TypeDeclaration<?> in = a.findAncestor(TypeDeclaration.class).orElseThrow();
                List<String> lineage = members.lineage(in);
                if (lineage.indexOf(full) > 0 && in.getFieldByName(name).isEmpty()) {
                    out.add(a);
                }
            }
        }
    }

    /** 型 type を作る new（子クラスの無名クラスを含む）。テストのコードだけで渡す値は、テストのクラスでなければ除く。型ごとに覚える */
    List<ObjectCreationExpr> creationsOf(TypeDeclaration<?> type) {
        String full = type.getFullyQualifiedName().orElse(null);
        if (full == null) {
            return List.of();
        }
        return creations.computeIfAbsent(full, k -> {
            boolean production = type.findCompilationUnit().flatMap(u -> locate(u, type))
                    .filter(t -> t.file() != null && !test(t.file())).isPresent();
            return writing(java.util.regex.Pattern.compile("\\bnew\\s+(?:[\\w.]+\\.)?" + type.getNameAsString() + "\\b"), production).stream()
                    .filter(java.util.Objects::nonNull).flatMap(u -> u.findAll(ObjectCreationExpr.class,
                            o -> o.getType().getNameAsString().equals(type.getNameAsString())
                                    && full.equals(members.projectType(o, o.getType().getNameWithScope()))).stream()).toList();
        });
    }

    /** 型 type を、map(Task::new) のようなコンストラクターの参照で作る所があるか。型ごとに覚える */
    boolean referredNew(TypeDeclaration<?> type) {
        return referred.computeIfAbsent(type.getNameAsString(), k -> !writing(java.util.regex.Pattern.compile("\\b" + k
                + "\\s*(?:<[^;(){}]*>)?\\s*::\\s*new\\b"), true).isEmpty());
    }

    private final Map<String, Boolean> referred = new java.util.concurrent.ConcurrentHashMap<>();

    private final Map<String, List<ObjectCreationExpr>> creations = new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean test(Path file) {
        return file.toString().replace('\\', '/').contains("/src/test/");
    }

    /** written に合うものを書いたファイル。production なら、テストのコードを除く */
    private List<CompilationUnit> writing(java.util.regex.Pattern written, boolean production) {
        return allFiles.stream().filter(f -> !(production && test(f)) && written.matcher(textOnce(f)).find()).map(f -> parseOnce(f).orElse(null)).toList();
    }

    private final Map<String, List<AssignExpr>> assigns = new java.util.concurrent.ConcurrentHashMap<>();

    private final Map<String, List<Expression>> uses = new java.util.concurrent.ConcurrentHashMap<>();

    private Inheritors inheritors;

    /** 親クラスから受け継いだフィールドを使うかもしれないファイル。はじめて使うときに、すべてのファイルの文字列から作る */
    Inheritors inheritors() {
        if (inheritors == null) {
            inheritors = new Inheritors(this, allFiles);
        }
        return inheritors;
    }

    /** 文字列の中の、class などの後ろに書いた名前（コメントの中のものも含む） */
    static Set<String> typeNames(String text) {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (String word : TYPE_WORDS) {
            for (int at = text.indexOf(word); at >= 0; at = text.indexOf(word, at + word.length())) {
                int i = at + word.length();
                if (at > 0 && Character.isJavaIdentifierPart(text.charAt(at - 1)) || i >= text.length()
                        || !Character.isWhitespace(text.charAt(i))) {
                    continue;
                }
                while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
                    i++;
                }
                int start = i;
                while (i < text.length() && Character.isJavaIdentifierPart(text.charAt(i))) {
                    i++;
                }
                if (i > start) {
                    out.add(text.substring(start, i));
                }
            }
        }
        return out;
    }

    /** パッケージのフォルダにある、名前の違うファイルのうち、その単純名の型を書いていそうなもの */
    List<Path> otherTypeFiles(String pkg, String simpleName) {
        if (otherTypes == null) {
            otherTypes = new HashMap<>();
            for (Path f : allFiles) {
                String name = f.getFileName().toString();
                for (String type : typeNames(textOnce(f))) {
                    if (!name.equals(type + ".java")) {
                        otherTypes.computeIfAbsent(type, k -> new ArrayList<>()).add(f);
                    }
                }
            }
        }
        List<Path> files = otherTypes.getOrDefault(simpleName, List.of());
        if (files.isEmpty()) {
            return files;
        }
        List<Path> inPackage = filesInPackageDir(pkg.replace('.', '/'));
        return files.stream().filter(f -> inPackage.contains(f) || !pkg.isEmpty() && writtenPackage(f).equals(pkg)).toList();
    }

    /** 単純名でクラスを探す。同じ名前のクラスが複数あるときは、パッケージ名が近いものを優先する。 */
    public Optional<TypeLocation> findType(String simpleName, String preferPackage) {
        List<Path> files = bySimpleName.getOrDefault(simpleName, List.of());
        TypeLocation best = null;
        for (Path f : files) {
            Optional<CompilationUnit> cu = parse(f);
            if (cu.isEmpty()) {
                continue;
            }
            String pkg = cu.get().getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
            TypeDeclaration<?> t = typeIn(cu.get(), simpleName);
            if (t != null) {
                TypeLocation loc = new TypeLocation(f, cu.get(), t);
                if (pkg.equals(preferPackage)) {
                    return Optional.of(loc);
                }
                if (best == null) {
                    best = loc;
                }
            }
        }
        if (best == null && files.isEmpty()) {
            return findNested(simpleName, preferPackage);
        }
        return Optional.ofNullable(best);
    }

    /**
     * その単純名のファイルが無いときに、パッケージのフォルダのファイルから、入れ子のクラスか、ファイルの名前と違う
     * トップレベルのクラスを探す（テストのクラスの中に書いたエンティティの {@code static class PilotTag} など）。
     * パッケージの代わりに外側のクラスの名前（{@code p.Outer}）を渡したときは、そのクラスの中から探す
     */
    private Optional<TypeLocation> findNested(String simpleName, String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return Optional.empty();
        }
        return nested.computeIfAbsent(pkg + "#" + simpleName, k -> searchNested(simpleName, pkg)
                .or(() -> searchOuter(simpleName, pkg)));
    }

    private Optional<TypeLocation> searchOuter(String simpleName, String outerName) {
        int dot = outerName.lastIndexOf('.');
        String outer = outerName.substring(dot + 1);
        String pkg = dot < 0 ? "" : outerName.substring(0, dot);
        for (Path f : bySimpleName.getOrDefault(outer, List.of())) {
            Optional<CompilationUnit> cu = parse(f);
            if (cu.isEmpty() || !packageOf(cu.get()).equals(pkg)) {
                continue;
            }
            for (TypeDeclaration<?> t : cu.get().findAll(TypeDeclaration.class)) {
                if (t.getNameAsString().equals(simpleName)
                        && t.getParentNode().orElse(null) instanceof TypeDeclaration<?> o
                        && o.getNameAsString().equals(outer)) {
                    return Optional.of(new TypeLocation(f, cu.get(), t));
                }
            }
        }
        return Optional.empty();
    }

    /** ソースの文字列に、型 name の宣言があるかもしれないか。class などの言葉（かコメントの終わり）のあとに name がある所を探す */
    static boolean mayDeclare(String text, String name) {
        for (int at = text.indexOf(name); at >= 0; at = text.indexOf(name, at + 1)) {
            int end = at;
            while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
                end--;
            }
            if (end < at && end > 0) {
                if (text.charAt(end - 1) == '/') {
                    return true;
                }
                String before = text.substring(Math.max(0, end - 9), end);
                if (before.endsWith("class") || before.endsWith("interface") || before.endsWith("enum")
                        || before.endsWith("record")) {
                    return true;
                }
            }
        }
        return false;
    }

    private Optional<TypeLocation> searchNested(String simpleName, String pkg) {
        // パッケージとフォルダの名前が合わないファイルに書いた型も探す
        java.util.Set<Path> files = new java.util.LinkedHashSet<>(filesInPackageDir(pkg.replace('.', '/')));
        files.addAll(otherTypeFiles(pkg, simpleName));
        for (Path f : files) {
            if (!mayDeclare(textOnce(f), simpleName)) {
                // その名前の型を宣言していないファイルは解析しない
                continue;
            }
            Optional<CompilationUnit> cu = parse(f);
            if (cu.isEmpty() || !packageOf(cu.get()).equals(pkg)) {
                continue;
            }
            TypeDeclaration<?> t = typeIn(cu.get(), simpleName);
            if (t != null) {
                return Optional.of(new TypeLocation(f, cu.get(), t));
            }
        }
        return Optional.empty();
    }

    /** ファイルごとの {@link #folder}。はじめて使うときに作る */
    private String[] folderOf;
    /** パッケージのフォルダごとの、そのフォルダのファイル（allFiles の順） */
    private final Map<String, List<Path>> packageDirFiles = new HashMap<>();

    /**
     * パッケージのフォルダ（dir）にあるファイル。入れ子のクラスを探すたびにすべてのファイルのフォルダを作り直すと、
     * 大きなプロジェクトでは読み込みの時間の多くを占めていた
     */
    private List<Path> filesInPackageDir(String dir) {
        if (folderOf == null) {
            folderOf = new String[allFiles.size()];
            for (int i = 0; i < folderOf.length; i++) {
                folderOf[i] = folder(allFiles.get(i));
            }
        }
        return packageDirFiles.computeIfAbsent(dir, d -> {
            List<Path> out = new ArrayList<>();
            for (int i = 0; i < folderOf.length; i++) {
                if (inPackageDir(folderOf[i], d)) {
                    out.add(allFiles.get(i));
                }
            }
            return out;
        });
    }

    /**
     * ファイルの中の、型の名前と型（入れ子の型を含む。同じ名前なら先に書いた型）。型を探すたびに構文木の全体をたどると、
     * 大きなプロジェクトでは読み込みの時間の多くを占めていた。構文木に持たせるので、構文木を捨てれば一緒に消える
     */
    private static final DataKey<Map<String, TypeDeclaration<?>>> TYPES = new DataKey<>() {
    };

    /** 画面からの要求が並んで読むので、ほかから見えるようになる前の、解析した直後に作る */
    private static void indexTypes(CompilationUnit unit) {
        unit.setData(TYPES, typesOf(unit));
    }

    private static Map<String, TypeDeclaration<?>> typesOf(CompilationUnit unit) {
        Map<String, TypeDeclaration<?>> types = new HashMap<>();
        for (TypeDeclaration<?> t : unit.findAll(TypeDeclaration.class)) {
            types.putIfAbsent(t.getNameAsString(), t);
        }
        return types;
    }

    /** ファイルの中の、その単純名の型。入れ子の型も探し、同じ名前なら先に書いた型を返す。無ければ null */
    static TypeDeclaration<?> typeIn(CompilationUnit unit, String simpleName) {
        return (unit.containsData(TYPES) ? unit.getData(TYPES) : typesOf(unit)).get(simpleName);
    }

    private static String packageOf(CompilationUnit unit) {
        return unit.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
    }

    /** 解析したファイルの中の型の場所。 */
    public Optional<TypeLocation> locate(CompilationUnit unit, TypeDeclaration<?> type) {
        Path file = fileOf.get(unit);
        if (file == null && unit.containsData(FILE)) {
            file = unit.getData(FILE);
        }
        return file == null ? Optional.empty() : Optional.of(new TypeLocation(file, unit, type));
    }

    /** クラスと、それを書いたファイル。 */
    public record TypeLocation(Path file, CompilationUnit unit, TypeDeclaration<?> type) {
    }
}
