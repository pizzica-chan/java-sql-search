package javasqlsearch.javasrc;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * データベースを使うが、このツールが SQL を読まないライブラリ。import と、コードに書いたパッケージ付きの名前で見分けて、使っているファイルがあることを警告に出す。
 * 読まないライブラリに気づいたら、ここに 1 行足す。読めるようにしたら、その行を消す
 */
enum UnreadLibrary {
    JOOQ("jOOQ", "org.jooq."),
    DOMA("Doma", "org.seasar.doma."),
    S2JDBC("S2JDBC", "org.seasar.extension.jdbc."),
    IBATIS("iBATIS 2", "com.ibatis.sqlmap.", "org.springframework.orm.ibatis."),
    JDBI("Jdbi", "org.jdbi.", "org.skife.jdbi."),
    // Q で始まるクラスを Predicate として渡すだけのファイルは、Spring Data JPA のリポジトリのメソッドを呼ぶ
    QUERYDSL("Querydsl", "com.querydsl.jpa.", "com.querydsl.sql.",
            "org.springframework.data.jpa.repository.support.QuerydslRepositorySupport"),
    SPRING_DATA_TEMPLATE("Spring Data の JdbcAggregateTemplate か R2dbcEntityTemplate",
            "org.springframework.data.jdbc.core.JdbcAggregate", "org.springframework.data.r2dbc.core.R2dbcEntity"),
    SPRING_BATCH_PAGING("Spring Batch のページごとに読む ItemReader など", "org.springframework.batch.item.database.JdbcPaging",
            "org.springframework.batch.item.database.JpaPaging", "org.springframework.batch.item.database.JpaCursor",
            "org.springframework.batch.item.database.Hibernate", "org.springframework.batch.item.database.StoredProcedure",
            "org.springframework.batch.item.database.builder.JdbcPaging",
            "org.springframework.batch.item.database.builder.JpaPaging",
            "org.springframework.batch.item.database.builder.JpaCursor",
            "org.springframework.batch.item.database.builder.Hibernate",
            "org.springframework.batch.item.database.builder.StoredProcedure",
            "org.springframework.batch.item.database.support."),
    R2DBC_SPI("R2DBC の Connection", "io.r2dbc.spi.Connection;", "io.r2dbc.spi.Statement;"),
    PANACHE("Quarkus の Panache", "io.quarkus.hibernate.orm.panache.", "io.quarkus.hibernate.reactive.panache."),
    JAKARTA_DATA("Jakarta Data", "jakarta.data.repository."),
    MICRONAUT_DATA("Micronaut Data", "io.micronaut.data."),
    EBEAN("Ebean", "io.ebean.", "com.avaje.ebean."),
    SQL2O("Sql2o", "org.sql2o."),
    HUTOOL("Hutool の Db", "cn.hutool.db."),
    BEETLSQL("BeetlSQL", "org.beetl.sql."),
    VERTX("Vert.x の SQL クライアント", "io.vertx.sqlclient.", "io.vertx.mutiny.sqlclient.", "io.vertx.reactivex.sqlclient.",
            "io.vertx.rxjava3.sqlclient.");

    private final String label;
    private final List<String> prefixes;

    UnreadLibrary(String label, String... prefixes) {
        this.label = label;
        // Spring Batch 6 で、パッケージの名前が変わった
        this.prefixes = Stream.of(prefixes).flatMap(p -> Stream.of(p, p.replace(".batch.item.", ".batch.infrastructure.item.")))
                .distinct().toList();
    }

    /**
     * import に書いた名前（org.jooq.DSLContext;）。すべてのファイルで調べるので、正規表現を使わずに探す
     */
    private static List<String> imports(String text) {
        List<String> out = new ArrayList<>();
        for (int at = text.indexOf("import"); at >= 0; at = text.indexOf("import", at + 6)) {
            int before = at - 1;
            while (before >= 0 && (text.charAt(before) == ' ' || text.charAt(before) == '\t')) {
                before--;
            }
            int end = text.indexOf(';', at);
            // import と名前の間は、タブや改行でもよい
            if (end >= 0 && Character.isWhitespace(text.charAt(at + 6)) && (before < 0 || "\n\r;\uFEFF".indexOf(text.charAt(before)) >= 0)) {
                String name = text.substring(at + 7, end + 1).strip();
                boolean isStatic = name.startsWith("static") && Character.isWhitespace(name.charAt(6));
                out.add((isStatic ? name.substring(7) : name).replaceAll("\\s+", ""));
            }
        }
        return out;
    }

    /**
     * import を書かずに、org.jooq.DSLContext のようにパッケージ付きの名前で使っているか。import、package、コメントの行と、
     * 文字列の中は数えない
     */
    private boolean named(String text) {
        for (String p : prefixes) {
            String name = p.replace(";", "");
            for (int at = text.indexOf(name); at >= 0; at = text.indexOf(name, at + name.length())) {
                char before = at == 0 ? '\n' : text.charAt(at - 1);
                if (before == '"' || before == '.' || Character.isJavaIdentifierPart(before)) {
                    continue;
                }
                String line = text.substring(Math.max(text.lastIndexOf('\n', at - 1), text.lastIndexOf(';', at - 1)) + 1, at)
                        .strip();
                if (!line.startsWith("import") && !line.startsWith("package") && !line.startsWith("*") && !line.startsWith("/*")
                        && !line.contains("//")) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean usedIn(String text, List<String> imports) {
        return prefixes.stream().anyMatch(p -> imports.stream().anyMatch(i -> i.startsWith(p)
                // 型まで決めているもの（JdbcPaging など）は、* の import なら、その型を使っているかも見る
                || i.equals(p.substring(0, p.lastIndexOf('.') + 1) + "*;") && text.contains(p.substring(p.lastIndexOf('.') + 1)
                        .replace(";", ""))));
    }

    /** ライブラリごとの、使っているファイル */
    static final class Files {

        private final Map<UnreadLibrary, List<String>> files = new EnumMap<>(UnreadLibrary.class);

        void add(String relativePath, String text) {
            List<String> imports = imports(text);
            for (UnreadLibrary l : values()) {
                if (l.usedIn(text, imports) || l.named(text)) {
                    files.computeIfAbsent(l, k -> new ArrayList<>()).add(relativePath);
                }
            }
        }

        /** 警告の文。使っているライブラリが無ければ null */
        String warning() {
            if (files.isEmpty()) {
                return null;
            }
            return "このツールが SQL を読まないライブラリを使っています（" + files.entrySet().stream()
                    .map(e -> e.getKey().label + ": " + e.getValue().size() + " ファイル、" + e.getValue().get(0)
                            + (e.getValue().size() > 1 ? " など" : ""))
                    .collect(Collectors.joining("。")) + "）。そのライブラリで実行する SQL のテーブルと列は、検索と CRUD 表に出ません";
        }
    }
}
