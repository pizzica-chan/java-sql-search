package javasqlsearch.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.awt.Desktop;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import javasqlsearch.core.Impact;
import javasqlsearch.export.ExportFormat;
import javasqlsearch.export.ExportHead;
import javasqlsearch.export.Json;
import javasqlsearch.export.Sheet;
import javasqlsearch.export.StatementExport;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.javasrc.MybatisPlusMethods;
import javasqlsearch.model.Caller;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlAnalysis;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.model.WrapperUse;
import javasqlsearch.search.Gaps;
import javasqlsearch.search.SearchQuery;

/**
 * 画面（HTML）と API を返す HTTP サーバー。
 *
 * <p>ほかの PC から接続できないように 127.0.0.1 だけで待ち受ける。さらに、同じ PC で開いたほかのサイトから
 * API を呼ばれないように、次の 2 つを確かめる。
 * <ul>
 *   <li>Host ヘッダーが 127.0.0.1 か localhost で、このサーバーのポートであること（DNS リバインディングを防ぐ）</li>
 *   <li>API の要求に、起動ごとに作る合言葉（X-Token ヘッダー）が付いていること。合言葉は画面の HTML に埋め込む。
 *       ほかのサイトは、別のオリジンの HTML を読めず、独自のヘッダーも付けられないので、合言葉を送れない</li>
 * </ul>
 */
final class WebServer {

    static final String APP_ID = "java-sql-search";
    private static final int MAX_HITS = 1000;
    private static final int MAX_TABLE_ROWS = 2000;
    private static final Set<String> ALL_TYPES = Set.of("SELECT", "INSERT", "UPDATE", "DELETE");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final HttpServer server;
    private final int port;
    private final String token;
    private final AppState state;
    private final Settings settings;
    private final Runnable onShutdown;

    private WebServer(HttpServer server, AppState state, Settings settings, Runnable onShutdown) {
        this.server = server;
        this.port = server.getAddress().getPort();
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        this.token = HexFormat.of().formatHex(bytes);
        this.state = state;
        this.settings = settings;
        this.onShutdown = onShutdown;
    }

    /** HTTP の要求を処理するスレッドの上限。これより多い要求は、前の要求が終わるまで待つ */
    static final int HTTP_THREADS = 32;

    /** preferredPort で待ち受ける。使われていれば、空いているポートを OS に選ばせる。 */
    static WebServer start(int preferredPort, AppState state, Settings settings, Runnable onShutdown)
            throws IOException {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        HttpServer http;
        try {
            http = HttpServer.create(new InetSocketAddress(loopback, preferredPort), 0);
        } catch (BindException e) {
            http = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
        }
        WebServer ws = new WebServer(http, state, settings, onShutdown);
        http.createContext("/", ws::handle);
        // 呼び出しの木を作り終えるのを待つ要求でスレッドが埋まらないように、スレッドは多めに用意する。
        // ブラウザが 1 つの宛先に同時につなぐ数（6 本ほど）を大きく超える要求は、スレッドを増やさずに待たせる。
        // 上限が無いと、重い検索や CSV の出力が同時にいくつも走り、メモリを使い切ることがある
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(HTTP_THREADS,
                HTTP_THREADS, 60, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "http");
                    t.setDaemon(true);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        http.setExecutor(pool);
        http.start();
        return ws;
    }

    int port() {
        return port;
    }

    void stop() {
        server.stop(0);
    }

    // ---- 要求の振り分け ----

    private void handle(HttpExchange ex) throws IOException {
        try {
            if (!hostAllowed(ex)) {
                sendText(ex, 403, "text/plain", "Forbidden");
                return;
            }
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if (method.equals("GET") && (path.equals("/") || path.equals("/index.html"))) {
                // 絞り込みの条件の名前は SearchQuery が決め、画面はページに埋め込んだ一覧を使う
                String syntax = Json.write(SearchQuery.syntax()).replace("</", "<\\/");
                String html = resource("index.html").replace("__TOKEN__", token).replace("__SYNTAX__", syntax);
                sendText(ex, 200, "text/html; charset=utf-8", html);
                return;
            }
            if (method.equals("GET") && (path.equals("/app.js") || path.equals("/app.css")
                    || path.equals("/favicon.svg"))) {
                String name = path.substring(1);
                String type = name.endsWith(".js") ? "text/javascript; charset=utf-8"
                        : name.endsWith(".css") ? "text/css; charset=utf-8" : "image/svg+xml";
                sendText(ex, 200, type, resource(name));
                return;
            }
            if (path.equals("/api/ping")) {
                // pid は、stop.bat がアプリの終わりを待つのに使う
                sendJson(ex, 200, Map.of("app", APP_ID, "pid", ProcessHandle.current().pid()));
                return;
            }
            if (!path.startsWith("/api/")) {
                sendText(ex, 404, "text/plain", "Not Found");
                return;
            }
            if (!tokenValid(ex) || !originAllowed(ex)) {
                sendJson(ex, 403, Map.of("error", "この画面は、アプリが開いたタブから操作してください。"));
                return;
            }
            Map<String, String> params = params(ex);
            boolean post = method.equals("POST");
            switch (path) {
                case "/api/state" -> sendJson(ex, 200, stateJson());
                case "/api/search" -> sendJson(ex, 200, search(params));
                case "/api/tables" -> sendJson(ex, 200, tables(params, MAX_TABLE_ROWS));
                case "/api/columns" -> sendJson(ex, 200, columns(params, MAX_TABLE_ROWS));
                case "/api/schema" -> sendJson(ex, 200, schema());
                case "/api/files" -> sendJson(ex, 200, files(params));
                case "/api/file" -> file(ex, params);
                case "/api/source" -> source(ex, params);
                case "/api/definition" -> definition(ex, params);
                case "/api/impact" -> impact(ex, params);
                case "/api/trace" -> trace(ex, params);
                case "/api/flow" -> flow(ex, params);
                case "/api/callers" -> graphCallers(ex, params);
                case "/api/varvalues" -> variableValues(ex, params);
                case "/api/statement" -> statement(ex, params);
                case "/api/warnings" -> warnings(ex);
                case "/api/export" -> export(ex, params);
                case "/api/load" -> requirePost(ex, post, () -> load(ex, params));
                case "/api/choose-folder" -> requirePost(ex, post, () -> chooseFolder(ex, params));
                case "/api/open" -> requirePost(ex, post, () -> open(ex, params));
                case "/api/reveal" -> requirePost(ex, post, () -> reveal(ex, params));
                case "/api/settings" -> requirePost(ex, post, () -> saveSettings(ex, params));
                case "/api/shutdown" -> requirePost(ex, post, () -> shutdown(ex));
                default -> sendJson(ex, 404, Map.of("error", "Not Found"));
            }
        } catch (CallGraphCache.StaleGenerationException e) {
            // ほかの要求の途中に読み込み直した。ほかの世代の要求と同じく 409 にして、画面に取り直してもらう
            try {
                sendJson(ex, 409, Map.of("error", "stale"));
            } catch (IOException ignored) {
                // 応答を返せないときは何もしない
            }
        } catch (BodyTooLargeException e) {
            try {
                sendJson(ex, 413, Map.of("error", e.getMessage()));
            } catch (IOException ignored) {
                // 応答を返せないときは何もしない
            }
        } catch (SearchQuery.TooSlowException e) {
            // 正規表現の検索を打ち切った。検索欄は入力の途中の正規表現も送るので、エラーではなく知らせとして返す
            try {
                sendJson(ex, 422, Map.of("error", e.getMessage()));
            } catch (IOException ignored) {
                // 応答を返せないときは何もしない
            }
        } catch (Exception e) {
            Log.error("要求の処理に失敗しました: " + ex.getRequestURI(), e);
            try {
                sendJson(ex, 500, Map.of("error", "アプリの中でエラーが起きました: " + e));
            } catch (IOException ignored) {
                // 応答を返せないときは何もしない
            }
        } finally {
            ex.close();
        }
    }

    private interface IoAction {
        void run() throws Exception;
    }

    private static void requirePost(HttpExchange ex, boolean post, IoAction action) throws Exception {
        if (!post) {
            sendJson(ex, 405, Map.of("error", "POST で送ってください。"));
            return;
        }
        action.run();
    }

    private boolean hostAllowed(HttpExchange ex) {
        String host = ex.getRequestHeaders().getFirst("Host");
        return host != null && (host.equals("127.0.0.1:" + port) || host.equalsIgnoreCase("localhost:" + port));
    }

    private boolean tokenValid(HttpExchange ex) {
        String given = ex.getRequestHeaders().getFirst("X-Token");
        return given != null && MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
    }

    private boolean originAllowed(HttpExchange ex) {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        return origin == null || origin.equals("http://127.0.0.1:" + port)
                || origin.equalsIgnoreCase("http://localhost:" + port);
    }

    // ---- API ----

