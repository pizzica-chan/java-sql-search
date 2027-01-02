package javasqlsearch.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import javasqlsearch.javasrc.Library;
import javasqlsearch.javasrc.LibraryMappers;
import javasqlsearch.javasrc.MybatisPlusMethods;
import javasqlsearch.model.Caller;
import javasqlsearch.model.LibraryType;
import javasqlsearch.model.UnresolvedCall;

/**
 * ライブラリが作る文（MyBatis-Plus の BaseMapper など）と、SQL の見つからない mapper の呼び出しを、読み込みの警告と、
 * 画面の「ここに入っていません」の注記に使う形にする
 */
final class LibraryReport {

    private LibraryReport() {
    }

    /**
     * 画面の注記で使う、ライブラリの型ごとの、ライブラリが作る文のテーブル（Wrapper に書いた SQL のテーブルも足す）と
     * メソッド。SQL を推定して一覧に入れたメソッド（made）は除き、除いて残らない mapper は返さない
     *
     * @param made           mapper ごとの、SQL を推定して文にしたメソッド（MyBatis-Plus の BaseMapper から受け継ぐ selectById など）
     * @param serviceMappers サービスの型ごとの、実装のクラスが使う mapper。受け継ぐメソッドを呼んだ所は、その mapper の文の
     *                       呼び出し元にしたので、mapper の文をすべて推定したサービスは返さない
     */
    static List<LibraryType> libraryTypes(LibraryMappers.Result library, Map<String, Set<String>> made,
                                          Map<String, Set<String>> serviceMappers) {
        List<LibraryType> out = new ArrayList<>();
        for (LibraryMappers.LibraryMapper m : library.mappers()) {
            Set<String> inferred = m.entity() != null ? made.getOrDefault(m.mapper(), Set.of()) : Set.of();
            LibraryType t = libraryType(m, library, inferred);
            if (inferred.isEmpty() || !t.generatedMethods().isEmpty()) {
                out.add(t);
            }
        }
        for (LibraryMappers.LibraryMapper m : library.services()) {
            if (!covered(m, made, serviceMappers)) {
                out.add(libraryType(m, library, Set.of()));
            }
        }
        return out;
    }

    /**
     * 動的なテーブル名を使うときは、推定したテーブルと実際のテーブルが違うことがあるので、テーブルを null にし、
     * SQL を推定したメソッドも残す。どの検索でも注記を出す
     */
    private static LibraryType libraryType(LibraryMappers.LibraryMapper m, LibraryMappers.Result library,
                                           Set<String> made) {
        List<String> wrapperTables = library.wrapperTables();
        boolean dynamic = library.dynamicTables() != null && m.library().infersTables();
        List<String> tables = null;
        if (m.table() != null && wrapperTables != null && !dynamic) {
            Set<String> all = new LinkedHashSet<>();
            all.add(m.table());
            all.addAll(wrapperTables);
            tables = List.copyOf(all);
        }
        Set<String> generated = new TreeSet<>(m.library().generatedMethods());
        generated.removeAll(m.declaredMethods());
        // Wrapper に書いた SQL のテーブルは推定した SQL に入らないので、そのテーブルがあるか分からなければ、
        // Wrapper を受け取るメソッドは残す
        boolean wrapperSql = wrapperTables == null || !wrapperTables.isEmpty();
        made.stream().filter(name -> !dynamic && (!wrapperSql || !MybatisPlusMethods.WRAPPER_METHODS.contains(name)))
                .forEach(generated::remove);
        return new LibraryType(m.mapper(), m.library().label(), tables, Set.copyOf(generated));
    }

