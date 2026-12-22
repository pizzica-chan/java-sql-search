package javasqlsearch.javasrc;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * データベースを使うが、このツールが SQL を読まないライブラリ。import で見分けて、使っているファイルがあることを警告に出す。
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

    private static final Pattern IMPORT = Pattern.compile("(?m)(?:^|(?<=;))[ \\t]*import\\s+(?:static\\s+)?([\\w.]+(?:\\*)?;)");

    private final String label;
    private final List<String> prefixes;

    UnreadLibrary(String label, String... prefixes) {
        this.label = label;
        // Spring Batch 6 で、パッケージの名前が変わった
        this.prefixes = Stream.of(prefixes).flatMap(p -> Stream.of(p, p.replace(".batch.item.", ".batch.infrastructure.item.")))
                .distinct().toList();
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
            List<String> imports = IMPORT.matcher(text).results().map(m -> m.group(1)).toList();
            for (UnreadLibrary l : values()) {
                if (l.usedIn(text, imports)) {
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
