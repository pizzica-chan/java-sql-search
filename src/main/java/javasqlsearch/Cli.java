package javasqlsearch;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.PatternSyntaxException;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.export.ExportFormat;
import javasqlsearch.export.ExportHead;
import javasqlsearch.export.StatementExport;
import javasqlsearch.model.Caller;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.model.WrapperUse;
import javasqlsearch.search.Gaps;
import javasqlsearch.search.SearchQuery;

/** コマンドラインで検索し、一致した文と展開した SQL を表示する。 */
final class Cli {

    private static final String USAGE = String.join(System.lineSeparator(),
            "使い方: java -jar java-sql-search.jar --cli <フォルダ> [オプション] [検索語...]",
            "  --or          いずれかの語を含む文を探す（既定はすべての語を含む文）",
            "  --regex       検索語を正規表現として扱う",
            "  --case        大文字と小文字を区別する",
            "  --word        単語単位で探す",
            "  --ids         namespace・id・ファイル名も検索する",
            "  --type=T,...  対象の種類（SELECT,INSERT,UPDATE,DELETE）",
            "  --annotated   動的 SQL の条件をコメントで残した SQL を表示する",
            "  --list        SQL を表示せず、一致した文の一覧だけを表示する",
            "  --out=ファイル  表示する代わりに、一致した文をファイルに出力する。形式は拡張子で決める（.csv、.json、.md、.html）",
            "  --            これより後ろの引数は、-- で始まっていてもオプションとして扱わない",
            "",
            "検索語には次の絞り込みの条件も書けます（先頭に - を付けると、条件に合わない文を探します）。",
            "  table:名前    テーブルを使う文（select: insert: update: delete: で操作も指定できる）",
            "  col:名前      列を参照する文（テーブル.列 でも書ける。テーブル.* はテーブルのどれかの列）",
            "  where: join: cond: selcol: group: having: order: set: value:",
            "                その句に列を書いた文（cond: は WHERE・JOIN・HAVING のどれか。例: cond:users.email）",
            "  col@where,order:名前   @ のあとに並べた句のどれかに列を書いた文",
            "  source:mybatis   MyBatis で実行する文（XML、アノテーション、Provider、MyBatis-Plus が作る文）",
            "  source:xml / annotation / provider / mp / jpa / datajdbc / r2dbc / jdbc / java   文の書き方",
            "  db:名前       databaseId（db:none は databaseId の無い文）",
            "  parse:ok / parse:ng   SQL を構文解析できた文 / できなかった文",
            "  called:yes / called:no   Java のコードから呼び出している文 / 呼び出しが見つからない文",
            "  名前の中の * と ? はワイルドカードで、| は「または」の区切りです。");

    private static final Set<String> ALL_TYPES = Set.of("SELECT", "INSERT", "UPDATE", "DELETE");

    private Cli() {
    }

    /**
     * 空白を含む引数は 1 つの語として探すように引用符で囲む。絞り込みの条件（table:my table）は値だけを囲む。
     * 引用符を書いた引数（table:"my table"）と、正規表現のときはそのまま
     */
    static String quoteIfSpaced(String a, SearchQuery.Mode mode) {
        if (!a.contains(" ") || a.contains("\"") || mode == SearchQuery.Mode.REGEX) {
            return a;
        }
        if (SearchQuery.conditionName(a)) {
            int colon = a.indexOf(':');
            return a.substring(0, colon + 1) + "\"" + a.substring(colon + 1) + "\"";
        }
        return "\"" + a + "\"";
    }

    /** ファイルの拡張子から決めた、出力の形式。知らない拡張子なら null */
    private static ExportFormat format(Path file) {
        String name = file.getFileName() == null ? "" : file.getFileName().toString();
        return name.indexOf('.') < 0 ? null : ExportFormat.of(name.substring(name.lastIndexOf('.') + 1)).orElse(null);
    }

    /** ファイルに書けなかった理由 */
    private static String reason(IOException e) {
        if (e instanceof NoSuchFileException) {
            return "出力先のフォルダがありません";
        }
        if (e instanceof AccessDeniedException) {
            return "書き込めないか、ほかのアプリで開いています";
        }
        return e instanceof FileSystemException f && f.getReason() != null ? f.getReason() : e.toString();
    }