    /**
     * ライブラリの型を継承した mapper とサービスのクラスと、MyBatis Generator の Example のクラスがあれば、読めない部分があることを
     * 警告する。MyBatis-Plus の BaseMapper から受け継ぐメソッドの SQL を推定したことは、対応の要らない説明なのでお知らせに書く。
     * ただし、推定した SQL に入らないテーブル（Wrapper に書いた SQL のテーブル、実行するときに変えるテーブル名、
     * 推定できなかったテーブル）があるときは、調べ漏れにつながるので警告に書く
     */
    static void warn(LibraryMappers.Result library, Map<String, Set<String>> made, List<String> warnings,
                     List<String> notes) {
        List<LibraryMappers.LibraryMapper> inferred = library.mappers().stream()
                .filter(m -> m.entity() != null && made.containsKey(m.mapper())).toList();
        if (!inferred.isEmpty()) {
            String gaps = wrapperNote(library) + dynamicNote(library);
            (gaps.isEmpty() ? notes : warnings).add("MyBatis-Plus の BaseMapper を継承した mapper が " + inferred.size()
                    + " 個あります（" + typeNames(inferred, library) + "）。受け継ぐメソッド（selectById など）の文は、エンティティの"
                    + "テーブルと列から MyBatis-Plus が実行する SQL を推定して、呼び出している所のあるものだけを一覧と "
                    + "CRUD 表に入れました。Wrapper や Map で渡す条件の列は入っていません。推定したテーブルと列が実際と"
                    + "違うときは、@TableName、@TableField と application.yml などの設定を見直してください"
                    + gaps);
        }
        List<LibraryMappers.LibraryMapper> rest = library.mappers().stream()
                .filter(m -> m.entity() == null || !made.containsKey(m.mapper())).toList();
        groupByLibrary(rest).forEach((lib, list) -> warnings.add(lib.label() + " の型を継承した mapper が "
                + list.size() + " 個あります（" + typeNames(list, library) + "）。継承するだけでライブラリが作る文（"
                + lib.exampleMethod() + " など）は、"
                + "SQL がソースに無いので、一覧と CRUD 表に出ません。この文を呼んでいる所は「SQL の見つからない mapper の呼び出し」"
                + "の警告に出します" + tableNote(lib, library)));
        List<String> rewriters = library.sqlRewriters();
        if (!rewriters.isEmpty()) {
            warnings.add("MyBatis-Plus の、実行するときに文へ条件を足すプラグイン（テナントかデータ権限）を使っています（"
                    + rewriters.get(0) + (rewriters.size() > 1 ? " ほか " + (rewriters.size() - 1) + " か所" : "")
                    + "）。足す列と条件（tenant_id = ? など）は SQL に書いていないので、XML や注釈の文も含めて、"
                    + "列の検索と列の使われ方の表に出ません");
        }
        if (!library.exampleClasses().isEmpty()) {
            warnings.add("MyBatis Generator の Example のクラスが " + library.exampleClasses().size() + " 個あります（"
                    + library.exampleClasses().get(0) + (library.exampleClasses().size() > 1 ? " ほか" : "")
                    + "）。Example で組み立てる条件（andNameEqualTo など）の列は、SQL には ${criterion.condition} としか"
                    + "書かれないので、列の検索と列の使われ方の表に出ません");
        }
    }

    /**
     * ライブラリのサービスの型（MyBatis-Plus の IService、ServiceImpl）を継承したクラスとインターフェースがあれば、
     * 受け継ぐメソッドの呼び出しをどう扱ったかを書く。実装のクラスの mapper の文をすべて推定したものは、
     * 受け継ぐメソッドを呼んだ所をその文の呼び出し元にしたので、そのことをお知らせに書く。そうでないものは、呼び出し元、
     * 影響範囲、CRUD 表に出ないので、警告に書く
     */
    static void warnServices(LibraryMappers.Result library, Map<String, Set<String>> made,
                             Map<String, Set<String>> serviceMappers, List<String> warnings, List<String> notes) {
        List<LibraryMappers.LibraryMapper> covered = library.services().stream()
                .filter(m -> covered(m, made, serviceMappers)).toList();
        if (!covered.isEmpty()) {
            notes.add("MyBatis-Plus のサービスの型（IService、ServiceImpl）を継承した型が " + covered.size() + " 個あります（"
                    + typeNames(covered, library) + "）。受け継ぐメソッド（getById、list、save など）を呼んだ所は、"
                    + "実装のクラスの型引数の mapper の文（selectById、selectList、insert など）の呼び出し元にしました。"
                    + "lambdaQuery() や query() で条件を組み立てて list() などで実行する所も、その文の呼び出し元にしました。"
                    + "組み立てた Wrapper をほかのメソッドに渡して実行する呼び出しは、どの文を実行するかを決めていないので、"
                    + "「SQL の見つからない mapper の呼び出し」の警告に出します");
        }
        List<LibraryMappers.LibraryMapper> rest = library.services().stream()
                .filter(m -> !covered(m, made, serviceMappers)).toList();
        groupByLibrary(rest).forEach((lib, list) -> warnings.add(lib.label() + " のサービスの型（"
                + list.stream().map(m -> simpleName(m.base())).distinct().collect(Collectors.joining("、"))
                + "）を継承したクラスが " + list.size() + " 個あります（" + typeNames(list, library)
                + "）。継承したメソッド（getById、list、save など）は、"
                + "ライブラリの中で mapper の文を呼ぶので、その呼び出しは呼び出し元、影響範囲、CRUD 表に出ません"
                + tableNote(lib, library)));
    }

