package javasqlsearch.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javasqlsearch.xml.XNode;

/**
 * mapper の文（XML の要素か、アノテーションの &lt;script&gt;）を SQL の文字列に展開する。
 *
 * <p>実行時のパラメータは分からないので、表示と検索に使う SQL は、動的 SQL（if / choose / foreach など）の
 * すべての分岐を残して展開する。構文解析に使う SQL は、choose の分岐ごとに 1 つずつ作る
 * （すべての分岐をつなげると、ORDER BY が 2 回続くような、文法に合わない SQL になるため）。
 *
 * <p>${...} は、MyBatis と同じく、mybatis-config.xml の properties の値と、include の property の値で置き換える。
 */
public final class SqlResolver {

    /** 参照できる sql 要素。 */
    public record Fragment(String namespace, XNode node, String databaseId, String location) {
    }

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]+)\\}");
    private static final List<String> WHERE_PREFIXES = List.of(
            "AND ", "OR ", "AND\n", "OR\n", "AND\r", "OR\r", "AND\t", "OR\t");
    /**
     * 分岐（choose の when と otherwise、同時には真にならない if の値）の組み合わせがこの数までなら、すべての組み合わせを
     * 構文解析する。これより多ければ、どの分岐も 1 回は入るように選んだ組み合わせだけを構文解析する
     */
    private static final int MAX_COMBINATIONS = 16;
    /** 構文解析に使う SQL を作る回数の上限。これでも入らない分岐があれば、警告に出す。 */
    private static final int MAX_RENDERS = 64;

    private final Map<String, List<Fragment>> fragments;
    private final Map<String, String> configVariables;
    /** 設定ファイルやプロファイルによって値が違う ${...} の、configVariables に入れたもののほかの値 */
    private final Map<String, List<String>> alternatives;
    private final boolean defaultValueEnabled;
    private final Consumer<String> warn;

    /**
     * @param fragments       「namespace.id」ごとの sql 要素（databaseId 違いで複数ある）
     * @param configVariables mybatis-config.xml の properties の値
     * @param warn            警告を受け取る
     */
    public SqlResolver(Map<String, List<Fragment>> fragments, Map<String, String> configVariables,
                       Consumer<String> warn) {
        this(fragments, configVariables, Map.of(), warn);
    }

    /**
     * @param alternatives 設定ファイルやプロファイルによって値が違う ${...} の、configVariables に入れたもののほかの値。
     *                     ほかの値を入れた SQL も構文解析に使う SQL に含める
     */
    public SqlResolver(Map<String, List<Fragment>> fragments, Map<String, String> configVariables,
                       Map<String, List<String>> alternatives, Consumer<String> warn) {
        this.fragments = fragments;
        this.configVariables = configVariables;
        this.alternatives = alternatives;
        this.defaultValueEnabled = "true".equalsIgnoreCase(
                configVariables.get("org.apache.ibatis.parsing.PropertyParser.enable-default-value"));
        this.warn = warn;
    }

    /**
     * 展開の結果。
     *
     * @param annotated 条件をコメントで残した SQL
     * @param plain     条件のコメントを除いた SQL
     * @param variants  構文解析に使う SQL。choose の分岐ごとに 1 つ
     */
    public record Resolved(String annotated, String plain, List<String> variants) {
    }

    public Resolved resolve(String namespace, XNode statement, String location, String databaseId) {
        return resolve(namespace, statement, location, databaseId, false);
    }

    /**
     * @param script アノテーションの &lt;script&gt; なら true。MyBatis は &lt;script&gt; を DTD で検証しないので、
     *               choose の外の when と otherwise を受け付ける（mapper XML では DTD の検証で読み込みエラーになる）
     */
    public Resolved resolve(String namespace, XNode statement, String location, String databaseId, boolean script) {
        String annotated = new Renderer(namespace, location, databaseId, true, null, true, script)
                .renderChildren(statement, configVariables);
        String plain = new Renderer(namespace, location, databaseId, false, null, false, script)
                .renderChildren(statement, configVariables);
        List<String> variants = new ArrayList<>();
        Set<String> merged = new LinkedHashSet<>();
        Choices choices = choices(namespace, statement, location, databaseId, script);
        if (choices.uncovered() > 0) {
            warn.accept(location + ": 動的 SQL の分岐が多いので、構文解析に使う SQL を " + choices.picks().size()
                    + " 通りで打ち切りました。" + choices.uncovered() + " 個の分岐（choose の when と otherwise、"
                    + "同時には真にならない if）は構文解析していないので、そこにだけ書いたテーブルと列は、テーブルの検索、CRUD 表、"
                    + "列の使われ方の表に入っていません（SQL の文字の検索では見つかります）");
        } else if (choices.combinations() > choices.picks().size()) {
            warn.accept(location + ": 動的 SQL の分岐の組み合わせが " + (choices.combinations() == Long.MAX_VALUE ? "とても多い"
                    : choices.combinations() + " 通りある") + "ので、どの分岐も 1 回は入る " + choices.picks().size()
                    + " 通りだけを構文解析しました。分岐ごとに別名やテーブルを変えていると、列のテーブルが組み合わせによって"
                    + "変わり、構文解析しなかった組み合わせの列のテーブルは、列の使われ方の表に入っていないことがあります");
        }
        // 設定ファイルやプロファイルによって値が違う ${...} は、ほかの値を入れた SQL も、分岐の組み合わせごとに作る
        List<Map<String, String>> varsList = new ArrayList<>();
        varsList.add(configVariables);
        varsList.addAll(alternativeVariables());
        for (Map<String, String> vars : varsList) {
            for (Pick pick : choices.picks()) {
                Renderer r = new Renderer(namespace, location, databaseId, false, pick, false, script);
                String sql = SqlText.format(r.renderChildren(statement, vars));
                if (!variants.contains(sql)) {
                    variants.add(sql);
                }
                merged.addAll(r.merged);
            }
        }
        if (!merged.isEmpty()) {
            warn.accept(location + ": <where>、<set>、<trim> の中に、前後に空白の無い要素があります。MyBatis はこの中の部品の間に"
                    + "空白を入れないので、組み立てた SQL では「" + String.join("」「", merged)
                    + "」のように語がつながり、意図した SQL になりません。if などの中身の前後に空白か改行を入れてください");
        }
        return new Resolved(SqlText.format(annotated), SqlText.format(plain), variants);
    }

    /**
     * 構文解析に使う分岐の選び方。choose ごとに選ぶ分岐の番号と、同時には真にならない if の名前に当てる値。
     * 書いていない choose は先頭の分岐を使う
     */
    private record Pick(Map<XNode, Integer> chooses, Map<String, IfConditions.Value> subjects) {
        Pick with(XNode choose, int branch) {
            Map<XNode, Integer> c = new IdentityHashMap<>(chooses);
            c.put(choose, branch);
            return new Pick(c, subjects);
        }

        Pick with(String subject, IfConditions.Value value) {
            Map<String, IfConditions.Value> v = new HashMap<>(subjects);
            v.put(subject, value);
            return new Pick(chooses, v);
        }
    }

    /**
     * @param picks        構文解析に使う分岐の選び方
     * @param uncovered    どの選び方にも入らなかった分岐の数
     * @param combinations 分岐の組み合わせの数。long に入らなければ Long.MAX_VALUE
     */
    private record Choices(List<Pick> picks, int uncovered, long combinations) {
    }

    /**
     * 構文解析に使う分岐の選び方を決める。組み合わせが {@link #MAX_COMBINATIONS} までなら、すべての組み合わせを選ぶ。
     * 多ければ、まだ入っていない分岐を 1 つずつ選ぶ。入れ子の choose の分岐は、外の choose でその choose に届いた
     * 選び方をもとにして選ぶので、外の分岐の番号と内の分岐の番号が違っても入る
     */
    private Choices choices(String namespace, XNode statement, String location, String databaseId, boolean script) {
        Pick empty = new Pick(new IdentityHashMap<>(), Map.of());
        Renderer first = new Renderer(namespace, location, databaseId, false, empty, false, script);
        first.renderChildren(statement, configVariables);
        // choose を使わずに、同時には真にならない if を並べていれば、名前に値を 1 つずつ当てて、その値で真になる if だけを残す
        Map<String, List<IfConditions.Value>> exclusive = IfConditions.exclusiveSubjects(first.tests);
        // 見つけた choose と、その choose に届いた選び方
        Map<XNode, Integer> sizes = new IdentityHashMap<>();
        Map<XNode, Pick> reachedBy = new IdentityHashMap<>();
        Map<XNode, Set<Integer>> covered = new IdentityHashMap<>();
        Map<String, Set<IfConditions.Value>> coveredValues = new HashMap<>();
        List<Pick> picks = new ArrayList<>();
        Set<Pick> done = new HashSet<>();
        Consumer<Pick> render = pick -> {
            if (!done.add(pick)) {
                return;
            }
            Renderer r = pick == empty ? first : new Renderer(namespace, location, databaseId, false, pick, false, script);
            if (r != first) {
                r.renderChildren(statement, configVariables);
            }
            picks.add(pick);
            r.chosen.forEach((choose, branch) -> {
                sizes.putIfAbsent(choose, r.sizes.get(choose));
                reachedBy.putIfAbsent(choose, pick);
                covered.computeIfAbsent(choose, k -> new HashSet<>()).add(branch);
            });
            pick.subjects().forEach((k, v) -> coveredValues.computeIfAbsent(k, x -> new HashSet<>()).add(v));
        };
        Pick start = empty;
        if (!exclusive.isEmpty()) {
            Map<String, IfConditions.Value> firstValues = new HashMap<>();
            exclusive.forEach((k, v) -> firstValues.put(k, v.get(0)));
            start = new Pick(new IdentityHashMap<>(), firstValues);
        } else {
            picks.add(empty);
            done.add(empty);
            first.chosen.forEach((choose, branch) -> {
                sizes.putIfAbsent(choose, first.sizes.get(choose));
                reachedBy.putIfAbsent(choose, empty);
                covered.computeIfAbsent(choose, k -> new HashSet<>()).add(branch);
            });
        }
        render.accept(start);
        // 組み合わせが少なければ、すべての組み合わせを作る。作った SQL で入れ子の choose が見つかれば、もう一度数える
        long total = 1;
        for (int known = -1; known != sizes.size(); ) {
            known = sizes.size();
            total = combinations(sizes, exclusive);
            if (total > MAX_COMBINATIONS) {
                break;
            }
            List<Pick> all = new ArrayList<>(List.of(new Pick(new IdentityHashMap<>(), Map.of())));
            for (Map.Entry<XNode, Integer> e : new ArrayList<>(sizes.entrySet())) {
                List<Pick> next = new ArrayList<>();
                for (Pick p : all) {
                    for (int b = 0; b < e.getValue(); b++) {
                        next.add(p.with(e.getKey(), b));
                    }
                }
                all = next;
            }
            for (Map.Entry<String, List<IfConditions.Value>> e : exclusive.entrySet()) {
                List<Pick> next = new ArrayList<>();
                for (Pick p : all) {
                    for (IfConditions.Value v : e.getValue()) {
                        next.add(p.with(e.getKey(), v));
                    }
                }
                all = next;
            }
            for (Pick p : all) {
                render.accept(p);
            }
        }
        // まだ入っていない分岐を 1 つずつ選ぶ
        boolean progress = true;
        while (progress && picks.size() < MAX_RENDERS) {
            progress = false;
            for (Map.Entry<String, List<IfConditions.Value>> e : exclusive.entrySet()) {
                for (IfConditions.Value v : e.getValue()) {
                    if (picks.size() < MAX_RENDERS
                            && !coveredValues.getOrDefault(e.getKey(), Set.of()).contains(v)) {
                        render.accept(start.with(e.getKey(), v));
                        progress = true;
                    }
                }
            }
            for (XNode choose : new ArrayList<>(sizes.keySet())) {
                for (int b = 0; b < sizes.get(choose); b++) {
                    if (picks.size() < MAX_RENDERS && !covered.get(choose).contains(b)) {
                        int before = picks.size();
                        render.accept(reachedBy.get(choose).with(choose, b));
                        // 同じ選び方をすでに作っていれば、その分岐は外の選び方では入らない（同じ選び方を繰り返さない）
                        progress |= picks.size() > before;
                    }
                }
            }
        }
        int uncovered = 0;
        for (Map.Entry<XNode, Integer> e : sizes.entrySet()) {
            uncovered += e.getValue() - covered.get(e.getKey()).size();
        }
        for (Map.Entry<String, List<IfConditions.Value>> e : exclusive.entrySet()) {
            uncovered += e.getValue().size() - coveredValues.getOrDefault(e.getKey(), Set.of()).size();
        }
        // 1 つずつ選ぶあいだに入れ子の choose が見つかれば、組み合わせの数が増える
        return new Choices(picks, uncovered, Math.max(total, combinations(sizes, exclusive)));
    }

    /** choose の分岐の数と、同時には真にならない if の名前に当てる値の数を掛けた数。long に入らなければ Long.MAX_VALUE */
    private static long combinations(Map<XNode, Integer> sizes, Map<String, List<IfConditions.Value>> exclusive) {
        long total = 1;
        List<Integer> counts = new ArrayList<>(sizes.values());
        exclusive.values().forEach(v -> counts.add(v.size()));
        for (int n : counts) {
            if (n > 0 && total > Long.MAX_VALUE / n) {
                return Long.MAX_VALUE;
            }
            total *= Math.max(1, n);
        }
        return total;
    }

    /** アノテーションに書いた、&lt;script&gt; でない SQL の ${...} を置き換える。 */
    public String substituteConfig(String text) {
        return substitute(text, configVariables);
    }

    /**
     * 設定ファイルやプロファイルによって値が違う ${...} に、ほかの値を入れた SQL。{@link #substituteConfig} と同じ SQL になるものは含めない
     */
    public List<String> substituteAlternatives(String text) {
        String base = substitute(text, configVariables);
        List<String> out = new ArrayList<>();
        for (Map<String, String> vars : alternativeVariables()) {
            String sql = substitute(text, vars);
            if (!sql.equals(base) && !out.contains(sql)) {
                out.add(sql);
            }
        }
        return out;
    }

    /**
     * ほかの値を入れた ${...} の値の一覧。値の数がいちばん多い ${...} の数だけ作り、どの値もどれかに入るように、
     * ${...} ごとに値を 1 つずつ順に進める
     */
    private List<Map<String, String>> alternativeVariables() {
        int count = alternatives.values().stream().mapToInt(List::size).max().orElse(0);
        List<Map<String, String>> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Map<String, String> vars = new HashMap<>(configVariables);
            for (Map.Entry<String, List<String>> e : alternatives.entrySet()) {
                vars.put(e.getKey(), e.getValue().get(Math.min(i, e.getValue().size() - 1)));
            }
            out.add(vars);
        }
        return out;
    }

    private final class Renderer {
        private final String statementNamespace;
        private final String location;
        private final String databaseId;
        private final boolean annotate;
        /** null ならすべての分岐を残す。あれば、choose ごとにその分岐だけを使う。 */
        private final Pick pick;
        /** 分岐を選んだ choose と、選んだ分岐の番号。 */
        private final Map<XNode, Integer> chosen = new IdentityHashMap<>();
        /** 分岐を選んだ choose の分岐の数。 */
        private final Map<XNode, Integer> sizes = new IdentityHashMap<>();
        private final boolean reportWarnings;
        private final boolean script;
        private final Deque<String> includeStack = new ArrayDeque<>();
        private final Deque<String> namespaceStack = new ArrayDeque<>();
        /**
         * where、set、trim の中にいる深さ。MyBatis は、この中の部品（テキストや if の中身）を空白を入れずにつなげる
         * （TrimSqlNode の FilteredDynamicContext）。外では部品の間に空白を 1 つ入れる（DynamicContext）。
         */
        private int trimDepth;
        /** where などの中で、空白を入れずにつなげたためにつながった語（「1AND」など）。 */
        private final Set<String> merged = new LinkedHashSet<>();
        /** 名前に当てた値。この値で偽と決まる if は残さない。空なら、すべての if を残す。 */
        private final Map<String, IfConditions.Value> assignment;
        /** 展開した if の test。 */
        private final List<String> tests = new ArrayList<>();

        Renderer(String namespace, String location, String databaseId, boolean annotate, Pick pick,
                 boolean reportWarnings, boolean script) {
            this.assignment = pick == null ? Map.of() : pick.subjects();
            this.statementNamespace = namespace == null ? "" : namespace;
            this.location = location;
            this.databaseId = databaseId == null ? "" : databaseId;
            this.annotate = annotate;
            this.pick = pick;
            this.reportWarnings = reportWarnings;
            this.script = script;
            this.namespaceStack.push(this.statementNamespace);
        }

        String renderChildren(XNode parent, Map<String, String> vars) {
            StringBuilder sb = new StringBuilder();
            for (XNode child : parent.children()) {
                join(sb, renderNode(child, vars));
            }
            return sb.toString();
        }

        /**
         * 部品をつなげる。where などの中で、語と語のあいだに空白が無ければ、MyBatis と同じく空白を入れずにつなげる
         * （「1」と「AND」で「1AND」になる）。そのほかは読みやすいように空白を入れる（「#{id}」と「AND」の間など。
         * MyBatis は空白を入れないが、SQL の意味は変わらない）。条件をコメントで残す表示用の SQL では、いつも空白を入れる。
         */
        private void join(StringBuilder sb, String piece) {
            if (trimDepth == 0 || annotate || !joinsWords(sb, piece)) {
                append(sb, piece);
                return;
            }
            recordMerge(sb, piece);
            sb.append(piece);
        }

        private static boolean joinsWords(CharSequence before, String piece) {
            return before.length() > 0 && piece != null && !piece.isEmpty()
                    && isWordChar(before.charAt(before.length() - 1)) && isWordChar(piece.charAt(0));
        }

        /**
         * foreach の open、中身、close をつなげる。空白は足さないが、語と語がつながるところは、MyBatis と同じく
         * where などの外では空白を入れ、中では空白を入れずにつなげる。
         */
        private void glue(StringBuilder sb, String piece) {
            if (joinsWords(sb, piece)) {
                if (trimDepth == 0 || annotate) {
                    sb.append(' ');
                } else {
                    recordMerge(sb, piece);
                }
            }
            sb.append(piece);
        }

        /** つながる語（前の部品の最後の語と、次の部品の最初の語）を、警告に出すために残す。 */
        private void recordMerge(StringBuilder sb, String piece) {
            int from = sb.length();
            while (from > 0 && sb.length() - from < 15 && isWordChar(sb.charAt(from - 1))) {
                from--;
            }
            int to = 0;
            while (to < piece.length() && to < 15 && isWordChar(piece.charAt(to))) {
                to++;
            }
            merged.add(sb.substring(from) + piece.substring(0, to));
        }

        private String trimmed(XNode node, Map<String, String> vars) {
            trimDepth++;
            try {
                return renderChildren(node, vars);
            } finally {
                trimDepth--;
            }
        }

        private String renderNode(XNode node, Map<String, String> vars) {
            if (node.isText()) {
                return substitute(node.text(), vars);
            }
            switch (node.name()) {
                case "include":
                    return renderInclude(node, vars);
                case "if":
                    return renderIf(node, vars);
                case "choose":
                    return renderChoose(node, vars);
                case "where":
                    return trim(trimmed(node, vars), "WHERE", WHERE_PREFIXES, null, List.of());
                case "set":
                    // MyBatis の SetSqlNode は、先頭と末尾のどちらのカンマも取り除く
                    return trim(trimmed(node, vars), "SET", List.of(","), null, List.of(","));
                case "trim":
                    // 属性の ${...} も、include の property と mybatis-config.xml の properties の値で置き換える
                    return trim(trimmed(node, vars),
                            attrOrNull(node, "prefix", vars), splitOverrides(attrOrNull(node, "prefixOverrides", vars)),
                            attrOrNull(node, "suffix", vars), splitOverrides(attrOrNull(node, "suffixOverrides", vars)));
                case "foreach":
                    return renderForeach(node, vars);
                case "bind":
                    return annotate
                            ? comment("BIND " + attr(node, "name", vars) + " = " + attr(node, "value", vars))
                            : "";
                case "selectKey":
                    return renderSelectKey(node, vars);
                case "property":
                    return "";
                case "when":
                case "otherwise":
                    // <script> では choose の外でも受け付ける（when は if と同じ、otherwise は中身をそのまま使う）。
                    // mapper XML では DTD の検証で読み込みエラーになる
                    if (reportWarnings && !script) {
                        warn.accept(location + ": choose の外の <" + node.name() + "> は mapper XML では使えません"
                                + "（実行するとエラーになります）");
                    }
                    return node.name().equals("when") ? renderIf(node, vars) : renderChildren(node, vars);
                default:
                    // MyBatis は知らない要素があると読み込みに失敗する（mapper XML は DTD の検証で、
                    // <script> は「Unknown element <b> in SQL statement.」で）
                    if (reportWarnings) {
                        warn.accept(location + ": <" + node.name() + "> は MyBatis の SQL の中では使えない要素です"
                                + "（実行するとエラーになります）。ここでは中の文字だけを使いました");
                    }
                    return renderChildren(node, vars);
            }
        }

        private String renderIf(XNode node, Map<String, String> vars) {
            String test = attr(node, "test", vars);
            tests.add(test);
            if (!IfConditions.possible(test, assignment)) {
                return "";
            }
            return wrap("IF " + test, renderChildren(node, vars), "END IF");
        }

        private String renderInclude(XNode node, Map<String, String> vars) {
            String refid = attr(node, "refid", vars);
            Fragment fragment = findFragment(refid, namespaceStack.peek());
            if (fragment == null) {
                if (reportWarnings) {
                    warn.accept(location + ": include の参照先が見つかりません: refid=\"" + refid + "\"");
                }
                return comment("include が見つかりません: " + refid);
            }
            String key = qualify(fragment.namespace(), fragment.node().attr("id"));
            String expected = mybatisKey(refid);
            if (reportWarnings && !key.equals(expected)) {
                warn.accept(location + ": include の refid=\"" + refid + "\" は、MyBatis では「" + expected
                        + "」として探すので見つからず、実行するとエラーになります。ここでは「" + key + "」を使いました");
            }
            if (includeStack.contains(key)) {
                if (reportWarnings) {
                    warn.accept(location + ": include が循環しています: " + key);
                }
                return comment("include が循環しています: " + key);
            }
            Map<String, String> newVars = new HashMap<>(vars);
            for (XNode property : node.childElements("property")) {
                String name = property.attr("name");
                if (name != null) {
                    newVars.put(name, substitute(attr(property, "value"), vars));
                }
            }
            includeStack.push(key);
            namespaceStack.push(fragment.namespace() == null ? "" : fragment.namespace());
            try {
                String raw = renderChildren(fragment.node(), newVars);
                String body = SqlText.continueIndent(raw);
                if (trimDepth > 0 && !annotate && !raw.isBlank()) {
                    // 整えるときに消える前後の空白を残す。where などの中では、空白の有無で語がつながるかが変わる
                    body = (Character.isWhitespace(raw.charAt(0)) ? " " : "") + body
                            + (Character.isWhitespace(raw.charAt(raw.length() - 1)) ? " " : "");
                }
                String head = "INCLUDE " + key
                        + (fragment.databaseId().isEmpty() ? "" : " databaseId=" + fragment.databaseId());
                return wrap(head, body, "END INCLUDE");
            } finally {
                namespaceStack.pop();
                includeStack.pop();
            }
        }

        /**
         * MyBatis が探す名前（{@link #mybatisKey}）で探す。MyBatis は、入れ子の include でも、文のある mapper の
         * namespace を使う。見つからなければ、SQL を表示できるように、文の namespace を付けた名前と、参照元の
         * sql 要素の namespace を付けた名前でも探す（呼び出し元が、MyBatis では見つからないことを警告する）。
         * 同じ id の sql 要素が databaseId 違いで複数あれば、文の databaseId と同じもの、databaseId の無いもの、
         * の順に選ぶ。
         */
        private Fragment findFragment(String refid, String currentNamespace) {
            List<String> candidates = new ArrayList<>();
            candidates.add(mybatisKey(refid));
            candidates.add(qualify(statementNamespace, refid));
            candidates.add(qualify(currentNamespace, refid));
            for (String c : candidates) {
                List<Fragment> list = fragments.get(c);
                if (list == null || list.isEmpty()) {
                    continue;
                }
                for (Fragment f : list) {
                    if (!databaseId.isEmpty() && databaseId.equals(f.databaseId())) {
                        return f;
                    }
                }
                for (Fragment f : list) {
                    if (f.databaseId().isEmpty()) {
                        return f;
                    }
                }
                return list.get(0);
            }
            return null;
        }

        /** MyBatis（MapperBuilderAssistant#applyCurrentNamespace）が探す名前。. を含む refid はそのまま使う。 */
        private String mybatisKey(String refid) {
            return refid.contains(".") ? refid : qualify(statementNamespace, refid);
        }

        private String renderChoose(XNode node, Map<String, String> vars) {
            List<XNode> branches = new ArrayList<>();
            for (XNode child : node.children()) {
                if (!child.isText() && (child.name().equals("when") || child.name().equals("otherwise"))) {
                    branches.add(child);
                }
            }
            if (pick != null) {
                if (branches.isEmpty()) {
                    return "";
                }
                int b = Math.min(pick.chooses().getOrDefault(node, 0), branches.size() - 1);
                chosen.putIfAbsent(node, b);
                sizes.put(node, branches.size());
                return renderChildren(branches.get(b), vars);
            }
            StringBuilder sb = new StringBuilder();
            if (annotate) {
                append(sb, comment("CHOOSE"));
            }
            for (XNode child : branches) {
                if (annotate) {
                    append(sb, child.name().equals("when") ? comment("WHEN " + attr(child, "test", vars)) : comment("OTHERWISE"));
                }
                append(sb, renderChildren(child, vars));
            }
            if (annotate) {
                append(sb, comment("END CHOOSE"));
            }
            return sb.toString();
        }

        /** 句や条件の区切りだけの separator。要素が 1 つのときと、使うテーブルと列は変わらない */
        private static final java.util.regex.Pattern PLAIN_SEPARATOR = java.util.regex.Pattern.compile(
                "(?i)(?:[^\\p{L}_]|\\b(?:AND|OR|UNION|ALL|DISTINCT|INTERSECT|EXCEPT|MINUS)\\b)*");

        private String renderForeach(XNode node, Map<String, String> vars) {
            StringBuilder head = new StringBuilder("FOREACH");
            for (String key : List.of("collection", "item", "index", "separator", "nullable")) {
                String value = attrOrNull(node, key, vars);
                if (value != null) {
                    head.append(' ').append(key).append("=\"").append(value).append('"');
                }
            }
            String open = nullToEmpty(attrOrNull(node, "open", vars));
            String close = nullToEmpty(attrOrNull(node, "close", vars));
            String inner = renderChildren(node, vars);
            StringBuilder body = new StringBuilder(open);
            glue(body, inner);
            String separator = nullToEmpty(attrOrNull(node, "separator", vars));
            if (!annotate && !inner.isBlank() && !PLAIN_SEPARATOR.matcher(separator).matches()) {
                // separator に副問い合わせや条件を書いたときは、要素が 2 つのときの SQL にして、そのテーブルと列も読む
                body.append(separator).append(inner);
            }
            glue(body, close);
            return wrap(head.toString(), body.toString(), "END FOREACH");
        }

        private String renderSelectKey(XNode node, Map<String, String> vars) {
            if (!annotate) {
                return "";
            }
            String inner = new Renderer(statementNamespace, location, databaseId, false, null, false, script)
                    .renderChildren(node, vars);
            StringBuilder head = new StringBuilder("SELECTKEY");
            for (String key : List.of("order", "keyProperty", "keyColumn", "resultType", "statementType")) {
                if (node.attr(key) != null) {
                    head.append(' ').append(key).append('=').append(node.attr(key));
                }
            }
            return comment(head + ": " + SqlText.collapse(inner));
        }

        private String trim(String body, String prefix, List<String> prefixOverrides,
                            String suffix, List<String> suffixOverrides) {
            if (body.trim().isEmpty()) {
                return "";
            }
            String result = body;
            int start = SqlText.firstCodeIndex(result);
            if (start >= 0) {
                String upper = result.substring(start).toUpperCase(Locale.ROOT);
                boolean removed = false;
                for (String o : prefixOverrides) {
                    if (upper.startsWith(o)) {
                        result = result.substring(0, start) + result.substring(start + o.trim().length());
                        removed = true;
                        break;
                    }
                }
                if (!removed && reportWarnings) {
                    warnNotRemoved(result.substring(start), prefixOverrides, prefix);
                }
            }
            int end = SqlText.lastCodeIndex(result);
            if (end >= 0) {
                String upper = result.substring(0, end + 1).toUpperCase(Locale.ROOT);
                for (String o : suffixOverrides) {
                    String t = o.trim();
                    if (upper.endsWith(o) || (!t.isEmpty() && upper.endsWith(t))) {
                        int len = upper.endsWith(o) ? o.length() : t.length();
                        result = result.substring(0, end + 1 - len) + result.substring(end + 1);
                        break;
                    }
                }
            }
            StringBuilder sb = new StringBuilder();
            if (prefix != null && !prefix.isEmpty()) {
                sb.append(' ').append(prefix).append(' ');
            }
            sb.append(result);
            if (suffix != null && !suffix.isEmpty()) {
                sb.append(' ').append(suffix).append(' ');
            }
            return sb.toString();
        }

        /**
         * 「AND(」のように、取り除く語のあとに空白が無いと、MyBatis は取り除かない（prefixOverrides の「AND 」と一致しない）。
         * そのまま「WHERE AND(...」になるので警告する。
         */
        private void warnNotRemoved(String text, List<String> prefixOverrides, String prefix) {
            String upper = text.toUpperCase(Locale.ROOT);
            for (String o : prefixOverrides) {
                String word = o.trim();
                if (word.isEmpty() || !upper.startsWith(word) || upper.length() == word.length()) {
                    continue;
                }
                char next = upper.charAt(word.length());
                if (!isWordChar(next) && !Character.isWhitespace(next)) {
                    // 条件のコメント（/*END IF*/ など）は警告に含めない
                    String code = SqlText.collapse(text.replaceAll("/\\*.*?\\*/", " "));
                    String head = code.substring(0, Math.min(code.length(), word.length() + 10)).trim();
                    warn.accept(location + ": 先頭の「" + head + "」の " + word + " は、あとに空白が無いので MyBatis では取り除かれず、"
                            + "組み立てた SQL が「" + (prefix == null ? "" : prefix + " ") + head + "」のようになります。"
                            + word + " のあとに空白を入れてください");
                    return;
                }
            }
        }

        private String wrap(String head, String body, String tail) {
            if (!annotate) {
                return body;
            }
            StringBuilder sb = new StringBuilder();
            append(sb, comment(head));
            append(sb, body);
            append(sb, comment(tail));
            return sb.toString();
        }

        /** 条件などの印。画面の app.js はこの形を読んで条件の札にするので、印の語（IF、END IF など）を変えたら app.js の CONDITION_RE も直す */
        private String comment(String text) {
            return "/*" + text.replace("*/", "* /").replaceAll("\\s+", " ") + "*/";
        }
    }

    /** MyBatis と同じく、断片の間に空白を入れて、語がつながらないようにする。 */
    static void append(StringBuilder sb, String piece) {
        if (piece == null || piece.isEmpty()) {
            return;
        }
        if (sb.length() > 0 && !Character.isWhitespace(sb.charAt(sb.length() - 1))
                && !Character.isWhitespace(piece.charAt(0))) {
            sb.append(' ');
        }
        sb.append(piece);
    }

    private static String qualify(String namespace, String id) {
        return namespace == null || namespace.isEmpty() ? id : namespace + "." + id;
    }

    private static List<String> splitOverrides(String value) {
        List<String> list = new ArrayList<>();
        if (value == null) {
            return list;
        }
        for (String s : value.split("\\|")) {
            if (!s.isEmpty()) {
                list.add(s.toUpperCase(Locale.ROOT));
            }
        }
        return list;
    }

    /** ${名前} を置き換える。値の無い名前はそのまま残す（MyBatis の PropertyParser と同じ）。 */
    private String substitute(String text, Map<String, String> vars) {
        if (text == null) {
            return "";
        }
        if (vars.isEmpty() || !text.contains("${")) {
            return text;
        }
        Matcher m = VARIABLE.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1).trim();
            String value = vars.get(key);
            if (value == null && defaultValueEnabled) {
                int colon = key.indexOf(':');
                if (colon > 0) {
                    value = vars.getOrDefault(key.substring(0, colon), key.substring(colon + 1));
                }
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(value != null ? value : m.group()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String attr(XNode node, String key) {
        return nullToEmpty(node.attr(key));
    }

    private String attr(XNode node, String key, Map<String, String> vars) {
        return nullToEmpty(attrOrNull(node, key, vars));
    }

    /**
     * 属性の値。MyBatis と同じく、${...} を mybatis-config.xml の properties の値と、include の property の値
     * （include で差し込んだ sql 要素の中だけ）で置き換える。
     */
    private String attrOrNull(XNode node, String key, Map<String, String> vars) {
        String value = node.attr(key);
        return value == null ? null : substitute(value, vars);
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
