package javasqlsearch.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.prefs.Preferences;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.export.Csv;
import javasqlsearch.export.Json;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class WebServerTest {

    private static final String PREFS_NODE = "javasqlsearch-test";
    private static WebServer server;
    private static String base;
    private static String token;
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    @BeforeAll
    static void start() throws Exception {
        System.setProperty("javasqlsearch.prefsNode", PREFS_NODE);
        server = WebServer.start(0, new AppState(), new Settings(), () -> { });
        base = "http://127.0.0.1:" + server.port();
        String html = get("/", null).body();
        Matcher m = Pattern.compile("name=\"app-token\" content=\"([0-9a-f]+)\"").matcher(html);
        assertTrue(m.find(), "HTML に合言葉が埋め込まれていること");
        token = m.group(1);

        Path root = Paths.get(WebServerTest.class.getResource("/mappers").toURI());
        HttpResponse<String> load = post("/api/load", "folder=" + enc("\"" + root + "\""), token);
        assertEquals(200, load.statusCode(), load.body());
        for (int i = 0; i < 100 && get("/api/state", token).body().contains("\"loading\":true"); i++) {
            Thread.sleep(50);
        }
    }

    @AfterAll
    static void stop() throws Exception {
        server.stop();
        Preferences.userRoot().node(PREFS_NODE).removeNode();
    }

    @Test
    void rejectsRequestsWithoutToken() throws Exception {
        assertEquals(403, get("/api/state", null).statusCode());
        assertEquals(403, get("/api/state", "wrong").statusCode());
        assertEquals(200, get("/api/ping", null).statusCode());
    }

    @Test
    void pageEmbedsTheFilterKindsOfSearchQuery() throws Exception {
        // 画面は、検索欄の語が絞り込みの条件かどうかを、埋め込んだ一覧で見分ける
        String html = get("/", null).body();
        assertTrue(html.contains("<script type=\"application/json\" id=\"search-syntax\">"
                + Json.write(javasqlsearch.search.SearchQuery.syntax()) + "</script>"), html);
        assertTrue(html.contains("\"cond\":[\"JOIN\",\"WHERE\",\"HAVING\"]"), html);
        assertTrue(html.contains("\"otherKinds\":[\"source\",\"db\",\"parse\",\"called\",\"file\"]"), html);
    }

    @Test
    void pingTellsProcessIdForStop() throws Exception {
        // stop.bat は、この pid のプロセスが終わるまで待つ
        assertTrue(get("/api/ping", null).body().contains("\"pid\":" + ProcessHandle.current().pid()),
                get("/api/ping", null).body());
    }

    @Test
    void rejectsOtherOrigins() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/shutdown"))
                .header("X-Token", token).header("Origin", "http://evil.example")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        assertEquals(403, CLIENT.send(req, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void stateAfterLoad() throws Exception {
        String body = get("/api/state", token).body();
        assertTrue(body.contains("\"statements\":31"), body);
        assertTrue(body.contains("\"mapperFiles\":4"), body);
        assertTrue(body.contains("\"warnings\":6"), body);
        // 結果に入っていない呼び出しや列があることを画面に出すための数
        assertTrue(body.contains("\"unresolvedCalls\":0"), body);
        assertTrue(body.contains("\"exampleClasses\":0"), body);
        assertTrue(body.contains("\"kotlinFiles\":0"), body);
        assertTrue(body.contains("\"libraries\":[]"), body);
        assertTrue(body.contains("\"unreadableFiles\":"), body);
        assertTrue(body.contains("\"recentFolders\":[\""), body);
    }

    @Test
    void searchReturnsHitsWithSnippet() throws Exception {
        String body = get("/api/search?q=" + enc("d.id=u.dept_id") + "&types=SELECT,DELETE", token).body();
        assertTrue(body.contains("\"total\":1"), body);
        assertTrue(body.contains("\"id\":\"findByIds\""), body);
        assertTrue(body.contains("\"ranges\":[["), body);
        assertTrue(body.contains("\"typeCounts\":{\"SELECT\":1,\"INSERT\":0,\"UPDATE\":0,\"DELETE\":0}"), body);
    }

    @Test
    void sourceButtonsNarrowTheStatementsAndTheTypeCounts() throws Exception {
        // samples の 102 件は、MyBatis が 87 件（XML 74、アノテーション 7、Provider 1、MyBatis-Plus 5）
        WebServer other = WebServer.start(0, new AppState(), new Settings(), () -> { });
        String was = base;
        String wasToken = token;
        try {
            base = "http://127.0.0.1:" + other.port();
            Matcher m = Pattern.compile("name=\"app-token\" content=\"([0-9a-f]+)\"").matcher(get("/", null).body());
            assertTrue(m.find());
            token = m.group(1);
            post("/api/load", "folder=" + enc(Path.of("samples").toAbsolutePath().toString()), token);
            for (int i = 0; i < 400 && get("/api/state", token).body().contains("\"loading\":true"); i++) {
                Thread.sleep(50);
            }

            // R2DBC の文は無いので、件数に入れない（画面はボタンを出さない）
            assertEquals(Set.of("mybatis:87", "jpa:8", "jdbc:1", "datajdbc:6"), sourceCounts("/api/search?q=&limit=0"));
            // 外した書き方の件数も、選び直したときに増える数として残す。種類の件数は、残した書き方の文だけを数える
            assertEquals(Set.of("mybatis:87", "jpa:8", "jdbc:1", "datajdbc:6"),
                    sourceCounts("/api/search?q=&limit=0&without=mybatis,datajdbc"));
            String jpa = get("/api/search?q=&without=mybatis,datajdbc,jdbc", token).body();
            assertTrue(jpa.contains("\"total\":8,"), jpa);
            assertFalse(jpa.contains("\"sourceKey\":\"xml\""), jpa);
            int sum = 0;
            Matcher t = Pattern.compile("\"(?:SELECT|INSERT|UPDATE|DELETE)\":(\\d+)").matcher(jpa);
            while (t.find()) {
                sum += Integer.parseInt(t.group(1));
            }
            assertEquals(8, sum, jpa);
            // 種類で絞り込むと、書き方の件数はその種類の文だけを数える。一致する文の無い書き方も 0 件として残す
            Set<String> deletes = sourceCounts("/api/search?q=&limit=0&types=DELETE");
            assertTrue(deletes.contains("jdbc:0"), deletes.toString());
            // CSV も同じ条件で出力する（見出しの行と 1 件）
            String gen = get("/api/state", token).body().replaceAll("(?s).*\"generation\":(\\d+).*", "$1");
            String csv = get("/api/export?q=&kind=statements&gen=" + gen + "&without=mybatis,jpa,datajdbc", token).body();
            assertTrue(csv.contains("loansByTitle") && !csv.contains("MyBatis XML"), csv);
            // 知らない名前は無視する
            assertTrue(get("/api/search?q=&limit=0&without=nosuch", token).body().contains("\"total\":102,"));
        } finally {
            base = was;
            token = wasToken;
            other.stop();
        }
    }

    /** 検索の結果の、書き方ごとの件数（「jpa:8」の形） */
    private static Set<String> sourceCounts(String path) throws Exception {
        String body = get(path, token).body();
        Matcher m = Pattern.compile("\"sourceCounts\":\\{([^}]*)\\}").matcher(body);
        assertTrue(m.find(), body);
        return Set.of(m.group(1).replace("\"", "").split(","));
    }

    @Test
    void searchWithLimitZeroReturnsOnlyTheCount() throws Exception {
        String full = get("/api/search?q=" + enc("tenant_id"), token).body();
        String count = get("/api/search?q=" + enc("tenant_id") + "&limit=0", token).body();
        Matcher total = Pattern.compile("\"total\":(\\d+)").matcher(full);
        assertTrue(total.find(), full);
        assertTrue(count.contains("\"total\":" + total.group(1) + ","), count);
        assertTrue(count.contains("\"hits\":[]"), count);
    }

    @Test
    void filesListsStatementFilesWithHitCounts() throws Exception {
        String body = get("/api/files?q=" + enc("table:products"), token).body();
        assertTrue(body.contains("{\"path\":\"com/example/ProductMapper.xml\",\"total\":"), body);
        Matcher m = Pattern.compile("\"path\":\"com/example/UserMapper.xml\",\"total\":(\\d+),\"hits\":(\\d+)")
                .matcher(body);
        assertTrue(m.find(), body);
        assertEquals("0", m.group(2), body);
        assertTrue(Integer.parseInt(m.group(1)) > 0, body);
        // 文の無いファイルも、文の数を 0 にして返す。ソースのタブにも表示できる
        assertTrue(body.contains("{\"path\":\"config/db.properties\",\"total\":0,\"hits\":0}"), body);
        assertEquals(200, get("/api/source?gen=" + generation() + "&path=" + enc("config/db.properties"), token).statusCode());
    }

    @Test
    void fileReturnsContentAndStatementLines() throws Exception {
        String gen = generation();
        String body = get("/api/file?gen=" + gen + "&path=" + enc("com/example/UserMapper.xml")
                + "&q=" + enc("users"), token).body();
        assertTrue(body.contains("\"lang\":\"xml\""), body);
        assertTrue(body.contains("mapper namespace="), body);
        assertTrue(body.contains("\"startLine\":"), body);
        assertTrue(body.contains("\"match\":true"), body);
        assertTrue(body.contains("\"ranges\":[["), body);
        // 読み込んだ文のファイルのほかは返さない
        assertEquals(404, get("/api/file?gen=" + gen + "&path=" + enc("config/db.properties"), token).statusCode());
        assertEquals(404, get("/api/file?gen=" + gen + "&path=" + enc("../../pom.xml"), token).statusCode());
        assertEquals(409, get("/api/file?gen=999&path=" + enc("com/example/UserMapper.xml"), token).statusCode());
    }

    @Test
    void filesWithBrokenRegexCountNoHits() throws Exception {
        // 正しくない正規表現では、どのファイルにも一致した文を数えず、検索の一覧と同じく誤りを返す
        String body = get("/api/files?mode=regex&q=" + enc("(abc"), token).body();
        assertTrue(body.contains("\"error\":\"正規表現が正しくありません"), body);
        assertTrue(!body.matches("(?s).*\"hits\":[1-9].*"), body);
    }

    @Test
    void fileFilterMatchesFilesAndFolders() throws Exception {
        String one = get("/api/search?q=" + enc("file:com/example/UserMapper.xml") + "&limit=0", token).body();
        String files = get("/api/files", token).body();
        Matcher m = Pattern.compile("\"path\":\"com/example/UserMapper.xml\",\"total\":(\\d+)").matcher(files);
        assertTrue(m.find(), files);
        assertTrue(one.contains("\"total\":" + m.group(1) + ","), one);
        String folder = get("/api/search?q=" + enc("file:com\\example") + "&limit=0", token).body();
        String broken = get("/api/search?q=" + enc("-file:com/example") + "&limit=0", token).body();
        String all = get("/api/search?limit=0", token).body();
        Matcher a = Pattern.compile("\"total\":(\\d+)").matcher(all);
        Matcher f = Pattern.compile("\"total\":(\\d+)").matcher(folder);
        Matcher b = Pattern.compile("\"total\":(\\d+)").matcher(broken);
        assertTrue(a.find() && f.find() && b.find(), all + folder + broken);
        assertEquals(Integer.parseInt(a.group(1)), Integer.parseInt(f.group(1)) + Integer.parseInt(b.group(1)));
        assertTrue(Integer.parseInt(b.group(1)) > 0, broken);
        String glob = get("/api/search?q=" + enc("file:*Product*") + "&limit=0", token).body();
        assertTrue(!glob.contains("\"total\":0,"), glob);
    }

    @Test
    void impactReturnsStatementsRoutesAndCsv() throws Exception {
        String gen = generation();
        HttpResponse<String> res = get("/api/impact?gen=" + gen + "&q=" + enc("table:accounts"), token);
        assertEquals(200, res.statusCode(), res.body());
        assertTrue(res.body().contains("\"statements\":[{\"idx\":"), res.body());
        assertTrue(res.body().contains("\"tops\":["), res.body());
        assertTrue(res.body().contains("\"methods\":{"), res.body());
        assertEquals(409, get("/api/impact?gen=999&q=x", token).statusCode());

        String csv = get("/api/export?kind=impact&q=" + enc("table:accounts"), token).body();
        assertTrue(csv.startsWith("﻿\"区分\",\"文の種類\""), csv);
        // 呼び出しの木を作ったあとでも、ほかの世代のメソッドは開かない
        assertEquals(409, post("/api/open", "method=0&gen=999", token).statusCode());
        assertEquals(404, post("/api/open", "method=999999&gen=" + gen, token).statusCode());
    }

    @Test
    void flowReturnsTheCodeAndCallersOfEachMethod() throws Exception {
        String gen = generation();
        String search = get("/api/search?q=" + enc("table:accounts"), token).body();
        Matcher idx = Pattern.compile("\"idx\":(\\d+)").matcher(search);
        assertTrue(idx.find(), search);
        // このフォルダの Java には mapper を呼ぶコードが無いので、文を呼び出している所は無い
        String flow = get("/api/flow?gen=" + gen + "&idx=" + idx.group(1), token).body();
        assertTrue(flow.contains("\"starts\":[]"), flow);
        // メソッドの段は、そのメソッドのコードと呼び出し元を返す
        HttpResponse<String> node = get("/api/flow?gen=" + gen + "&method=0&line=1&callee=x", token);
        assertEquals(200, node.statusCode(), node.body());
        assertTrue(node.body().contains("\"callee\":\"x\""), node.body());
        assertTrue(node.body().contains("\"text\":"), node.body());
        assertTrue(node.body().contains("\"callers\":["), node.body());
        assertEquals(404, get("/api/flow?gen=" + gen + "&method=999999", token).statusCode());
        assertEquals(409, get("/api/flow?gen=999&idx=0", token).statusCode());
    }

    @Test
    void callersFromTheCallGraphComeAfterTheGraphIsBuilt() throws Exception {
        String gen = generation();
        // 呼び出しの木を作り終えるまでは pending。このフォルダの Java には mapper を呼ぶコードが無いので、足す呼び出しは無い
        String callers = "";
        for (int i = 0; i < 200; i++) {
            callers = get("/api/callers?gen=" + gen + "&idx=0", token).body();
            if (callers.contains("\"pending\":false")) {
                break;
            }
            Thread.sleep(50);
        }
        assertTrue(callers.contains("\"pending\":false") && callers.contains("\"callers\":[]"), callers);
        // 木ができたあとの文の詳細は、待たずに足した呼び出し元を返す
        String stmt = get("/api/statement?gen=" + gen + "&idx=0", token).body();
        assertTrue(!stmt.contains("callersPending"), stmt);
        assertEquals(409, get("/api/callers?gen=999&idx=0", token).statusCode());
        assertEquals(404, get("/api/callers?gen=" + gen + "&idx=999999", token).statusCode());
        // int に収まらない番号（2 の 32 乗）を 0 番の文にしない
        assertEquals(404, get("/api/callers?gen=" + gen + "&idx=4294967296", token).statusCode());
    }

    private static String generation() throws Exception {
        Matcher gen = Pattern.compile("\"generation\":(\\d+)").matcher(get("/api/state", token).body());
        assertTrue(gen.find());
        return gen.group(1);
    }

    @Test
    void variablesAndTheirValues() throws Exception {
        String gen = generation();
        String search = get("/api/search?q=" + enc("ORDER BY ${column}"), token).body();
        assertTrue(search.contains("\"vars\":[{\"name\":\"column\",\"values\":[],\"open\":true}"), search);
        Matcher idx = Pattern.compile("\"idx\":(\\d+)").matcher(search);
        assertTrue(idx.find(), search);
        String stmt = get("/api/statement?gen=" + gen + "&idx=" + idx.group(1), token).body();
        assertTrue(stmt.contains("\"variables\":[{\"name\":\"column\",\"param\":\"\""), stmt);

        // 呼び出しの木を作り終えるまでは pending、作り終えたら値を返す
        String values = "";
        for (int i = 0; i < 200; i++) {
            values = get("/api/varvalues?gen=" + gen + "&idxs=" + idx.group(1), token).body();
            if (values.contains("\"pending\":false")) {
                break;
            }
            Thread.sleep(50);
        }
        assertTrue(values.contains("\"" + idx.group(1) + "\":[{\"name\":\"column\""), values);
        assertTrue(values.contains("\"deep\":true"), values);
        assertEquals(409, get("/api/varvalues?gen=999&idxs=0", token).statusCode());
        assertEquals(400, get("/api/trace?gen=" + gen + "&path=x&line=1&param=" + enc("a b"), token).statusCode());

        // 設定でたどらないようにすると、呼び出しの木を使わない
        String off = post("/api/settings", "traceVariables=false", token).body();
        assertTrue(off.contains("\"traceVariables\":false"), off);
        String none = get("/api/varvalues?gen=" + gen + "&idxs=" + idx.group(1), token).body();
        assertTrue(none.contains("\"off\":true"), none);
        assertTrue(post("/api/settings", "traceVariables=true", token).body().contains("\"traceVariables\":true"));
        // 保存できない長さのエディタのコマンドは 400 で断り、値を返さない
        String longCommand = "x".repeat(9000);
        HttpResponse<String> tooLong = post("/api/settings", "editorCommand=" + longCommand, token);
        assertEquals(400, tooLong.statusCode());
        assertTrue(!tooLong.body().contains(longCommand), tooLong.body());
        // 1 MB より大きい本文は、切り詰めて読まずに 413 で断る
        assertEquals(413, post("/api/settings", "traceVariables=true&pad=" + "y".repeat(1024 * 1024), token)
                .statusCode());
    }

    @Test
    void sourceReturnsCallerAndMethodFiles() throws Exception {
        String gen = generation();
        String search = get("/api/search?q=" + enc("tenant_id"), token).body();
        Matcher idx = Pattern.compile("\"idx\":(\\d+)").matcher(search);
        assertTrue(idx.find(), search);
        // 文だけを渡すと、文を書いたファイル
        String stmt = get("/api/source?gen=" + gen + "&idx=" + idx.group(1), token).body();
        assertTrue(stmt.contains("\"path\":\"com/example/UserMapper.xml\""), stmt);
        assertTrue(stmt.contains("\"lang\":\"xml\""), stmt);
        assertTrue(stmt.contains("\"text\":\"\\u003c?xml"), stmt);
        // 呼び出し元の番号が無ければ 404、ほかの世代なら 409
        assertEquals(404, get("/api/source?gen=" + gen + "&idx=" + idx.group(1) + "&caller=5", token).statusCode());
        assertEquals(409, get("/api/source?gen=999&idx=" + idx.group(1), token).statusCode());

        // 影響範囲のメソッドは、呼び出しの木を作ったあとに、そのメソッドのファイルと指定した行
        assertEquals(200, get("/api/impact?gen=" + gen + "&q=" + enc("table:accounts"), token).statusCode());
        HttpResponse<String> method = get("/api/source?gen=" + gen + "&method=0&line=3", token);
        assertEquals(200, method.statusCode(), method.body());
        assertTrue(method.body().contains("\"lang\":\"java\""), method.body());
        assertTrue(method.body().contains("\"line\":3"), method.body());
        assertEquals(404, get("/api/source?gen=" + gen + "&method=999999", token).statusCode());

        // path を渡すと、読み込んだフォルダの中のそのファイル。ほかのファイルは 404
        String provider = "com/example/AccountSqlProvider.java";
        String byPath = get("/api/source?gen=" + gen + "&path=" + enc(provider) + "&line=49", token).body();
        assertTrue(byPath.contains("\"path\":\"" + provider + "\""), byPath);
        assertTrue(byPath.contains("\"line\":49"), byPath);
        assertEquals(404, get("/api/source?gen=" + gen + "&path=" + enc("../pom.xml"), token).statusCode());
        assertEquals(409, get("/api/source?gen=999&path=" + enc(provider), token).statusCode());
    }

    @Test
    void definitionFindsMethodsTypesAndStatements() throws Exception {
        String gen = generation();
        String provider = "/api/definition?gen=" + gen + "&path=" + enc("com/example/AccountSqlProvider.java");
        // 呼び出している行の名前は、呼び出しの先のメソッド
        String call = get(provider + "&atLine=49&name=describe", token).body();
        assertTrue(call.contains("\"label\":\"AccountSqlProvider.describe\""), call);
        assertTrue(call.contains("\"line\":53"), call);
        // 呼び出しの語の候補には、上限で打ち切ったときに分かるように、全体の数を付ける
        assertTrue(call.contains("\"definitionCount\":1,\"sameIdCount\":0"), call);
        // クラスの名前は、クラスの宣言
        String type = get(provider + "&atLine=14&name=Tables", token).body();
        assertTrue(type.contains("\"kind\":\"type\",\"label\":\"com.example.Tables\",\"path\":\"com/example/Tables.java\","
                + "\"line\":3"), type);
        // mapper のメソッドを宣言した行の名前は、そのメソッドの文と呼び出し元。同じメソッドの宣言は候補に入れない
        String mapper = get("/api/definition?gen=" + gen + "&path=" + enc("com/example/AccountMapper.java")
                + "&atLine=12&name=findById", token).body();
        assertTrue(!mapper.contains("\"label\":\"AccountMapper.findById\""), mapper);
        assertTrue(mapper.contains("\"kind\":\"statement\""), mapper);
        assertTrue(mapper.contains("\"label\":\"AccountMapper.findById（"), mapper);
        assertTrue(mapper.contains("\"declared\":true,\"relatedCount\":0,\"callers\":[],\"callerCount\":0"), mapper);
        // Java のソースには、文を呼んでいる行を付ける（このフォルダの Java には mapper を呼ぶコードが無い）
        String source = get("/api/source?gen=" + gen + "&path=" + enc("com/example/AccountMapper.java"), token).body();
        assertTrue(source.contains("\"statementCalls\":[]"), source);
        // 識別子でない名前は 400、ほかの世代なら 409
        assertEquals(400, get(provider + "&atLine=49&name=" + enc("a.b"), token).statusCode());
        assertEquals(409, get("/api/definition?gen=999&name=describe", token).statusCode());
    }

    @Test
    void invalidRegexIsReported() throws Exception {
        String body = get("/api/search?mode=regex&q=" + enc("(abc"), token).body();
        assertTrue(body.contains("\"error\":\"正規表現が正しくありません"), body);
    }

    @Test
    void statementDetailAndStaleGeneration() throws Exception {
        String search = get("/api/search?q=" + enc("tenant_id"), token).body();
        Matcher idx = Pattern.compile("\"idx\":(\\d+)").matcher(search);
        assertTrue(idx.find(), search);
        Matcher gen = Pattern.compile("\"generation\":(\\d+)").matcher(search);
        assertTrue(gen.find(), search);
        String body = get("/api/statement?idx=" + idx.group(1) + "&gen=" + gen.group(1)
                + "&q=tenant_id", token).body();
        assertTrue(body.contains("\"fullId\":\"com.example.UserMapper.deleteOld\""), body);
        assertTrue(body.contains("\"raw\":{\"text\":\"\\u003cdelete id="), body);
        assertEquals(409, get("/api/statement?idx=" + idx.group(1) + "&gen=999", token).statusCode());
    }

    @Test
    void exportCsv() throws Exception {
        // ほかの世代（ほかのタブで読み込み直す前）の画面からの出力は 409、いまの世代なら出す
        assertEquals(409, get("/api/export?gen=999&q=" + enc("出荷済み"), token).statusCode());
        assertEquals(200, get("/api/export?gen=" + generation() + "&q=" + enc("出荷済み"), token).statusCode());
        assertTrue(get("/api/warnings", token).body().contains("\"generation\":" + generation()));
        String body = get("/api/export?q=" + enc("出荷済み"), token).body();
        assertTrue(body.startsWith("\uFEFF\"種類\""), body);
        assertTrue(body.contains("\"SELECT\",\"jp.example.OrderMapper\",\"findOrders\""), body);
    }

    @Test
    void exportCrudAndColumnTables() throws Exception {
        String crud = get("/api/export?kind=tables&q=" + enc("table:users") + "&filter=user&rowSort=name&desc=0",
                token).body();
        assertTrue(crud.startsWith("\uFEFF\"テーブル\",\"C（作る）\""), crud);
        assertTrue(crud.contains("\"users\",\"1\",\"2\",\"1\",\"1\",\"5\""), crud);
        for (String line : crud.split("\r\n")) {
            assertTrue(line.isEmpty() || line.contains("テーブル") || line.toLowerCase().contains("user"), line);
        }
        String cols = get("/api/export?kind=columns&q=&table=departments", token).body();
        assertTrue(cols.contains("\"departments.id\",\"0\",\"1\",\"0\""), cols);
    }

    /** どの一覧も、どの形式でも出力できる。表の中身は CSV と同じ */
    @Test
    void exportFormats() throws Exception {
        for (String kind : List.of("statements", "tables", "columns", "impact")) {
            String base = "/api/export?kind=" + kind + "&q=" + enc("table:users") + "&format=";
            String json = get(base + "json", token).body();
            assertTrue(json.startsWith("{\"title\":") && json.contains("\"検索語\":\"table:users\""), json);
            String md = get(base + "markdown", token).body();
            assertTrue(md.startsWith("# ") && md.contains("- **検索語**: table:users") && md.contains("| --- |"), md);
            HttpResponse<String> html = get(base + "html", token);
            assertTrue(html.body().startsWith("<!DOCTYPE html>") && html.body().contains("<table>"), html.body());
            // ブラウザーで直接開いても、このサーバーのページとして表示しない
            assertTrue(html.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"), kind);
            assertEquals(get("/api/export?kind=" + kind + "&q=" + enc("table:users"), token).body(), get(base + "csv", token).body());
        }
        String tables = get("/api/export?kind=tables&format=json&q=" + enc("table:users") + "&filter=users", token).body();
        assertTrue(tables.contains("\"名前の絞り込み\":\"users\"") && tables.contains("\"create\":1,\"read\":2"), tables);
        String columns = get("/api/export?kind=columns&format=markdown&q=&table=departments", token).body();
        assertTrue(columns.contains("| departments.id | 0 | 1 | 0 |"), columns);
        // 表の並べ替えも先頭に書く
        for (var sort : Map.of("", "文が多い順", "&rowSort=c&desc=0", "C が少ない順", "&rowSort=name&desc=0", "名前の順", "&rowSort=name&desc=1",
                "名前の順（逆順）").entrySet()) {
            String sorted = get("/api/export?kind=tables&format=json&q=" + sort.getKey(), token).body();
            assertTrue(sorted.contains("\"並び順\":\"" + sort.getValue() + "\""), sorted);
        }
        assertEquals(400, get("/api/export?format=xlsx&q=", token).statusCode());
    }

    @Test
    void csvValuesThatExcelTreatsAsFormulasAreEscaped() {
        assertEquals("'=1+1", Csv.safe("=1+1"));
        assertEquals("'-- comment", Csv.safe("-- comment"));
        assertEquals("'@SUM(A1)", Csv.safe("@SUM(A1)"));
        assertEquals("SELECT 1", Csv.safe("SELECT 1"));
        StringBuilder sb = new StringBuilder();
        Csv.row(sb, List.of("+x", "a\"b"));
        assertEquals("\"'+x\",\"a\"\"b\"\r\n", sb.toString());
    }

    @Test
    void crudTableCountsStatementsPerTable() throws Exception {
        String body = get("/api/tables?q=" + enc("table:users"), token).body();
        // users を使う文: findByIds(R), updateUser(U), insertUser(C), deleteOld(D), countAll(R)
        assertTrue(body.contains("{\"name\":\"users\",\"c\":1,\"r\":2,\"u\":1,\"d\":1,\"total\":5}"), body);
        assertTrue(body.contains("\"statements\":5"), body);
    }

    @Test
    void columnTableCountsStatementsPerClause() throws Exception {
        String body = get("/api/columns?q=&table=departments", token).body();
        // departments の列は findByIds の JOIN の d.id だけ
        assertTrue(body.contains("{\"name\":\"departments.id\",\"select\":0,\"join\":1,\"where\":0,\"group\":0,"
                + "\"having\":0,\"order\":0,\"set\":0,\"value\":0,\"other\":0,\"total\":1}"), body);
        assertTrue(body.contains("\"columnCount\":1"), body);
    }

    @Test
    void schemaListsTablesAndColumns() throws Exception {
        String body = get("/api/schema", token).body();
        assertTrue(body.contains("{\"name\":\"departments\",\"columns\":[\"id\"]}"), body);
    }

    @Test
    void statementShowsColumnClauses() throws Exception {
        String hits = get("/api/search?q=" + enc("join:users.dept_id"), token).body();
        Matcher m = Pattern.compile("\"idx\":(\\d+)").matcher(hits);
        assertTrue(m.find(), hits);
        Matcher gen = Pattern.compile("\"generation\":(\\d+)").matcher(hits);
        assertTrue(gen.find(), hits);
        String body = get("/api/statement?idx=" + m.group(1) + "&gen=" + gen.group(1), token).body();
        assertTrue(body.contains("{\"name\":\"users.dept_id\",\"clauses\":[\"JOIN\"]}"), body);
    }

    @Test
    void searchHitsCarrySourceAndTables() throws Exception {
        String body = get("/api/search?q=" + enc("source:provider table:account_history"), token).body();
        assertTrue(body.contains("\"total\":2"), body);
        assertTrue(body.contains("\"sourceLabel\":\"MyBatis Provider\",\"sourceKey\":\"provider\""), body);
        assertTrue(body.contains("{\"name\":\"account_history\",\"ops\":\"D\"}"), body);
    }

    @Test
    void loadRejectsMissingFolder() throws Exception {
        HttpResponse<String> r = post("/api/load", "folder=" + enc("C:\\no\\such\\folder"), token);
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("フォルダが見つかりません"), r.body());
    }

    @Test
    void loadRejectsFile() throws Exception {
        Path file = Paths.get(WebServerTest.class.getResource("/mappers").toURI()).resolve("mybatis-config.xml");
        HttpResponse<String> r = post("/api/load", "folder=" + enc(file.toString()), token);
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("ファイルが指定されています"), r.body());
    }

    @Test
    void searchIsSortedBeforeTheLimit() throws Exception {
        // 並べ替えはサーバーで行い、上限で切る前に全件を並べる
        List<String> ids = new ArrayList<>();
        Matcher m = Pattern.compile("\"namespace\":\"([^\"]*)\",\"id\":\"([^\"]*)\"")
                .matcher(get("/api/search?q=&sort=id", token).body());
        while (m.find()) {
            ids.add(m.group(1) + "." + m.group(2));
        }
        assertEquals(31, ids.size(), ids.toString());
        List<String> sorted = new ArrayList<>(ids);
        sorted.sort(WebServer::compareNatural);
        assertEquals(sorted, ids);

        List<String> types = new ArrayList<>();
        Matcher t = Pattern.compile("\"type\":\"([A-Z]+)\"").matcher(get("/api/search?q=&sort=type", token).body());
        while (t.find()) {
            types.add(t.group(1));
        }
        List<String> order = List.of("SELECT", "INSERT", "UPDATE", "DELETE");
        for (int i = 1; i < types.size(); i++) {
            assertTrue(order.indexOf(types.get(i - 1)) <= order.indexOf(types.get(i)), types.toString());
        }
    }

    /** 一覧は続いて並ぶ文を見出しでまとめるので、同じファイルや同じ namespace の文が離れないように並べる */
    @Test
    void statementsOfTheSameFileOrNamespaceStayTogether() throws Exception {
        // LoanMapper.java には、アノテーションの文と MyBatis-Plus が作る文があり、読み込んだ順では離れている
        List<SqlStatement> list = MapperScanner.load(Path.of("samples").toAbsolutePath(), null, true).statements();
        assertTrue(splitGroups(list, SqlStatement::relativePath) > 0);

        assertEquals(0, splitGroups(sorted(list, "file"), SqlStatement::relativePath));
        assertEquals(0, splitGroups(sorted(list, "id"), SqlStatement::namespace));
        assertEquals(0, splitGroups(sorted(list, "type"), SqlStatement::type));
    }

    private static List<SqlStatement> sorted(List<SqlStatement> list, String sort) {
        List<Integer> order = new ArrayList<>(IntStream.range(0, list.size()).boxed().toList());
        WebServer.sortMatches(order, list, sort);
        return order.stream().map(list::get).toList();
    }

    /** 同じキーの文のあいだに、ほかのキーの文が入っている所の数 */
    private static int splitGroups(List<SqlStatement> list, Function<SqlStatement, String> key) {
        Set<String> seen = new HashSet<>();
        String last = null;
        int split = 0;
        for (SqlStatement s : list) {
            String k = key.apply(s);
            if (!k.equals(last) && !seen.add(k)) {
                split++;
            }
            last = k;
        }
        return split;
    }

    @Test
    void naturalOrderComparesNumbersAsNumbers() {
        List<String> names = new ArrayList<>(List.of("m.Find10", "m.find2", "m.find02x", "m.find1", "M.a"));
        names.sort(WebServer::compareNatural);
        assertEquals(List.of("M.a", "m.find1", "m.find2", "m.find02x", "m.Find10"), names);
        // 自然な順で同じになる名前も、TreeMap のキーとして 1 つにまとめない（Issue #2）
        java.util.Map<String, Integer> files = new java.util.TreeMap<>(WebServer::compareNatural);
        for (String f : List.of("file1.java", "file01.java", "A.java", "a.java")) {
            files.put(f, 1);
        }
        assertEquals(4, files.size(), files.toString());
    }

    @Test
    void getIsNotAllowedForActions() throws Exception {
        assertEquals(405, get("/api/shutdown", token).statusCode());
    }

    @Test
    void editorCommandIsSplitWithoutShell() {
        assertEquals(List.of("code", "-g", "C:\\a b\\M.xml:12"),
                EditorCommand.build("code -g \"{file}:{line}\"", "C:\\a b\\M.xml", 12));
        assertEquals(List.of("C:\\Program Files\\Notepad++\\notepad++.exe", "-n3", "x & y.xml"),
                EditorCommand.build("\"C:\\Program Files\\Notepad++\\notepad++.exe\" -n{line} \"{file}\"", "x & y.xml", 3));
        // パスの中の {line} という名前のフォルダは、行番号に置き換えない
        assertEquals(List.of("code", "-g", "C:\\{line}\\M.xml:7"),
                EditorCommand.build("code -g \"{file}:{line}\"", "C:\\{line}\\M.xml", 7));
    }

    @Test
    void cleanPathRemovesQuotes() {
        assertEquals("C:\\a b", WebServer.cleanPath("  \"C:\\a b\"  "));
    }

    /** 呼び出しの木を作っている途中の 202 には、画面と同じく、作り終えるまで同じ要求を送り直す */
    private static HttpResponse<String> get(String path, String tok) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path));
        if (tok != null) {
            b.header("X-Token", tok);
        }
        HttpResponse<String> res = CLIENT.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
        for (int i = 0; i < 600 && res.statusCode() == 202 && res.body().contains("graphPending"); i++) {
            Thread.sleep(100);
            res = CLIENT.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
        }
        return res;
    }

    private static HttpResponse<String> post(String path, String form, String tok) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                .header("X-Token", tok)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        return CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