    /** サービスの型の実装のクラスの mapper が分かり、その mapper の受け継ぐメソッドの文を推定したか */
    private static boolean covered(LibraryMappers.LibraryMapper service, Map<String, Set<String>> made,
                                   Map<String, Set<String>> serviceMappers) {
        Set<String> mappers = serviceMappers.getOrDefault(service.mapper(), Set.of());
        return service.library() == Library.MYBATIS_PLUS && !mappers.isEmpty() && made.keySet().containsAll(mappers);
    }

    /** 見つけた順のまま、ライブラリごとに分ける */
    private static Map<Library, List<LibraryMappers.LibraryMapper>> groupByLibrary(
            List<LibraryMappers.LibraryMapper> types) {
        Map<Library, List<LibraryMappers.LibraryMapper>> by = new LinkedHashMap<>();
        for (LibraryMappers.LibraryMapper m : types) {
            by.computeIfAbsent(m.library(), k -> new ArrayList<>()).add(m);
        }
        return by;
    }

    /** 型の名前を 5 個まで、推定したテーブルを付けて並べる（UserMapper: users） */
    private static String typeNames(List<LibraryMappers.LibraryMapper> list, LibraryMappers.Result library) {
        return list.stream().limit(5).map(m -> withTable(m, library)).collect(Collectors.joining("、"))
                + (list.size() > 5 ? " ほか" : "");
    }

    /** クラスの名前と、推定したテーブル（UserMapper: user）。テーブルを推定できないときは名前だけ */
    private static String withTable(LibraryMappers.LibraryMapper m, LibraryMappers.Result library) {
        if (!m.library().infersTables() || library.unknownReason() != null) {
            return simpleName(m.mapper());
        }
        return simpleName(m.mapper()) + ": " + (m.table() == null ? "テーブル不明" : m.table());
    }

    /** Wrapper に書いた SQL のテーブルは推定した SQL に入らないので、Wrapper を受け取るメソッドの注記の出し方を書く */
    private static String wrapperNote(LibraryMappers.Result library) {
        if (library.unknownReason() != null) {
            return "。Wrapper を受け取るメソッド（selectList など）の文は、画面の「ここに入っていません」の注記を、"
                    + "検索のテーブルの条件にかかわらずいつも出します（" + library.unknownReason() + "）";
        }
        if (library.wrapperTables().isEmpty()) {
            return "";
        }
        return "。Wrapper の inSql や apply などに書いた SQL の from と join のテーブル（" + names(library.wrapperTables())
                + "）は、推定した SQL に入っていません。このテーブルを指定した検索では Wrapper を受け取るメソッド"
                + "（selectList など）の文があるので、画面に「ここに入っていません」の注記を出します";
    }

    /** 動的なテーブル名を使うときは、推定したテーブルと実際のテーブルが違うことがあるので、注記をいつも出すことを書く */
    private static String dynamicNote(LibraryMappers.Result library) {
        if (library.dynamicTables() == null) {
            return "";
        }
        return "。実行するときにテーブル名を変えることがあるので、推定したテーブルは変える前の名前です。画面の"
                + "「ここに入っていません」の注記は検索のテーブルの条件にかかわらずいつも出します（"
                + library.dynamicTables() + "）";
    }