    static int run(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println(USAGE);
            return 2;
        }
        if (args[0].startsWith("--")) {
            System.err.println("最初の引数にはフォルダを指定してください。");
            System.err.println(USAGE);
            return 2;
        }
        Path root = Paths.get(args[0]);
        if (!Files.isDirectory(root)) {
            System.err.println((Files.exists(root)
                    ? "ファイルが指定されています。フォルダを指定してください: " : "フォルダが見つかりません: ") + root);
            return 2;
        }
        SearchQuery.Mode mode = SearchQuery.Mode.ALL;
        boolean caseSensitive = false;
        boolean wholeWord = false;
        boolean includeIds = false;
        boolean annotated = false;
        boolean listOnly = false;
        Set<String> types = ALL_TYPES;
        Path out = null;
        boolean optionsDone = false;
        List<String> terms = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (optionsDone) {
                terms.add(a);
                continue;
            }
            switch (a) {
                case "--" -> optionsDone = true;
                case "--or" -> mode = SearchQuery.Mode.ANY;
                case "--regex" -> mode = SearchQuery.Mode.REGEX;
                case "--case" -> caseSensitive = true;
                case "--word" -> wholeWord = true;
                case "--ids" -> includeIds = true;
                case "--annotated" -> annotated = true;
                case "--list" -> listOnly = true;
                default -> {
                    if (a.startsWith("--type=")) {
                        Set<String> chosen = new LinkedHashSet<>();
                        for (String t : a.substring("--type=".length()).toUpperCase(Locale.ROOT).split(",")) {
                            if (!t.isBlank()) {
                                chosen.add(t.trim());
                            }
                        }
                        if (chosen.isEmpty() || !ALL_TYPES.containsAll(chosen)) {
                            System.err.println("--type には SELECT, INSERT, UPDATE, DELETE をカンマで区切って指定してください: "
                                    + a.substring("--type=".length()));
                            return 2;
                        }
                        types = chosen;
                    } else if (a.startsWith("--out=")) {
                        try {
                            out = Paths.get(a.substring("--out=".length()));
                        } catch (InvalidPathException e) {
                            System.err.println("--out のファイルの名前に使えない文字があります: " + e.getInput());
                            return 2;
                        }
                        if (format(out) == null) {
                            System.err.println("--out には、拡張子が .csv、.json、.md、.html のファイルを指定してください: " + out);
                            return 2;
                        }
                    } else if (a.startsWith("--")) {
                        System.err.println("このオプションはありません: " + a);
                        System.err.println(USAGE);
                        return 2;
                    } else {
                        terms.add(a);
                    }
                }
            }
        }
        // 引用符で囲むかは、--regex をどこに書いても同じになるように、オプションを読み終えてから決める
        List<String> quoted = new ArrayList<>();
        for (String t : terms) {
            quoted.add(quoteIfSpaced(t, mode));
        }
        SearchQuery query;
        SearchQuery.Options options = new SearchQuery.Options(mode, caseSensitive, wholeWord, includeIds, types);
        try {
            query = SearchQuery.compile(String.join(" ", quoted), options);
        } catch (PatternSyntaxException e) {
            System.err.println("正規表現が正しくありません: " + e.getDescription());
            return 2;
        }
        for (String p : SearchQuery.problems(String.join(" ", quoted), mode)) {
            System.err.println("検索語: " + p);
        }

        // ${...} の値もたどる。FROM ${table} の文を、呼び出し元が渡す値（table:sales）でも探せるようにするため
        LoadResult result = MapperScanner.load(root, null, true);
        for (String w : result.warnings()) {
            System.err.println("警告: " + w);
        }
        for (String n : result.notes()) {
            System.err.println("お知らせ: " + n);
        }
        if (out != null) {
            List<SqlStatement> matched;
            try {
                matched = result.statements().stream().filter(query::matches).toList();
            } catch (SearchQuery.TooSlowException e) {
                System.err.println(e.getMessage());
                return 2;
            }
            ExportHead head = ExportHead.of("SQL の一覧", result, String.join(" ", quoted), options, query, Map.of());
            try {
                // Files.writeString は、SQL に絵文字の半分だけの文字（対にならないサロゲート）があると例外を投げる
                Files.write(out, StatementExport.write(format(out), head, matched).getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                System.err.println("ファイルに出力できません（" + reason(e) + "）: " + out);
                return 2;
            }
            System.out.println(matched.size() + " 件の文を " + out + " に出力しました。");
            return matched.isEmpty() ? 1 : 0;
        }
        int hits = 0;
        for (SqlStatement s : result.statements()) {
            try {
                if (!query.matches(s)) {
                    continue;
                }
            } catch (SearchQuery.TooSlowException e) {
                System.err.println(e.getMessage());
                return 2;
            }
            hits++;
            System.out.println("== " + s.type() + " " + s.fullId()
                    + (s.databaseId().isEmpty() ? "" : " [databaseId=" + s.databaseId() + "]")
                    + "  (" + s.source().label() + " " + s.relativePath() + ":" + s.startLine() + ")");
            String tables = s.tables().isEmpty() ? "（なし）" : s.tables();
            System.out.println("   テーブル: " + tables
                    + (s.analysis().parsed() ? "" : s.analysis().heuristic()
                            ? "  ※構文解析できないので推定: " + s.analysis().error() : "  ※" + s.analysis().error()));
            if (!listOnly) {
                for (Caller c : s.callers()) {
                    // resultMap のネストした select で実行する文には、コードが呼ぶ文を添える（画面の印と同じ）
                    System.out.println("   呼び出し元: " + c.relativePath() + ":" + c.line() + "  " + c.method()
                            + (c.via().isEmpty() ? "" : "  → " + c.via() + "（resultMap）")
                            + (c.note().isEmpty() ? "" : "  ※" + c.note() + "（候補の文すべてに出す）"));
                }
                for (WrapperUse w : s.wrappers()) {
                    for (String sql : w.sqls()) {
                        System.out.println("   Wrapper の条件: " + w.caller().relativePath() + ":" + w.caller().line() + "  "
                                + sql);
                    }
                }
                for (String note : s.notes()) {
                    System.out.println("   注意: " + note);
                }
                System.out.println(annotated ? s.annotatedSql() : s.plainSql());
                System.out.println();
            }
        }
        Gaps gaps = Gaps.of(result, query);
        List<Integer> unread = gaps.unread();
        if (!unread.isEmpty()) {
            System.err.println("注意: テーブルか列を読み切れないために、条件に一致しなかったのかもしれない文が " + unread.size()
                    + " 件あります: " + String.join("、", unread.stream().limit(10).map(i -> result.statements().get(i).fullId())
                            .toList()) + (unread.size() > 10 ? " など" : ""));
        }
        if (gaps.unreadExcluded() > 0) {
            System.err.println("注意: 一致した文のうち " + gaps.unreadExcluded() + " 件は、テーブルか列を読み切れないので、"
                    + "除く条件（-）に当てはまるのに残っているかもしれません");
        }
        System.err.printf("%d 件 / 全 %d 件（mapper XML %d ファイル、Java %d ファイル）%n",
                hits, result.statements().size(), result.mapperFiles(), result.javaFiles());
        return 0;
    }
}
