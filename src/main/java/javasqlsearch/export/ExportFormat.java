package javasqlsearch.export;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/** 検索の結果を書き出す形式 */
public enum ExportFormat {
    CSV("csv"),
    JSON("json"),
    MARKDOWN("md"),
    HTML("html");

    private final String extension;

    ExportFormat(String extension) {
        this.extension = extension;
    }

    /** ファイルの名前に付ける拡張子 */
    public String extension() {
        return extension;
    }

    /** 拡張子（html、.md など）か名前から決める。知らない形式なら空 */
    public static Optional<ExportFormat> of(String name) {
        String n = name.toLowerCase(Locale.ROOT).replaceFirst("^\\.", "");
        return Arrays.stream(values()).filter(f -> f.extension.equals(n) || f.name().toLowerCase(Locale.ROOT).equals(n)
                || f == HTML && n.equals("htm")).findFirst();
    }
}