    /** テーブルを推定するライブラリでは、推定のしかたと、画面の注記の出し方を書く */
    private static String tableNote(Library lib, LibraryMappers.Result library) {
        if (!lib.infersTables()) {
            return "";
        }
        if (library.unknownReason() != null) {
            return "。テーブルを推定できないので、画面の「ここに入っていません」の注記は検索のテーブルの条件にかかわらず"
                    + "いつも出します（" + library.unknownReason() + "）";
        }
        String inferred = "。テーブルはエンティティの @TableName か、クラス名を小文字とアンダースコアにした名前に、"
                + "application.yml などの table-prefix と schema を付けて推定しました";
        if (library.dynamicTables() != null) {
            return inferred + dynamicNote(library);
        }
        List<String> wrapper = library.wrapperTables();
        return inferred + "。"
                + (wrapper.isEmpty() ? "" : "Wrapper の inSql や apply などに書いた SQL の from と join のテーブル（"
                        + names(wrapper) + "）も、どの mapper の文も使うものとします。")
                + "テーブルを指定した検索（table:user など）では、これらのテーブルと一致するときだけ、"
                + "画面に「ここに入っていません」の注記を出します。テーブル不明の mapper と、mapper に書いたメソッドの呼び出しは、"
                + "いつも注記に数えます。括弧の中の推定したテーブルが実際と違うと、関係のある検索でも注記が出ないので、"
                + "実際のテーブルと見比べてください";
    }

    /**
     * SQL の見つからない mapper の呼び出しを、mapper ごとにまとめて警告に出し、画面で数えるために返す。
     * キーは「namespace#メソッド名」か、SqlSession に渡した文の id
     */
    static List<UnresolvedCall> unresolvedCalls(Map<String, List<Caller>> calls, LibraryMappers.Result library,
                                                List<String> warnings) {
        List<UnresolvedCall> out = new ArrayList<>();
        for (Map.Entry<String, List<Caller>> e : calls.entrySet()) {
            String key = e.getKey();
            int hash = key.indexOf('#');
            boolean stringId = hash < 0;
            int split = stringId ? key.lastIndexOf('.') : hash;
            // namespace を省いた id には「.」が無い
            out.add(new UnresolvedCall(key.substring(0, Math.max(0, split)), key.substring(split + 1), stringId,
                    List.copyOf(e.getValue())));
        }
        Map<String, LibraryMappers.LibraryMapper> libraryOf = new HashMap<>();
        // MyBatis-Plus とほかのライブラリの両方を継承した mapper（MPJBaseMapper を継承したもの）では、
        // MyBatis-Plus の文は SQL を推定して一覧に入れたので、見つからない呼び出しはほかのライブラリの文として書く
        for (LibraryMappers.LibraryMapper m : library.mappers()) {
            libraryOf.merge(m.mapper(), m, (old, now) -> old.library() == Library.MYBATIS_PLUS ? now : old);
        }
        Set<String> services = new java.util.HashSet<>();
        for (LibraryMappers.LibraryMapper m : library.services()) {
            libraryOf.putIfAbsent(m.mapper(), m);
            services.add(m.mapper());
        }
        Map<String, List<UnresolvedCall>> byMapper = new LinkedHashMap<>();
        for (UnresolvedCall u : out) {
            byMapper.computeIfAbsent((u.stringId() ? "id:" : "") + u.namespace(), k -> new ArrayList<>()).add(u);
        }
        for (List<UnresolvedCall> list : byMapper.values()) {
            UnresolvedCall first = list.get(0);
            List<Caller> sites = list.stream().flatMap(u -> u.callers().stream()).toList();
            String methods = list.stream().limit(5).map(UnresolvedCall::method).collect(Collectors.joining("、"))
                    + (list.size() > 5 ? " ほか " + (list.size() - 5) + " 個" : "");
            String where = sites.stream().limit(3).map(c -> c.relativePath() + ":" + c.line())
                    .collect(Collectors.joining("、")) + (sites.size() > 3 ? " ほか" : "");
            LibraryMappers.LibraryMapper lib = first.stringId() ? null : libraryOf.get(first.namespace());
            String reason = first.namespace().startsWith("com.baomidou.")
                    ? "渡しているエンティティの型が分からないか、そのエンティティが読み込んだフォルダにありません"
                    : first.stringId() ? "jar の中の mapper の文か、id の誤りかもしれません"
                    : lib == null ? "ライブラリが作る文か、jar の中の mapper の文かもしれません"
                    : services.contains(first.namespace()) ? simpleName(first.namespace()) + " は "
                            + lib.library().label() + " の " + simpleName(lib.base()) + " を継承したサービスです。"
                            + "続けて呼ぶメソッド（list() や update() など）で実行する文が決まるので、どの文の呼び出しかを"
                            + "決めていません"
                    : libraryReason(simpleName(first.namespace()), lib, list);
            warnings.add((first.stringId()
                    ? "SQL の見つからない文の id: " + (first.namespace().isEmpty() ? "" : first.namespace() + " の ") + methods + " を SqlSession に渡しています"
                    : "SQL の見つからない mapper の呼び出し: " + simpleName(first.namespace()) + " の " + methods
                            + " を呼んでいます")
                    + "（" + sites.size() + " か所: " + where + "）。" + reason
                    + "。この呼び出しで使うテーブルは検索と CRUD 表に出ません");
        }
        return List.copyOf(out);
    }