    private Map<String, Object> stateJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        AppState.Snapshot snap = state.snapshot();
        m.put("loading", state.loading());
        m.put("progress", state.progress());
        m.put("loadingFolder", state.loadingFolder());
        m.put("error", state.error());
        if (snap != null) {
            LoadResult r = snap.result();
            m.put("generation", snap.generation());
            m.put("root", r.root().toString());
            m.put("statements", r.statements().size());
            m.put("mapperFiles", r.mapperFiles());
            m.put("javaFiles", r.javaFiles());
            long unparsed = r.statements().stream().filter(s -> !s.analysis().parsed()).count();
            m.put("unparsed", unparsed);
            m.put("warnings", r.warnings().size());
            m.put("notes", r.notes().size());
            // 読めていない呼び出しと条件。CRUD 表、列の使われ方、影響範囲の上に、結果に入っていないものがあることを出す
            m.put("unresolvedCalls", r.unresolvedCalls().stream().mapToInt(u -> u.callers().size()).sum());
            m.put("exampleClasses", r.exampleClasses());
            m.put("kotlinFiles", r.kotlinFiles());
            m.put("libraries", r.libraries());
            m.put("unreadableFiles", r.unreadableFiles());
            m.put("loadedAt", snap.loadedAt().format(TIME));
        }
        m.put("recentFolders", settings.recentFolders());
        m.put("editorCommand", settings.editorCommand());
        m.put("traceVariables", settings.traceVariables());
        return m;
    }

    private void load(HttpExchange ex, Map<String, String> params) throws IOException {
        String folder = cleanPath(params.getOrDefault("folder", ""));
        if (folder.isEmpty()) {
            sendJson(ex, 400, Map.of("error", "フォルダを指定してください。"));
            return;
        }
        Path root;
        try {
            root = Paths.get(folder).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            sendJson(ex, 400, Map.of("error", "フォルダのパスが正しくありません: " + folder));
            return;
        }
        if (!Files.isDirectory(root)) {
            sendJson(ex, 400, Map.of("error", (Files.exists(root)
                    ? "ファイルが指定されています。フォルダを指定してください: " : "フォルダが見つかりません: ") + root));
            return;
        }
        if (!state.startLoad(root, settings.traceVariables(), () -> settings.addRecentFolder(root.toString()))) {
            sendJson(ex, 409, Map.of("error", "前の読み込みがまだ終わっていません。終わってから、もう一度読み込んでください。"));
            return;
        }
        sendJson(ex, 200, stateJson());
    }

    /** エクスプローラーの「パスのコピー」で付く前後の " を取り除く。 */
    static String cleanPath(String s) {
        String t = s.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            t = t.substring(1, t.length() - 1).trim();
        }
        return t;
    }

    private void chooseFolder(HttpExchange ex, Map<String, String> params) throws Exception {
        String chosen = FolderChooser.choose(cleanPath(params.getOrDefault("current", "")));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("folder", chosen);
        sendJson(ex, 200, m);
    }

    private Map<String, Object> search(Map<String, String> params) {
        Map<String, Object> m = new LinkedHashMap<>();
        AppState.Snapshot snap = state.snapshot();
        if (snap == null) {
            m.put("generation", 0);
            m.put("total", 0);
            m.put("hits", List.of());
            return m;
        }
        SearchQuery query;
        try {
            query = query(params);
        } catch (PatternSyntaxException e) {
            m.put("generation", snap.generation());
            m.put("error", "正規表現が正しくありません: " + e.getDescription());
            return m;
        }
        m.put("gaps", gaps(snap.result(), query));
        Map<String, Integer> typeCounts = new LinkedHashMap<>();
        for (String t : List.of("SELECT", "INSERT", "UPDATE", "DELETE")) {
            typeCounts.put(t, 0);
        }
        List<SqlStatement> list = snap.result().statements();
        // 読み込んだフォルダにある書き方は、一致する文が無くても 0 件として入れる。画面は、ここにある書き方のボタンだけを出す
        Map<String, Integer> sourceCounts = new LinkedHashMap<>();
        for (SqlStatement s : list) {
            sourceCounts.put(s.source().group().keyword(), 0);
        }
        List<Integer> matched = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            SqlStatement s = list.get(i);
            if (!query.matchesIgnoringTypeAndSource(s)) {
                continue;
            }
            // 種類の件数は書き方で絞り込んだ文を、書き方の件数は種類で絞り込んだ文を数える。
            // ボタンを外しているあいだも、選び直すと何件増えるかが分かる
            boolean type = query.typeMatches(s);
            boolean source = query.sourceMatches(s);
            if (source) {
                typeCounts.merge(s.type(), 1, Integer::sum);
            }
            if (type) {
                sourceCounts.merge(s.source().group().keyword(), 1, Integer::sum);
            }
            if (type && source) {
                matched.add(i);
            }
        }
        // limit=0 なら件数だけを返す（条件を組み立てる画面で、当てはまる文の数を表示するのに使う）
        int limit = MAX_HITS;
        try {
            limit = Math.max(0, Math.min(MAX_HITS, Integer.parseInt(params.getOrDefault("limit", "" + MAX_HITS))));
        } catch (NumberFormatException e) {
            // 数でなければ上限まで返す
        }
        // 上限で切る前に並べ替える。画面で並べ替えると、返した上限の件数の中だけが並ぶ
        if (limit > 0) {
            sortMatches(matched, list, params.getOrDefault("sort", "file"));
        }
        int total = matched.size();
        List<Map<String, Object>> hits = new ArrayList<>();
        for (int i : matched) {
            SqlStatement s = list.get(i);
            if (hits.size() >= limit) {
                break;
            }
            SearchQuery.Snippet snippet = query.snippet(s.searchText(), 40, 100);
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("idx", i);
            h.put("type", s.type());
            h.put("namespace", s.namespace());
            h.put("id", s.id());
            h.put("source", s.source().name());
            h.put("sourceLabel", s.source().label());
            h.put("sourceKey", s.source().keyword());
            h.put("databaseId", s.databaseId());
            h.put("parsed", s.analysis().parsed());
            h.put("heuristic", s.analysis().heuristic());
            h.put("tables", tablesJson(s.analysis()));
            h.put("file", s.relativePath());
            h.put("line", s.startLine());
            h.put("snippet", snippet.text());
            h.put("ranges", snippet.ranges());
            if (!s.variables().isEmpty()) {
                h.put("vars", GraphJson.variablesSummary(s.variables()));
            }
            hits.add(h);
        }
        m.put("generation", snap.generation());
        m.put("total", total);
        m.put("all", list.size());
        m.put("typeCounts", typeCounts);
        m.put("sourceCounts", sourceCounts);
        m.put("truncated", total > hits.size());
        m.put("problems", SearchQuery.problems(params.getOrDefault("q", ""), options(params).mode()));
        m.put("hits", hits);
        return m;
    }

    private static final List<String> TYPE_ORDER = List.of("SELECT", "INSERT", "UPDATE", "DELETE");

    /**
     * 一致した文の番号を、sort の指定（file / id / type）の順に並べ替える。どれも同じ順位ならファイルの順にする。
     * 画面は、続いて並ぶ同じファイル（id の順では同じ namespace）の文を 1 つの見出しにまとめるので、離れないように並べる。
     * 読み込んだ順のままだと、アノテーションの文と MyBatis-Plus が作る文が、同じファイルでも離れる
     */
    static void sortMatches(List<Integer> matched, List<SqlStatement> list, String sort) {
        // ファイルは、そのファイルの文が最初に出てくる順に並べる
        Map<String, Integer> files = new HashMap<>();
        for (int i = 0; i < list.size(); i++) {
            files.putIfAbsent(list.get(i).relativePath(), i);
        }
        Comparator<Integer> byFile = Comparator.comparingInt((Integer i) -> files.get(list.get(i).relativePath()))
                .thenComparingInt(i -> i);
        matched.sort(switch (sort) {
            case "id" -> Comparator.comparing((Integer i) -> list.get(i).namespace(), WebServer::compareNatural)
                    .thenComparing(i -> list.get(i).fullId(), WebServer::compareNatural).thenComparing(byFile);
            case "type" -> Comparator.comparingInt((Integer i) -> TYPE_ORDER.indexOf(list.get(i).type()))
                    .thenComparing(byFile);
            default -> byFile;
        });
    }

    /** 大文字と小文字を区別せず、続いた数字は数として比べる（find2 を find10 より前にする）。 */
    static int compareNatural(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            char x = a.charAt(i);
            char y = b.charAt(j);
            if (Character.isDigit(x) && Character.isDigit(y)) {
                int si = i;
                int sj = j;
                while (i < a.length() && Character.isDigit(a.charAt(i))) {
                    i++;
                }
                while (j < b.length() && Character.isDigit(b.charAt(j))) {
                    j++;
                }
                // 先頭の 0 を除いた桁数で比べ、同じなら文字で比べる（桁数の多い数でもあふれない）
                String nx = a.substring(si, i).replaceFirst("^0+(?=.)", "");
                String ny = b.substring(sj, j).replaceFirst("^0+(?=.)", "");
                int c = nx.length() != ny.length() ? Integer.compare(nx.length(), ny.length()) : nx.compareTo(ny);
                if (c != 0) {
                    return c;
                }
                continue;
            }
            int c = Character.compare(Character.toLowerCase(x), Character.toLowerCase(y));
            if (c != 0) {
                return c;
            }
            i++;
            j++;
        }
        int c = Integer.compare(a.length() - i, b.length() - j);
        // file1 と file01、A と a のように自然な順では同じになる名前も、別の名前として並べる（TreeMap のキーに使うので、
        // 0 を返すと 1 つにまとまる）
        return c != 0 ? c : a.compareTo(b);
    }

    private void statement(HttpExchange ex, Map<String, String> params) throws IOException {
        SqlStatement s = statementOf(ex, params);
        if (s == null) {
            return;
        }
        SearchQuery query;
        try {
            query = query(params);
        } catch (PatternSyntaxException e) {
            query = SearchQuery.compile("", options(params));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", s.type());
        m.put("namespace", s.namespace());
        m.put("id", s.id());
        m.put("fullId", s.fullId());
        m.put("file", s.file().toString());
        m.put("relativePath", s.relativePath());
        m.put("startLine", s.startLine());
        m.put("endLine", s.endLine());
        m.put("source", s.source().name());
        m.put("sourceLabel", s.source().label());
        m.put("sourceKey", s.source().keyword());
        m.put("databaseId", s.databaseId());
        m.put("notes", s.notes());
        List<Map<String, Object>> callers = new ArrayList<>();
        for (Caller c : s.callers()) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("relativePath", c.relativePath());
            cm.put("line", c.line());
            cm.put("method", c.method());
            cm.put("code", c.code());
            if (!c.via().isEmpty()) {
                cm.put("via", c.via());
            }
            if (!c.note().isEmpty()) {
                cm.put("note", c.note());
            }
            callers.add(cm);
        }
        // 呼び出しの木で見つけた呼び出しも足す（影響範囲や呼び出しの流れと同じ数にする）。
        // 木ができていなければ、画面が /api/callers で、できたあとに取り直す
        List<Map<String, Object>> more = graphCallers(state.snapshot(), parseLong(params.get("gen"), -1), s);
        if (more == null) {
            m.put("callersPending", true);
        } else {
            callers.addAll(more);
        }
        m.put("callers", callers);
        m.put("variables", s.variables().stream().map(GraphJson::variableJson).toList());
        List<Map<String, Object>> wrappers = new ArrayList<>();
        for (WrapperUse w : s.wrappers()) {
            Map<String, Object> wm = new LinkedHashMap<>();
            wm.put("path", w.caller().relativePath().replace('\\', '/'));
            wm.put("line", w.caller().line());
            wm.put("method", w.caller().method());
            wm.put("sqls", w.sqls());
            wm.put("unread", w.unread());
            wrappers.add(wm);
        }
        m.put("wrappers", wrappers);
        m.put("takesWrapper", s.source() == SqlStatement.Source.MYBATIS_PLUS
                && MybatisPlusMethods.WRAPPER_METHODS.contains(s.id()));
        SqlAnalysis a = s.analysis();
        Map<String, Object> analysis = new LinkedHashMap<>();
        analysis.put("parsed", a.parsed());
        analysis.put("heuristic", a.heuristic());
        analysis.put("error", a.error());
        analysis.put("variants", a.variants());
        analysis.put("failed", a.failed());
        analysis.put("tables", tablesJson(a));
        List<Map<String, Object>> cols = new ArrayList<>();
        for (Map.Entry<String, Set<SqlAnalysis.Clause>> e : a.columns().entrySet()) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("name", e.getKey());
            c.put("clauses", e.getValue().stream().map(Enum::name).toList());
            cols.add(c);
        }
        analysis.put("columns", cols);
        m.put("analysis", analysis);
        m.put("annotated", textWithRanges(s.annotatedSql(), query));
        m.put("plain", textWithRanges(s.plainSql(), query));
        m.put("raw", textWithRanges(s.rawSource(), query));
        // JPA の文は orm.xml にも書けるので、ソースの種類ではなくファイルの拡張子で決める
        m.put("rawLang", s.file().getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".xml") ? "xml" : "java");
        sendJson(ex, 200, m);
    }

    /**
     * 検索に一致した文が列ごとに、どの句でその列を使っているかを、文の数で数えた表。
     * 種類の絞り込みは使わず、検索語と絞り込みの条件だけで数える。
     * table を渡すと、そのテーブルの列だけにする（schema.table の table の部分だけでも一致させる）。
     */
    private Map<String, Object> columns(Map<String, String> params, int limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        AppState.Snapshot snap = state.snapshot();
        if (snap == null) {
            m.put("generation", 0);
            m.put("rows", List.of());
            return m;
        }
        SearchQuery query;
        try {
            query = query(params);
        } catch (PatternSyntaxException e) {
            m.put("generation", snap.generation());
            m.put("error", "正規表現が正しくありません: " + e.getDescription());
            return m;
        }
        m.put("gaps", gaps(snap.result(), query));
        String table = SearchQuery.normalizeName(params.getOrDefault("table", "").trim());
        SqlAnalysis.Clause[] clauses = SqlAnalysis.Clause.values();
        Map<String, String> display = new LinkedHashMap<>();
        Map<String, int[]> counts = new LinkedHashMap<>();
        int statements = 0;
        int unparsed = 0;
        for (SqlStatement s : snap.result().statements()) {
            if (!query.matches(s)) {
                continue;
            }
            statements++;
            if (!s.analysis().parsed()) {
                unparsed++;
            }
            for (Map.Entry<String, Set<SqlAnalysis.Clause>> e : s.analysis().columns().entrySet()) {
                String key = SearchQuery.normalizeName(e.getKey());
                if (!table.isEmpty() && !tableOf(key).equals(table) && !tableOf(key).endsWith("." + table)) {
                    continue;
                }
                display.putIfAbsent(key, e.getKey());
                int[] c = counts.computeIfAbsent(key, k -> new int[clauses.length + 1]);
                for (SqlAnalysis.Clause cl : e.getValue()) {
                    c[cl.ordinal()]++;
                }
                c[clauses.length]++;
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        counts.entrySet().stream()
                .sorted((x, y) -> {
                    int tx = x.getValue()[clauses.length];
                    int ty = y.getValue()[clauses.length];
                    return tx != ty ? Integer.compare(ty, tx) : x.getKey().compareTo(y.getKey());
                })
                .limit(limit)
                .forEach(e -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    int[] c = e.getValue();
                    row.put("name", display.get(e.getKey()));
                    for (SqlAnalysis.Clause cl : clauses) {
                        row.put(cl.name().toLowerCase(Locale.ROOT), c[cl.ordinal()]);
                    }
                    row.put("total", c[clauses.length]);
                    rows.add(row);
                });
        m.put("generation", snap.generation());
        m.put("statements", statements);
        m.put("unparsed", unparsed);
        m.put("columnCount", counts.size());
        m.put("truncated", counts.size() > rows.size());
        m.put("rows", rows);
        return m;
    }

    static String tableOf(String column) {
        int dot = SqlAnalysis.columnDot(column);
        return dot < 0 ? "" : column.substring(0, dot);
    }

    /** 読み込んだすべての文に出てくるテーブルと、テーブルごとの列。条件を組み立てる画面の候補に使う。 */
    private Map<String, Object> schema() {
        AppState.Snapshot snap = state.snapshot();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("generation", snap == null ? 0 : snap.generation());
        m.put("tables", snap == null ? List.of() : schemaTables(snap.result().statements()));
        return m;
    }

    /** 文に出てくるテーブル（name）と、テーブルごとの列（columns）。テーブルの名前の順 */
    static List<Map<String, Object>> schemaTables(List<SqlStatement> statements) {
        Map<String, String> display = new java.util.TreeMap<>();
        Map<String, Set<String>> columns = new LinkedHashMap<>();
        for (SqlStatement s : statements) {
            // FROM ${table} の ${table} に呼び出し元が渡す値（sales など）のテーブルも、読み込みで解析の結果に入れてある
            for (String table : s.analysis().tables().keySet()) {
                display.putIfAbsent(SearchQuery.normalizeName(table), table);
            }
            for (String c : s.analysis().columns().keySet()) {
                int dot = SqlAnalysis.columnDot(c);
                if (dot < 0) {
                    continue;
                }
                String t = SearchQuery.normalizeName(c.substring(0, dot));
                if (t.equals("?")) {
                    continue;
                }
                display.putIfAbsent(t, c.substring(0, dot));
                if (c.endsWith(".*")) {
                    // SELECT * などの「*」は列の候補に出さない
                    continue;
                }
                columns.computeIfAbsent(t, k -> new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER))
                        .add(c.substring(dot + 1));
            }
        }
        List<Map<String, Object>> tables = new ArrayList<>();
        for (Map.Entry<String, String> e : display.entrySet()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("name", e.getValue());
            t.put("columns", new ArrayList<>(columns.getOrDefault(e.getKey(), Set.of())));
            tables.add(t);
        }
        return tables;
    }

    private static List<Map<String, Object>> tablesJson(SqlAnalysis a) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<String, Set<SqlAnalysis.Op>> e : a.tables().entrySet()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("name", e.getKey());
            t.put("ops", SqlAnalysis.opsLabel(e.getValue()));
            // SQL だけでは決まらず、候補として足した操作（画面で確定した操作と見分ける）
            Set<SqlAnalysis.Op> tentative = a.tentativeOps(e.getKey());
            if (!tentative.isEmpty()) {
                t.put("tentative", SqlAnalysis.opsLabel(tentative));
            }
            list.add(t);
        }
        return list;
    }

    /**
     * 検索に一致した文がテーブルごとに、どの操作（C / R / U / D）を何件しているかの表。
     * 種類の絞り込みは使わず、検索語と絞り込みの条件だけで数える。
     */
    private Map<String, Object> tables(Map<String, String> params, int limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        AppState.Snapshot snap = state.snapshot();
        if (snap == null) {
            m.put("generation", 0);
            m.put("rows", List.of());
            return m;
        }
        SearchQuery query;
        try {
            query = query(params);
        } catch (PatternSyntaxException e) {
            m.put("generation", snap.generation());
            m.put("error", "正規表現が正しくありません: " + e.getDescription());
            return m;
        }
        m.put("gaps", gaps(snap.result(), query));
        Map<String, String> display = new LinkedHashMap<>();
        Map<String, int[]> counts = new LinkedHashMap<>();
        int statements = 0;
        int unparsed = 0;
        for (SqlStatement s : snap.result().statements()) {
            if (!query.matches(s)) {
                continue;
            }
            statements++;
            if (!s.analysis().parsed()) {
                unparsed++;
            }
            // FROM ${table} の文は、${table} の行と、呼び出し元が渡す値（sales など）の行の両方に数える。
            // 値のテーブルは、読み込みで解析の結果に入れてある
            for (Map.Entry<String, Set<SqlAnalysis.Op>> e : s.analysis().tables().entrySet()) {
                String key = SearchQuery.normalizeName(e.getKey());
                display.putIfAbsent(key, e.getKey());
                int[] c = counts.computeIfAbsent(key, k -> new int[9]);
                for (SqlAnalysis.Op op : SqlAnalysis.effectiveOps(e.getValue())) {
                    c[op.ordinal()]++;
                }
                // そのうち、候補として数えただけの文（c[5] から c[8]）
                for (SqlAnalysis.Op op : s.analysis().tentativeOps(e.getKey())) {
                    c[5 + op.ordinal()]++;
                }
                c[4]++;
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        counts.entrySet().stream()
                .sorted((x, y) -> y.getValue()[4] != x.getValue()[4]
                        ? Integer.compare(y.getValue()[4], x.getValue()[4]) : x.getKey().compareTo(y.getKey()))
                .limit(limit)
                .forEach(e -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    int[] c = e.getValue();
                    row.put("name", display.get(e.getKey()));
                    row.put("c", c[0]);
                    row.put("r", c[1]);
                    row.put("u", c[2]);
                    row.put("d", c[3]);
                    row.put("total", c[4]);
                    Map<String, Object> tentative = new LinkedHashMap<>();
                    for (SqlAnalysis.Op op : SqlAnalysis.Op.values()) {
                        if (c[5 + op.ordinal()] > 0) {
                            tentative.put(op.name().toLowerCase(java.util.Locale.ROOT), c[5 + op.ordinal()]);
                        }
                    }
                    if (!tentative.isEmpty()) {
                        row.put("tentative", tentative);
                    }
                    rows.add(row);
                });
        m.put("generation", snap.generation());
        m.put("statements", statements);
        m.put("unparsed", unparsed);
        m.put("tableCount", counts.size());
        m.put("truncated", counts.size() > rows.size());
        m.put("rows", rows);
        return m;
    }

    /**
     * 読み込みで読んだファイルの一覧。ファイルごとに、文の数（文の無いファイルは 0）と、検索に一致した文の数を返す。
     * 左端のファイルの一覧に使う。
     */
    private Map<String, Object> files(Map<String, String> params) {
        Map<String, Object> m = new LinkedHashMap<>();
        AppState.Snapshot snap = state.snapshot();
        if (snap == null) {
            m.put("generation", 0);
            m.put("files", List.of());
            return m;
        }
        SearchQuery query;
        try {
            query = query(params);
        } catch (PatternSyntaxException e) {
            // 正しくない正規表現は、どの文にも一致しないものとして数え、検索の一覧と同じく誤りを返す
            query = null;
            m.put("error", "正規表現が正しくありません: " + e.getDescription());
        }
        FileIndex index = fileIndex(snap);
        int[] hits = new int[index.paths().size()];
        List<SqlStatement> list = snap.result().statements();
        if (query != null) {
            for (int i = 0; i < list.size(); i++) {
                if (query.matches(list.get(i))) {
                    hits[index.fileOf()[i]]++;
                }
            }
        }
        List<Map<String, Object>> files = new ArrayList<>();
        for (int i = 0; i < hits.length; i++) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("path", index.paths().get(i));
            f.put("total", index.totals()[i]);
            f.put("hits", hits[i]);
            files.add(f);
        }
        m.put("generation", snap.generation());
        m.put("files", files);
        return m;
    }

    /**
     * ファイルの一覧の並び（自然順）と、ファイルごとの文の数。検索語を変えるたびに一覧を求められるので、
     * 世代ごとに 1 度だけ作る（大きなプロジェクトでは、並べ替えだけで 1 秒近くかかっていた）
     *
     * @param paths  ファイルの位置（区切りは /）。文の無いファイルも含む
     * @param totals ファイルごとの文の数
     * @param fileOf 文の位置ごとの、paths の中の位置
     */
    private record FileIndex(long generation, List<String> paths, int[] totals, int[] fileOf) {
    }

    private volatile FileIndex fileIndex;

    private FileIndex fileIndex(AppState.Snapshot snap) {
        FileIndex cached = fileIndex;
        if (cached != null && cached.generation() == snap.generation()) {
            return cached;
        }
        java.util.TreeMap<String, Integer> order = new java.util.TreeMap<>(WebServer::compareNatural);
        // 文の無いファイルも文の数を 0 にして並べる
        Path root = snap.result().root();
        for (Path f : snap.result().allFiles()) {
            order.put(root.relativize(f).toString(), 0);
        }
        List<SqlStatement> list = snap.result().statements();
        for (SqlStatement s : list) {
            order.putIfAbsent(s.relativePath(), 0);
        }
        List<String> paths = new ArrayList<>();
        Map<String, Integer> position = new java.util.HashMap<>();
        for (String key : order.keySet()) {
            position.put(key, paths.size());
            paths.add(key.replace('\\', '/'));
        }
        int[] totals = new int[paths.size()];
        int[] fileOf = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            fileOf[i] = position.get(list.get(i).relativePath());
            totals[fileOf[i]]++;
        }
        FileIndex built = new FileIndex(snap.generation(), List.copyOf(paths), totals, fileOf);
        fileIndex = built;
        return built;
    }

    /** 表示するファイルの大きさの上限 */
    static final int MAX_FILE_BYTES = 4 * 1024 * 1024;

    /** 文のあるファイルの中身と、そのファイルの文の行の範囲。読み込んだ文のファイルだけを返す。 */
    private void file(HttpExchange ex, Map<String, String> params) throws IOException {
        AppState.Snapshot snap = state.snapshot();
        long gen = parseLong(params.get("gen"), -1);
        if (snap == null || gen != snap.generation()) {
            sendJson(ex, 409, Map.of("error", "stale"));
            return;
        }
        String path = params.getOrDefault("path", "").replace('\\', '/');
        SearchQuery query;
        try {
            query = query(params);
        } catch (PatternSyntaxException e) {
            query = SearchQuery.compile("", options(params));
        }
        List<SqlStatement> list = snap.result().statements();
        List<Map<String, Object>> statements = new ArrayList<>();
        Path file = null;
        for (int i = 0; i < list.size(); i++) {
            SqlStatement s = list.get(i);
            if (!s.relativePath().replace('\\', '/').equals(path)) {
                continue;
            }
            file = s.file();
            Map<String, Object> st = new LinkedHashMap<>();
            st.put("idx", i);
            st.put("type", s.type());
            st.put("id", s.id());
            st.put("source", s.source().name());
            st.put("startLine", s.startLine());
            st.put("endLine", s.endLine());
            st.put("match", query.matches(s));
            statements.add(st);
        }
        if (file == null) {
            sendJson(ex, 404, Map.of("error", "ファイルが見つかりません: " + path));
            return;
        }
        byte[] bytes;
        try {
            if (Files.size(file) > MAX_FILE_BYTES) {
                sendJson(ex, 413, Map.of("error", "ファイルが大きすぎるので表示しません（"
                        + (MAX_FILE_BYTES / 1024 / 1024) + " MB まで）: " + path));
                return;
            }
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            sendJson(ex, 500, Map.of("error", "ファイルを読み込めません: " + e.getMessage()));
            return;
        }
        boolean xml = path.toLowerCase(java.util.Locale.ROOT).endsWith(".xml");
        String text = xml ? javasqlsearch.core.MapperScanner.decode(bytes)
                : javasqlsearch.javasrc.JavaSources.decode(bytes);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("file", file.toString());
        m.put("lang", xml ? "xml" : "java");
        m.put("content", textWithRanges(text.replace("\r\n", "\n").replace('\r', '\n'), query));
        m.put("statements", statements);
        sendJson(ex, 200, m);
    }

    // ---- 影響範囲 ----

    /** 呼び出しの木と、${...} の値をたどる部品。読み込んだ世代ごとに、はじめて使うときに作る */
    private final CallGraphCache graphs = new CallGraphCache();

    /** 呼び出しの木。読み込んだ世代ごとに、はじめて使うときに作る（CSV の出力のように、作り終えるまで待つ所で使う） */
    private CallGraph callGraph(AppState.Snapshot snap) {
        return graphs.get(snap).graph();
    }

    /**
     * 画面の要求で使う呼び出しの木。まだ作っていなければ裏で作り始め、202 と graphPending を返して null を返す。
     * 大きなプロジェクトでは作るのに 10 秒ほどかかるので、要求を待たせたままにせず、画面に作っている途中だと出す
     */
    private CallGraphCache.Entry graphOrPending(HttpExchange ex, AppState.Snapshot snap) throws IOException {
        CallGraphCache.Entry c = graphs.ready(snap.generation());
        if (c != null) {
            return c;
        }
        if (graphs.failed(snap.generation())) {
            // 作れなかったことを、作るときと同じ例外で返す
            return graphs.get(snap);
        }
        graphs.startBuild(snap);
        sendJson(ex, 202, Map.of("graphPending", true));
        return null;
    }

    /**
     * 呼び出し元のメソッドが引数で受け取った値を、1 段さかのぼる。path の line 行を含むメソッドの、引数 param に
     * 値を渡している呼び出しごとに、渡している値を返す
     */
    private void trace(HttpExchange ex, Map<String, String> params) throws IOException {
        AppState.Snapshot snap = state.snapshot();
        long gen = parseLong(params.get("gen"), -1);
        if (snap == null || gen != snap.generation()) {
            sendJson(ex, 409, Map.of("error", "stale"));
            return;
        }
        String param = params.getOrDefault("param", "");
        if (!IDENTIFIER.matcher(param).matches()) {
            sendJson(ex, 400, Map.of("error", "引数の名前が正しくありません: " + param));
            return;
        }
        Path file = readableFile(snap.result(), params.get("path"));
        int line = parseInt(params.get("line"), 0);
        CallGraphCache.Entry c = graphOrPending(ex, snap);
        if (c == null) {
            return;
        }
        CallGraph.Method method = file == null ? null : c.graph().methodAt(file, line);
        if (method == null) {
            sendJson(ex, 404, Map.of("error", "引数を受け取るメソッドが見つかりません。"));
            return;
        }
        List<GraphJson.UpSite> up = GraphJson.upstream(c, file, line, param);
        if (up == null) {
            sendJson(ex, 404, Map.of("error", method.displayName() + " に引数 " + param + " が見つかりません。"));
            return;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("method", GraphJson.methodJson(method));
        List<Map<String, Object>> sites = new ArrayList<>();
        for (GraphJson.UpSite u : up) {
            Map<String, Object> sm = GraphJson.siteJson(u.site());
            if (u.recursive()) {
                sm.put("recursive", true);
            }
            if (u.alternatives() >= 2) {
                sm.put("alternatives", u.alternatives());
            }
            sites.add(sm);
        }
        m.put("sites", sites);
        sendJson(ex, 200, m);
    }

    /**
     * 呼び出しの流れのビューの 1 段。idx を渡すと、文を呼び出しているメソッドごとの段を返す。
     * method と line を渡すと、そのメソッドの段（line はそのメソッドの中で、画面で 1 つ上の段に表示するメソッドを呼んでいる行）を返す。
     * 段には、メソッドのコードと、そのメソッドの呼び出し元を入れる
     */
    private void flow(HttpExchange ex, Map<String, String> params) throws IOException {
        AppState.Snapshot snap = state.snapshot();
        long gen = parseLong(params.get("gen"), -1);
        if (snap == null || gen != snap.generation()) {
            sendJson(ex, 409, Map.of("error", "stale"));
            return;
        }
        CallGraphCache.Entry entry = graphOrPending(ex, snap);
        if (entry == null) {
            return;
        }
        CallGraph g = entry.graph();
        if (params.containsKey("method")) {
            int id = parseInt(params.get("method"), -1);
            if (id < 0 || id >= g.size()) {
                sendJson(ex, 404, Map.of("error", "メソッドが見つかりません。"));
                return;
            }
            CallGraph.Method m = g.method(id);
            int line = parseInt(params.get("line"), m.line());
            sendJson(ex, 200, GraphJson.flowNode(g, m.file(), m.relativePath(), line, m, params.getOrDefault("callee", "")));
            return;
        }
        List<SqlStatement> list = snap.result().statements();
        int idx = parseInt(params.get("idx"), -1);
        if (idx < 0 || idx >= list.size()) {
            sendJson(ex, 404, Map.of("error", "文が見つかりません。"));
            return;
        }
        SqlStatement s = list.get(idx);
        List<Map<String, Object>> starts = new ArrayList<>();
        // 影響範囲と同じく、呼び出しの木で見つけた呼び出しも入れる
        for (Impact.Start st : Impact.starts(g, s)) {
            // resultMap のネストした select で動く文は、コードが呼ぶのは via の文
            String called = st.via().isEmpty() ? s.id() : st.via().substring(st.via().lastIndexOf('.') + 1);
            Map<String, Object> node = GraphJson.flowNode(g, st.file(), st.relativePath(), st.line(),
                    st.method() < 0 ? null : g.method(st.method()), called);
            if (!st.via().isEmpty()) {
                node.put("via", st.via());
            }
            if (!st.note().isEmpty()) {
                node.put("note", st.note());
            }
            starts.add(node);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("statement", s.fullId());
        m.put("starts", starts);
        sendJson(ex, 200, m);
    }

    /**
     * 文の一覧の札に出す、${...} ごとの値。引数をそのまま渡している呼び出し元は、呼び出しの木で
     * 呼び出し元をさかのぼり、そこで渡している値も含める。呼び出しの木ができていなければ、作り始めて
     * pending を返す。
     */
    private void variableValues(HttpExchange ex, Map<String, String> params) throws IOException {
        AppState.Snapshot snap = state.snapshot();
        long gen = parseLong(params.get("gen"), -1);
        if (snap == null || gen != snap.generation()) {
            sendJson(ex, 409, Map.of("error", "stale"));
            return;
        }
        // 設定で ${...} の値をたどらないようにしたら、呼び出しの木を作らない（大きなプロジェクトでは重い）
        if (!settings.traceVariables()) {
            sendJson(ex, 200, Map.of("pending", false, "off", true, "vars", Map.of()));
            return;
        }
        CallGraphCache.Entry c = graphs.ready(snap.generation());
        if (c == null) {
            if (graphs.failed(snap.generation())) {
                // 作れなかった木を、一覧を開き直すたびに作り直さない（影響範囲の画面からは作り直せる）
                sendJson(ex, 200, Map.of("pending", false, "failed", true, "vars", Map.of()));
                return;
            }
            graphs.startBuild(snap);
            sendJson(ex, 200, Map.of("pending", true));
            return;
        }
        List<SqlStatement> list = snap.result().statements();
        Map<String, Object> vars = new LinkedHashMap<>();
        for (String part : params.getOrDefault("idxs", "").split(",")) {
            int idx = parseInt(part.strip(), -1);
            if (idx < 0 || idx >= list.size() || vars.containsKey(String.valueOf(idx))) {
                continue;
            }
            vars.put(String.valueOf(idx), c.deepSummaries().computeIfAbsent(idx,
                    i -> GraphJson.deepSummary(c, snap.result(), list.get(i).variables())));
        }
        sendJson(ex, 200, Map.of("pending", false, "vars", vars));
    }

    /** 文の詳細に足す、呼び出しの木で見つけた呼び出し。木ができていなければ pending を返す */
    private void graphCallers(HttpExchange ex, Map<String, String> params) throws IOException {
        SqlStatement s = statementOf(ex, params);
        if (s == null) {
            return;
        }
        List<Map<String, Object>> more = graphCallers(state.snapshot(), parseLong(params.get("gen"), -1), s);
        sendJson(ex, 200, more == null ? Map.of("pending", true) : Map.of("pending", false, "callers", more));
    }

    /**
     * 呼び出し元の検索では見つからず、呼び出しの木で見つけた呼び出し。
     * 木ができていないときと、読み込み直しと重なったときは null を返し、木を作れるなら裏で作り始める。設定で ${...} の値をたどらないようにしていて
     * 木をまだ作っていないときと、木を作れなかったときは、空のリストを返す
     */
    private List<Map<String, Object>> graphCallers(AppState.Snapshot snap, long gen, SqlStatement s) {
        if (snap == null || snap.generation() != gen) {
            // 読み込み直しと重なった。空のリストを返すと呼び出し元が黙って欠けるので、取り直してもらう
            // （画面は /api/callers を呼び、世代が違えば 409 で詳細から取り直す）
            return null;
        }
        CallGraphCache.Entry c = graphs.ready(gen);
        if (c == null) {
            if (!settings.traceVariables() || graphs.failed(gen)) {
                return List.of();
            }
            graphs.startBuild(snap);
            return null;
        }
        return GraphJson.graphOnlyCallers(c, s);
    }

    /** 検索に一致した文の影響範囲。文を呼び出しているメソッドから、呼び出し元を入口までさかのぼる */
    private void impact(HttpExchange ex, Map<String, String> params) throws IOException {
        AppState.Snapshot snap = state.snapshot();
        long gen = parseLong(params.get("gen"), -1);
        if (snap == null || gen != snap.generation()) {
            sendJson(ex, 409, Map.of("error", "stale"));
            return;
        }
        SearchQuery query;
        try {
            query = query(params);
        } catch (PatternSyntaxException e) {
            sendJson(ex, 400, Map.of("error", "正規表現が正しくありません: " + e.getDescription()));
            return;
        }
        List<SqlStatement> list = snap.result().statements();
        List<Integer> idxs = ImpactJson.impactStatements(list, query);
        int total = idxs.size();
        if (idxs.size() > ImpactJson.MAX_IMPACT_STATEMENTS) {
            idxs = idxs.subList(0, ImpactJson.MAX_IMPACT_STATEMENTS);
        }
        CallGraphCache.Entry entry = graphOrPending(ex, snap);
        if (entry == null) {
            return;
        }
        CallGraph g = entry.graph();
        Impact.Result r = Impact.analyze(g, list, idxs);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("generation", snap.generation());
        m.put("statementCount", total);
        m.put("statementsTruncated", total > idxs.size());
        m.putAll(ImpactJson.json(g, list, r));
        m.put("gaps", gaps(snap.result(), query));
        sendJson(ex, 200, m);
    }

    /**
     * 影響範囲を書き出す文字列。CSV の前半は入口から文までの経路ごとに 1 行（区分「入口からの経路」）。
     * 後半は文から呼び出し元をさかのぼった木の節ごとに 1 行（区分「文から呼び出し元へ」）。ほかの形式では 2 つの表に分ける
     */
    private String impactExport(AppState.Snapshot snap, Map<String, String> params, SearchQuery query, ExportFormat format) {
        List<SqlStatement> list = snap.result().statements();
        List<Integer> idxs = ImpactJson.impactStatements(list, query);
        int total = idxs.size();
        if (idxs.size() > ImpactJson.MAX_IMPACT_STATEMENTS) {
            idxs = idxs.subList(0, ImpactJson.MAX_IMPACT_STATEMENTS);
        }
        CallGraph g = callGraph(snap);
        Impact.Result r = Impact.analyze(g, list, idxs);
        return format == ExportFormat.CSV ? ImpactJson.impactCsvText(g, list, r, total)
                : ImpactJson.impactText(format, exportHead("影響範囲", snap, params, query, Map.of()), g, list, r, total);
    }

    private static Map<String, Object> textWithRanges(String text, SearchQuery query) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("text", text);
        m.put("ranges", query.findRanges(text));
        return m;
    }

    /** idx と gen で指定された文を返す。読み込み直して世代が変わっていたら 409 を返して null を返す。 */
    private SqlStatement statementOf(HttpExchange ex, Map<String, String> params) throws IOException {
        AppState.Snapshot snap = state.snapshot();
        long gen = parseLong(params.get("gen"), -1);
        int idx = parseInt(params.get("idx"), -1);
        if (snap == null || gen != snap.generation()) {
            sendJson(ex, 409, Map.of("error", "stale"));
            return null;
        }
        List<SqlStatement> list = snap.result().statements();
        if (idx < 0 || idx >= list.size()) {
            sendJson(ex, 404, Map.of("error", "文が見つかりません。"));
            return null;
        }
        return list.get(idx);
    }

    private void warnings(HttpExchange ex) throws IOException {
        AppState.Snapshot snap = state.snapshot();
        sendJson(ex, 200, Map.of("warnings", snap == null ? List.of() : snap.result().warnings(),
                "notes", snap == null ? List.of() : snap.result().notes(),
                "generation", snap == null ? 0 : snap.generation()));
    }

    private void open(HttpExchange ex, Map<String, String> params) throws IOException {
        SourceTarget t = sourceTarget(ex, params);
        if (t != null) {
            openInEditor(ex, t.file(), t.line());
        }
    }

    /** 1 つの名前から返す文の候補の上限 */
    private static final int MAX_DEFINITION_STATEMENTS = 50;

    /** エディタのコマンドの長さの上限（Preferences の 1 つの値の上限） */
    private static final int MAX_EDITOR_COMMAND = java.util.prefs.Preferences.MAX_VALUE_LENGTH;

    /** 宣言を押したときに返す親と子のメソッドと、呼び出しの語を押したときに返す定義の候補の上限 */
    private static final int MAX_DEFINITION_RELATED = 50;

    /** 宣言を押したときに返す、そのメソッドの呼び出し元の上限 */
    private static final int MAX_DEFINITION_CALLERS = 200;

    /** 語の形。Java の識別子に使える文字だけ */
    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}\\p{N}_$]+");

    /**
     * 読み込んだフォルダの中で、画面に表示してよいファイル（読み込みで読んだ XML、Java のソース、properties と、文を書いたファイル）。
     * path は読み込んだフォルダからの相対パス（区切りは / でも \ でもよい）。無ければ null
     */
    private static Path readableFile(LoadResult r, String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        String want = path.replace('\\', '/');
        for (Path f : r.allFiles()) {
            if (r.root().relativize(f).toString().replace('\\', '/').equals(want)) {
                return f;
            }
        }
        for (SqlStatement s : r.statements()) {
            if (s.relativePath().replace('\\', '/').equals(want)) {
                return s.file();
            }
        }
        return null;
    }

    /**
     * ソースの path の atLine 行に書いた name の定義の候補を返す。
     * メソッドやクラスの宣言に加えて、mapper のメソッドなら、そのメソッドの文を返す。
     * name がその行で宣言したメソッドの名前なら、定義の代わりに、上書きされた親のメソッドと上書きした子のメソッド、
     * そのメソッドの文と呼び出し元（declared、callers、callerCount）を返す
     */
    private void definition(HttpExchange ex, Map<String, String> params) throws IOException {
        AppState.Snapshot snap = state.snapshot();
        long gen = parseLong(params.get("gen"), -1);
        if (snap == null || gen != snap.generation()) {
            sendJson(ex, 409, Map.of("error", "stale"));
            return;
        }
        String name = params.getOrDefault("name", "");
        if (!IDENTIFIER.matcher(name).matches()) {
            sendJson(ex, 400, Map.of("error", "名前が正しくありません: " + name));
            return;
        }
        LoadResult r = snap.result();
        Path file = readableFile(r, params.get("path"));
        int line = parseInt(params.get("atLine"), 0);
        CallGraphCache.Entry entry = graphOrPending(ex, snap);
        if (entry == null) {
            return;
        }
        CallGraph graph = entry.graph();
        CallGraph.Method declared = file == null ? null : graph.declarationAt(file, line, name);
        // 親と子のメソッドは、共通のインターフェースでは数が多いので、上限の数まで返し、全体の数（relatedCount）も返す
        // 同じ名前のメソッドの候補も、上限の数まで返して全体の数（definitionCount）も返す
        List<CallGraph.Definition> related = declared != null ? graph.relatedOf(declared)
                : graph.definitionsOf(file, line, name);
        List<CallGraph.Definition> defs = related.subList(0, Math.min(related.size(), MAX_DEFINITION_RELATED));
        List<Map<String, Object>> out = new ArrayList<>();
        Set<Integer> statementIdxs = new LinkedHashSet<>();
        List<SqlStatement> list = r.statements();
        if (declared != null) {
            for (int i = 0; i < list.size(); i++) {
                if (isStatementOf(list.get(i), declared.type(), declared.name())) {
                    statementIdxs.add(i);
                }
            }
        }
        for (CallGraph.Definition d : defs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", d.kind());
            m.put("label", d.label());
            m.put("path", d.relativePath().replace('\\', '/'));
            m.put("line", d.line());
            out.add(m);
            if (!d.kind().equals("type")) {
                for (int i = 0; i < list.size(); i++) {
                    if (isStatementOf(list.get(i), d.type(), d.name())) {
                        statementIdxs.add(i);
                    }
                }
            }
        }
        // ソースから定義が見つからない名前（XML の id など）は、同じ id の文を候補にする
        int sameIdCount = 0;
        if (defs.isEmpty() && declared == null) {
            for (int i = 0; i < list.size(); i++) {
                if (name.equals(list.get(i).id())) {
                    sameIdCount++;
                    if (statementIdxs.size() < MAX_DEFINITION_STATEMENTS) {
                        statementIdxs.add(i);
                    }
                }
            }
        }
        for (int i : statementIdxs) {
            SqlStatement s = list.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", "statement");
            m.put("idx", i);
            m.put("label", statementLabel(s));
            m.put("path", s.relativePath().replace('\\', '/'));
            m.put("line", s.startLine());
            out.add(m);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("name", name);
        res.put("definitions", out);
        if (declared == null) {
            // 上限で打ち切った定義の候補と同じ id の文の、全体の数
            res.put("definitionCount", related.size());
            res.put("sameIdCount", sameIdCount);
        }
        if (declared != null) {
            List<CallGraph.CallSite> sites = graph.callersOf(declared.id());
            List<Map<String, Object>> callers = new ArrayList<>();
            for (CallGraph.CallSite c : sites.subList(0, Math.min(sites.size(), MAX_DEFINITION_CALLERS))) {
                CallGraph.Method from = graph.method(c.from());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("label", from.displayName());
                m.put("path", from.relativePath().replace('\\', '/'));
                m.put("line", c.line());
                // インターフェースの型の変数からの呼び出しで、ほかのクラスのメソッドが動くこともある
                m.put("alternatives", c.alternatives());
                callers.add(m);
            }
            res.put("declared", true);
            res.put("relatedCount", related.size());
            res.put("callers", callers);
            res.put("callerCount", sites.size());
        }
        sendJson(ex, 200, res);
    }

    /**
     * s が、type（パッケージ付きの名前。入れ子のクラスは Outer.Inner）の name というメソッドの文か。
     * 入れ子のインターフェースの namespace は、MyBatis では Outer$Inner と書く
     */
    static boolean isStatementOf(SqlStatement s, String type, String name) {
        return s.namespace() != null && type.equals(s.namespace().replace('$', '.')) && name.equals(s.id());
    }

    /** 文の短い名前（UserMapper.selectById（SELECT）） */
    private static String statementLabel(SqlStatement s) {
        String ns = s.namespace() == null ? "" : s.namespace();
        return ns.substring(ns.lastIndexOf('.') + 1) + "." + s.id() + "（" + s.type() + "）";
    }

    /**
     * Java のソース file の中で、文を呼んでいる行（呼び出し元の行）。line、文の番号 idx、文の短い名前 label。
     * graph（呼び出しの木）を渡せば、呼び出しの木で見つけた呼び出しも足す（影響範囲と同じ）。呼び出しの木を作り終えていなければ、graph には null を渡す。
     * resultMap のネストした select で動く文は、コードが呼ぶ文のほうだけを返す
     */
    static List<Map<String, Object>> statementCalls(List<SqlStatement> list, CallGraph graph, Path file) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (int i = 0; i < list.size(); i++) {
            SqlStatement s = list.get(i);
            for (Caller c : s.callers()) {
                if (c.via().isEmpty() && file.equals(c.file())) {
                    addStatementCall(out, c.line(), i, s);
                }
            }
            if (graph != null && s.namespace() != null) {
                for (CallGraph.CallSite c : graph.callsTo(s.namespace(), s.id())) {
                    if (file.equals(graph.method(c.from()).file())) {
                        addStatementCall(out, c.line(), i, s);
                    }
                }
            }
        }
        List<Map<String, Object>> sorted = new ArrayList<>(out.values());
        sorted.sort(Comparator.comparingInt(m -> (Integer) m.get("line")));
        return sorted;
    }

    private static void addStatementCall(Map<String, Map<String, Object>> out, int line, int idx, SqlStatement s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("line", line);
        m.put("idx", idx);
        m.put("label", statementLabel(s));
        out.putIfAbsent(line + ":" + idx, m);
    }

    /** 開くファイルと行。relativePath は読み込んだフォルダからのパス */
    private record SourceTarget(Path file, String relativePath, int line) {
    }

    /**
     * 開くファイルと行を、パラメーターから決める。決められなければ、エラーを返して null。
     *
     * <ul>
     *   <li>method: 影響範囲に出したメソッド。line を渡すと、宣言の行の代わりにその行。
     *       開けるのは、呼び出しの木を作った世代のメソッドのファイルだけ</li>
     *   <li>idx と caller: 文の、その番号の呼び出し元</li>
     *   <li>idx だけ: 文を書いたファイル</li>
     *   <li>path: 読み込みで読んだファイル（XML、Java のソース、properties）。line を渡すと、その行</li>
     * </ul>
     */
    private SourceTarget sourceTarget(HttpExchange ex, Map<String, String> params) throws IOException {
        if (params.containsKey("path")) {
            AppState.Snapshot snap = state.snapshot();
            long gen = parseLong(params.get("gen"), -1);
            if (snap == null || gen != snap.generation()) {
                sendJson(ex, 409, Map.of("error", "stale"));
                return null;
            }
            Path file = readableFile(snap.result(), params.get("path"));
            if (file == null) {
                sendJson(ex, 404, Map.of("error", "ファイルが見つかりません: " + params.get("path")));
                return null;
            }
            int line = parseInt(params.get("line"), 1);
            return new SourceTarget(file, snap.result().root().relativize(file).toString(), Math.max(1, line));
        }
        if (params.containsKey("method")) {
            AppState.Snapshot snap = state.snapshot();
            long gen = parseLong(params.get("gen"), -1);
            CallGraphCache.Entry c = graphs.ready(gen);
            if (snap == null || gen != snap.generation() || c == null) {
                sendJson(ex, 409, Map.of("error", "stale"));
                return null;
            }
            int id = parseInt(params.get("method"), -1);
            if (id < 0 || id >= c.graph().size()) {
                sendJson(ex, 404, Map.of("error", "メソッドが見つかりません。"));
                return null;
            }
            CallGraph.Method m = c.graph().method(id);
            int line = parseInt(params.get("line"), m.line());
            return new SourceTarget(m.file(), m.relativePath(), line > 0 ? line : m.line());
        }
        SqlStatement s = statementOf(ex, params);
        if (s == null) {
            return null;
        }
        if (!params.containsKey("caller")) {
            return new SourceTarget(s.file(), s.relativePath(), s.startLine());
        }
        int caller = parseInt(params.get("caller"), -1);
        if (caller < 0 || caller >= s.callers().size()) {
            sendJson(ex, 404, Map.of("error", "呼び出し元が見つかりません。"));
            return null;
        }
        Caller c = s.callers().get(caller);
        return new SourceTarget(c.file(), c.relativePath(), c.line());
    }

    /**
     * 呼び出し元や影響範囲のメソッドのファイルの中身を返す（画面のダイアログで表示する）。
     * 返すのは、open と同じパラメーターで決まる、読み込んだフォルダの中のファイルだけ。
     */
    private void source(HttpExchange ex, Map<String, String> params) throws IOException {
        SourceTarget t = sourceTarget(ex, params);
        if (t == null) {
            return;
        }
        byte[] bytes;
        try {
            if (Files.size(t.file()) > MAX_FILE_BYTES) {
                sendJson(ex, 413, Map.of("error", "ファイルが大きすぎるので表示しません（"
                        + (MAX_FILE_BYTES / 1024 / 1024) + " MB まで）: " + t.relativePath()));
                return;
            }
            bytes = Files.readAllBytes(t.file());
        } catch (IOException e) {
            sendJson(ex, 500, Map.of("error", "ファイルを読み込めません: " + e.getMessage()));
            return;
        }
        boolean xml = t.file().toString().toLowerCase(Locale.ROOT).endsWith(".xml");
        String text = xml ? javasqlsearch.core.MapperScanner.decode(bytes) : JavaSources.decode(bytes);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", t.relativePath().replace('\\', '/'));
        m.put("file", t.file().toString());
        // properties は色を付けずに表示する
        boolean java = t.file().toString().toLowerCase(Locale.ROOT).endsWith(".java");
        m.put("lang", xml ? "xml" : java ? "java" : "text");
        m.put("line", t.line());
        m.put("text", text.replace("\r\n", "\n").replace('\r', '\n'));
        // 文の番号は世代ごとに変わるので、画面が持っている世代と同じときだけ返す
        AppState.Snapshot snap = state.snapshot();
        if (java && snap != null && snap.generation() == parseLong(params.get("gen"), -1)) {
            CallGraphCache.Entry ready = graphs.ready(snap.generation());
            m.put("statementCalls", statementCalls(snap.result().statements(), ready == null ? null : ready.graph(),
                    t.file()));
        }
        sendJson(ex, 200, m);
    }

    private void openInEditor(HttpExchange ex, Path file, int line) throws IOException {
        String template = settings.editorCommand();
        try {
            if (template.isBlank()) {
                Desktop.getDesktop().open(file.toFile());
            } else {
                List<String> command = EditorCommand.build(template, file.toString(), line);
                new ProcessBuilder(command).start();
            }
            sendJson(ex, 200, Map.of("ok", true));
        } catch (Exception e) {
            Log.error("ファイルを開けませんでした: " + file, e);
            String hint = template.isBlank()
                    ? "拡張子（.xml や .java）に関連付けたアプリが無い可能性があります。設定でエディタのコマンドを指定してください。"
                    : "設定したエディタのコマンドを確かめてください。";
            sendJson(ex, 500, Map.of("error", "ファイルを開けませんでした: " + e.getMessage() + "\n" + hint));
        }
    }

    private void reveal(HttpExchange ex, Map<String, String> params) throws IOException {
        SqlStatement s = statementOf(ex, params);
        if (s == null) {
            return;
        }
        try {
            new ProcessBuilder("explorer.exe", "/select," + s.file().toAbsolutePath()).start();
            sendJson(ex, 200, Map.of("ok", true));
        } catch (Exception e) {
            sendJson(ex, 500, Map.of("error", "エクスプローラーを起動できませんでした: " + e.getMessage()));
        }
    }

    private void saveSettings(HttpExchange ex, Map<String, String> params) throws IOException {
        // 設定の保存先（Java の Preferences）は、1 つの値を 8192 文字までしか持てない
        if (params.getOrDefault("editorCommand", "").trim().length() > MAX_EDITOR_COMMAND) {
            sendJson(ex, 400, Map.of("error", "エディタのコマンドが長すぎます（" + MAX_EDITOR_COMMAND + " 文字まで）。"));
            return;
        }
        if (params.containsKey("editorCommand")) {
            settings.setEditorCommand(params.get("editorCommand"));
        }
        if (params.containsKey("traceVariables")) {
            settings.setTraceVariables(Boolean.parseBoolean(params.get("traceVariables")));
        }
        sendJson(ex, 200, stateJson());
    }

    private void export(HttpExchange ex, Map<String, String> params) throws IOException {
        AppState.Snapshot snap = state.snapshot();
        if (snap == null) {
            sendJson(ex, 409, Map.of("error", "フォルダを読み込んでから出力してください。"));
            return;
        }
        // ほかのタブで読み込み直したあとは、画面の結果と違うフォルダのファイルになるので出さない
        if (params.containsKey("gen") && parseLong(params.get("gen"), -1) != snap.generation()) {
            sendJson(ex, 409, Map.of("error", "ほかのタブで読み込み直しました。検索の結果を確かめてから、もう一度出力してください。"));
            return;
        }
        SearchQuery query;
        try {
            query = query(params);
        } catch (PatternSyntaxException e) {
            sendJson(ex, 400, Map.of("error", "正規表現が正しくありません: " + e.getDescription()));
            return;
        }
        ExportFormat format = ExportFormat.of(params.getOrDefault("format", "csv")).orElse(null);
        if (format == null) {
            sendJson(ex, 400, Map.of("error", "この形式では出力できません: " + params.get("format")));
            return;
        }
        String body = switch (params.getOrDefault("kind", "statements")) {
            case "impact" -> impactExport(snap, params, query, format);
            case "tables" -> sheetExport(snap, params, query, format, tablesSheet(params), Map.of(), "個のテーブル");
            case "columns" -> sheetExport(snap, params, query, format, columnsSheet(params),
                    Map.of("テーブル", params.getOrDefault("table", "").trim()), "個の列");
            default -> {
                List<SqlStatement> list = snap.result().statements();
                List<Integer> matched = new ArrayList<>();
                for (int i = 0; i < list.size(); i++) {
                    if (query.matches(list.get(i))) {
                        matched.add(i);
                    }
                }
                sortMatches(matched, list, params.getOrDefault("sort", "file"));
                yield StatementExport.write(format, exportHead("SQL の一覧", snap, params, query, Map.of("並び順",
                        switch (params.getOrDefault("sort", "file")) {
                            case "id" -> "namespace.id の順";
                            case "type" -> "種類の順";
                            default -> "ファイルの順";
                        })),
                        matched.stream().map(list::get).toList());
            }
        };
        // HTML もファイルに保存するもので、このサーバーの画面としては開かない。JSON も、画面は読まずにそのまま保存する
        sendText(ex, 200, (format == ExportFormat.CSV ? "text/csv" : "text/plain") + "; charset=utf-8", body);
    }

    private static ExportHead exportHead(String title, AppState.Snapshot snap, Map<String, String> params, SearchQuery query,
                                         Map<String, String> extra) {
        return ExportHead.of(title, snap.result(), params.getOrDefault("q", ""), options(params), query, extra);
    }

    /** 表の並べ替えの指定（rowSort）のうち、大文字にしただけでは見出しにならないもの */
    private static final Map<String, String> ROW_SORTS = Map.of("total", "文", "group", "GROUP BY ", "order", "ORDER BY ", "value", "値",
            "other", "ほかの句");

    private static String sheetExport(AppState.Snapshot snap, Map<String, String> params, SearchQuery query, ExportFormat format,
                                      Sheet sheet, Map<String, String> extra, String unit) {
        if (format == ExportFormat.CSV) {
            return sheet.csv();
        }
        Map<String, String> conditions = new LinkedHashMap<>(extra);
        conditions.put("名前の絞り込み", params.getOrDefault("filter", "").trim());
        String key = params.getOrDefault("rowSort", "total");
        String column = ROW_SORTS.getOrDefault(key, key.toUpperCase(Locale.ROOT) + " ");
        boolean desc = !"0".equals(params.getOrDefault("desc", "1"));
        conditions.put("並び順", key.equals("name") ? "名前の順" + (desc ? "（逆順）" : "") : column + (desc ? "が多い順" : "が少ない順"));
        return Sheet.write(format, exportHead(sheet.heading(), snap, params, query, conditions),
                String.format("%,d ", sheet.rows().size()) + unit, List.of(sheet));
    }

    /** CRUD 表。画面と同じく、名前の絞り込み（filter）と並べ替え（rowSort、desc）を使い、行数の上限は設けない。 */
    private Sheet tablesSheet(Map<String, String> params) {
        List<List<String>> rows = new ArrayList<>();
        for (Map<String, Object> row : tableRows(tables(params, Integer.MAX_VALUE), params)) {
            List<String> tentative = new ArrayList<>();
            if (row.get("tentative") instanceof Map<?, ?> t) {
                t.forEach((op, n) -> tentative.add(String.valueOf(op).toUpperCase(Locale.ROOT) + " " + n));
            }
            List<String> cells = new ArrayList<>();
            for (String k : List.of("name", "c", "r", "u", "d", "total")) {
                cells.add(String.valueOf(row.get(k)));
            }
            cells.add(String.join("、", tentative));
            rows.add(cells);
        }
        return new Sheet("tables", "CRUD 表", List.of(Sheet.Column.text("table", "テーブル"), Sheet.Column.number("create", "C（作る）"),
                Sheet.Column.number("read", "R（読む）"), Sheet.Column.number("update", "U（更新する）"),
                Sheet.Column.number("delete", "D（削除する）"), Sheet.Column.number("statements", "文"),
                Sheet.Column.text("uncertain", "うち候補（どのテーブルか決まらない操作）")), rows);
    }

    /** 列の使われ方の表。テーブル（table）、名前の絞り込み、並べ替えは画面と同じ。 */
    private Sheet columnsSheet(Map<String, String> params) {
        List<String> keys = List.of("name", "select", "join", "where", "group", "having", "order", "set", "value", "other", "total");
        List<List<String>> rows = new ArrayList<>();
        for (Map<String, Object> row : tableRows(columns(params, Integer.MAX_VALUE), params)) {
            rows.add(keys.stream().map(k -> String.valueOf(row.get(k))).toList());
        }
        return new Sheet("columns", "列の使われ方の表", List.of(Sheet.Column.text("column", "列"), Sheet.Column.number("select", "SELECT"),
                Sheet.Column.number("join", "JOIN"), Sheet.Column.number("where", "WHERE"), Sheet.Column.number("groupBy", "GROUP BY"),
                Sheet.Column.number("having", "HAVING"), Sheet.Column.number("orderBy", "ORDER BY"),
                Sheet.Column.number("set", "SET（書き込む列）"), Sheet.Column.number("value", "値（書き込む式）"),
                Sheet.Column.number("other", "ほかの句"), Sheet.Column.number("statements", "文")), rows);
    }

    /** 表の行に、画面と同じ名前の絞り込み（含むかどうか、大文字と小文字は区別しない）と並べ替えを当てる。 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> tableRows(Map<String, Object> table, Map<String, String> params) {
        if (table.containsKey("error")) {
            throw new IllegalArgumentException(String.valueOf(table.get("error")));
        }
        String filter = params.getOrDefault("filter", "").trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> row : (List<Map<String, Object>>) table.getOrDefault("rows", List.of())) {
            if (filter.isEmpty() || String.valueOf(row.get("name")).toLowerCase(Locale.ROOT).contains(filter)) {
                rows.add(row);
            }
        }
        String key = params.getOrDefault("rowSort", "total");
        boolean desc = !"0".equals(params.getOrDefault("desc", "1"));
        Comparator<Map<String, Object>> byName = (a, b) ->
                compareNatural(String.valueOf(a.get("name")), String.valueOf(b.get("name")));
        Comparator<Map<String, Object>> order = key.equals("name") || !rows.isEmpty() && !(rows.get(0).get(key)
                instanceof Integer) ? byName : Comparator.comparingInt(r -> (Integer) r.get(key));
        rows.sort((desc ? order.reversed() : order).thenComparing(byName));
        return rows;
    }

    private void shutdown(HttpExchange ex) throws IOException {
        sendJson(ex, 200, Map.of("ok", true));
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            onShutdown.run();
        }, "shutdown");
        t.start();
    }

    // ---- 検索条件 ----

    /**
     * この検索の結果に入っていないかもしれないもの。ライブラリが作る文（libraries）と、SQL の見つからない mapper の
     * 呼び出しの数（unresolvedCalls）と、ストアドプロシージャか関数を呼ぶ文の数（routines、routinesOutside）と、テーブルか列を
     * 読み切れない文（unread、unreadInside、unreadExcluded、unreadStatements）。
     * 数え方は {@link Gaps} に書いた
     */
    static final int MAX_UNREAD_NAMES = 20;

    static Map<String, Object> gaps(LoadResult r, SearchQuery query) {
        Gaps g = Gaps.of(r, query);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("libraries", g.libraries());
        m.put("unresolvedCalls", g.unresolvedCalls());
        m.put("routines", g.routines());
        m.put("routinesOutside", g.routinesOutside());
        m.put("unread", g.unread().size());
        m.put("unreadInside", g.unreadInside());
        m.put("unreadExcluded", g.unreadExcluded());
        // 注記に名前を出す文。多いときは、はじめのものだけ
        m.put("unreadStatements", g.unread().stream().limit(MAX_UNREAD_NAMES)
                .map(i -> Map.of("idx", i, "fullId", r.statements().get(i).fullId())).toList());
        return m;
    }

    static SearchQuery query(Map<String, String> params) {
        return SearchQuery.compile(params.getOrDefault("q", ""), options(params));
    }

    static SearchQuery.Options options(Map<String, String> params) {
        SearchQuery.Mode mode = switch (params.getOrDefault("mode", "all")) {
            case "any" -> SearchQuery.Mode.ANY;
            case "regex" -> SearchQuery.Mode.REGEX;
            default -> SearchQuery.Mode.ALL;
        };
        Set<String> types = new LinkedHashSet<>();
        String typeParam = params.get("types");
        if (typeParam == null) {
            types.addAll(ALL_TYPES);
        } else {
            for (String t : typeParam.split(",")) {
                String u = t.trim().toUpperCase(Locale.ROOT);
                if (ALL_TYPES.contains(u)) {
                    types.add(u);
                }
            }
        }
        // 外した書き方を受け取る。選んだ書き方を受け取ると、その書き方の無いフォルダを開いたときに、どの文も一致しなくなる
        Set<SqlStatement.SourceGroup> without = EnumSet.noneOf(SqlStatement.SourceGroup.class);
        List<String> names = List.of(params.getOrDefault("without", "").split(","));
        for (SqlStatement.SourceGroup g : SqlStatement.SourceGroup.values()) {
            if (names.contains(g.keyword())) {
                without.add(g);
            }
        }
        return new SearchQuery.Options(mode, "1".equals(params.get("case")), "1".equals(params.get("word")),
                "1".equals(params.get("ids")), types, without);
    }

    // ---- 入出力 ----

    /** POST の本文の大きさの上限（バイト） */
    private static final int MAX_POST_BODY = 1024 * 1024;

    /** POST の本文が上限より大きい */
    private static final class BodyTooLargeException extends IOException {
        BodyTooLargeException() {
            super("送られた内容が大きすぎます（1 MB まで）。");
        }
    }

    private static Map<String, String> params(HttpExchange ex) throws IOException {
        Map<String, String> m = new LinkedHashMap<>();
        parseForm(ex.getRequestURI().getRawQuery(), m);
        if (ex.getRequestMethod().equals("POST")) {
            try (InputStream in = ex.getRequestBody()) {
                byte[] body = in.readNBytes(MAX_POST_BODY + 1);
                if (body.length > MAX_POST_BODY) {
                    // 切り詰めて読むと、後ろの値が欠けたまま処理するので、読まずに断る
                    throw new BodyTooLargeException();
                }
                parseForm(new String(body, StandardCharsets.UTF_8), m);
            }
        }
        return m;
    }

    private static void parseForm(String raw, Map<String, String> into) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            String v = eq < 0 ? "" : pair.substring(eq + 1);
            into.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
    }

    /** int に収まらない数（idx=4294967296 など）は、切り詰めて別の値にせず fallback にする */
    private static int parseInt(String s, int fallback) {
        long v = parseLong(s, fallback);
        return v < Integer.MIN_VALUE || v > Integer.MAX_VALUE ? fallback : (int) v;
    }

    private static long parseLong(String s, long fallback) {
        try {
            return s == null ? fallback : Long.parseLong(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = WebServer.class.getResourceAsStream("/web/" + name)) {
            if (in == null) {
                throw new IOException("リソースがありません: " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        sendText(ex, status, "application/json; charset=utf-8", Json.write(body));
    }

    private static void sendText(HttpExchange ex, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        var h = ex.getResponseHeaders();
        h.set("Content-Type", contentType);
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Referrer-Policy", "no-referrer");
        if (contentType.startsWith("text/html")) {
            h.set("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; "
                    + "frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
            h.set("X-Frame-Options", "DENY");
        }
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        }
    }
}
