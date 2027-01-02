package javasqlsearch.export;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.search.Gaps;
import javasqlsearch.search.SearchQuery;

/**
 * 書き出すファイルの先頭に書く、何をどの条件で調べた結果か。ファイルだけを渡された人にも分かるようにする
 *
 * @param title      表の名前（SQL の一覧、CRUD 表など）
 * @param folder     読み込んだフォルダの名前。パスには利用者の名前が入ることがあるので、最後の名前だけにする
 * @param time       書き出した日時
 * @param conditions 検索の条件と、結果に影響する設定の、名前と値。既定のままの設定も入れる
 * @param notes      結果に入っていないかもしれないもの
 */
public record ExportHead(String title, String folder, String time, Map<String, String> conditions, List<String> notes) {

    private static final int ALL_TYPES = 4;
    private static final int MAX_NAMES = 20;

    /**
     * @param text  検索欄に書いた文字列
     * @param extra 表の上の欄での絞り込みなど、検索のほかの条件
     */
    public static ExportHead of(String title, LoadResult result, String text, SearchQuery.Options options, SearchQuery query,
                                Map<String, String> extra) {
        Map<String, String> conditions = new LinkedHashMap<>();
        conditions.put("検索語", text.isBlank() ? "（なし。すべての文）" : text);
        conditions.put("探し方", switch (options.mode()) {
            case ALL -> "すべての語を含む";
            case ANY -> "いずれかの語を含む";
            case REGEX -> "正規表現";
        });
        conditions.put("大文字・小文字を区別", yes(options.caseSensitive()));
        conditions.put("単語単位", yes(options.wholeWord()));
        conditions.put("ID・ファイル名も検索", yes(options.includeIds()));
        conditions.put("文の種類", options.types().size() >= ALL_TYPES ? "すべて" : options.types().isEmpty() ? "なし"
                : String.join("、", options.types()));
        conditions.put("文の書き方", options.withoutSources().isEmpty() ? "すべて" : options.withoutSources().stream()
                .map(SqlStatement.SourceGroup::label).collect(Collectors.joining("、")) + " を除く");
        conditions.put("${...} の値を呼び出し元からたどる", yes(result.tracesVariables()));
        extra.forEach((name, value) -> {
            if (!value.isBlank()) {
                conditions.put(name, value);
            }
        });
        return new ExportHead(title, folderName(result), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(LocalDateTime.now()),
                conditions, notes(result, query));
    }

    private static String yes(boolean on) {
        return on ? "する" : "しない";
    }

    private static String folderName(LoadResult result) {
        Path name = result.root().toAbsolutePath().normalize().getFileName();
        return name == null ? result.root().toString() : name.toString();
    }

    /** 条件に合うかもしれないのに、結果に入っていないもの。画面の一覧の上に出す注記と同じものを数える */
    private static List<String> notes(LoadResult result, SearchQuery query) {
        Gaps gaps = Gaps.of(result, query);
        List<String> out = new ArrayList<>();
        if (!gaps.unread().isEmpty()) {
            List<String> names = gaps.unread().stream().limit(MAX_NAMES).map(i -> result.statements().get(i).fullId()).toList();
            out.add("テーブルか列を読み切れないために、条件に合うかもしれないのに入っていない文が " + gaps.unread().size() + " 件あります: "
                    + String.join("、", names) + (gaps.unread().size() > MAX_NAMES ? " ほか" : ""));
        }
        if (gaps.unresolvedCalls() > 0) {
            out.add("SQL の見つからない mapper の呼び出しが " + gaps.unresolvedCalls() + " か所あります。その呼び出しで使うテーブルは入っていません。");
        }
        if (!gaps.libraries().isEmpty()) {
            out.add(String.join("、", gaps.libraries()) + " が作る文の一部は入っていません。");
        }
        if (!result.warnings().isEmpty()) {
            out.add("読み込みの警告が " + result.warnings().size() + " 件あります。読めなかった SQL は入っていません。");
        }
        return out;
    }

    /** JSON の先頭の項目 */
    Map<String, Object> json() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title);
        m.put("folder", folder);
        m.put("exportedAt", time);
        m.put("conditions", conditions);
        m.put("notes", notes);
        return m;
    }
}