    /** SqlSession に渡した文の id の値が決まらない呼び出しがあれば、その呼び出しが呼び出し元に入らないことを警告する */
    static void undeterminedIds(List<Caller> calls, List<String> warnings) {
        if (calls.isEmpty()) {
            return;
        }
        String where = calls.stream().limit(3).map(c -> c.relativePath() + ":" + c.line())
                .collect(Collectors.joining("、")) + (calls.size() > 3 ? " ほか" : "");
        warnings.add("文の id の値が決まらない SqlSession の呼び出しが " + calls.size() + " か所あります（" + where + "）。"
                + "メソッドの戻り値や引数から組み立てた id と、条件演算子の片方の値は読めないので、"
                + "この呼び出しはその id の文の呼び出し元と影響範囲に入りません");
    }

    /** 調べる途中で誤りが起きて、呼び出し元に入れられなかった呼び出しの警告 */
    static void failedCalls(List<Caller> calls, List<String> warnings) {
        if (calls.isEmpty()) {
            return;
        }
        List<String> places = calls.stream().map(c -> c.relativePath() + ":" + c.line()).distinct().toList();
        warnings.add("調べる途中で誤りが起きて、mapper の呼び出しかどうかを決められなかった所が " + places.size() + " か所あります（"
                + String.join("、", places.subList(0, Math.min(3, places.size()))) + (places.size() > 3 ? " ほか" : "")
                + "）。mapper の呼び出しなら、その文の呼び出し元と影響範囲に入っていません");
    }

    /**
     * 相手の型が決まらない式から文の id と同じ名前のメソッドを呼んでいる所があれば、mapper の呼び出しなら呼び出し元に
     * 入っていないことを警告する
     */
    static void untypedCalls(List<Caller> calls, List<String> warnings) {
        if (calls.isEmpty()) {
            return;
        }
        String where = calls.stream().limit(3).map(c -> c.relativePath() + ":" + c.line() + "（" + c.code() + "）")
                .collect(Collectors.joining("、")) + (calls.size() > 3 ? " ほか" : "");
        warnings.add("型が決まらない式から、文の id と同じ名前のメソッドを呼んでいる所が " + calls.size() + " か所あります（"
                + where + "）。mapper の呼び出しなら、その文の呼び出し元と影響範囲に入っていません");
    }

    /** ライブラリの型を継承した mapper の呼び出しの理由。mapper に書いたメソッドは、ライブラリが作る文と分けて書く */
    private static String libraryReason(String mapper, LibraryMappers.LibraryMapper lib, List<UnresolvedCall> calls) {
        List<String> declared = calls.stream().map(UnresolvedCall::method)
                .filter(lib.declaredMethods()::contains).toList();
        List<String> inherited = calls.stream().map(UnresolvedCall::method)
                .filter(n -> !lib.declaredMethods().contains(n)).toList();
        String libraryBase = lib.library().label() + " の " + simpleName(lib.base());
        if (declared.isEmpty()) {
            return mapper + " は " + libraryBase + " を継承しているので、ライブラリが起動時に作る文です";
        }
        return (inherited.isEmpty() ? "" : mapper + " は " + libraryBase + " を継承しているので、"
                + names(inherited) + " はライブラリが起動時に作る文です。")
                + names(declared) + " は " + mapper + " に書いたメソッドで、ライブラリが作る文ではありません。"
                + "jar の中の mapper の文か、SQL を書き忘れたメソッドかもしれません";
    }

    /** 名前を 5 個まで「、」でつなぐ */
    private static String names(List<String> names) {
        return names.stream().limit(5).collect(Collectors.joining("、")) + (names.size() > 5 ? " ほか" : "");
    }

    /** 単純名。入れ子の mapper の namespace（p.Outer$InnerMapper）は InnerMapper にする */
    private static String simpleName(String name) {
        return name.substring(Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1);
    }
}
