package javasqlsearch.model;

import java.nio.file.Path;
import java.util.List;

/**
 * mapper の 1 つの文（JPA のクエリを含む）を、SQL に展開した結果。
 *
 * @param file         文を書いたファイル（mapper XML か Java のソース）
 * @param relativePath 読み込んだフォルダからの相対パス
 * @param namespace    mapper の namespace（Java では mapper インターフェースの完全な名前）
 * @param id           文の id（Java ではメソッド名）
 * @param type         SELECT / INSERT / UPDATE / DELETE
 * @param databaseId   databaseId 属性。無ければ空文字
 * @param source       どこに書いた文か
 * @param startLine    文の開始行
 * @param endLine      文の終了行
 * @param annotatedSql 動的 SQL の条件をコメントで残した SQL
 * @param plainSql     条件のコメントを除いた SQL
 * @param searchText   検索に使う、空白を 1 つにまとめた SQL
 * @param rawSource    元の記述（XML か Java のソース）
 * @param notes        展開や解析での注意（lang 属性、Provider からの推定など）
 * @param analysis     SQL の構文解析の結果
 * @param callers      文を呼び出している Java のコード（型の名前から推定したもの）
 * @param runBy        resultMap のネストした select でこの文を実行する文の完全な id（それを実行する文も含む）
 * @param variables    SQL に残った ${...} と、呼び出し元が渡している値
 * @param wrappers      MyBatis-Plus の文の呼び出し元で組み立てている Wrapper。ほかの文では空
 */
public record SqlStatement(
        Path file,
        String relativePath,
        String namespace,
        String id,
        String type,
        String databaseId,
        Source source,
        int startLine,
        int endLine,
        String annotatedSql,
        String plainSql,
        String searchText,
        String rawSource,
        List<String> notes,
        SqlAnalysis analysis,
        List<Caller> callers,
        List<String> runBy,
        List<SqlVariable> variables, List<WrapperUse> wrappers) {
    /** Wrapper を読み切れない呼び出しの注意の、書き出し。どの呼び出しかは wrappers にも入っている */
    public static final String UNREAD_WRAPPER_NOTE = "Wrapper の条件の列を読み切れない呼び出しが ";
    /** StringBuilder の中身の変え方を読み切れない文の注意の、書き出し。足したテーブルの名前が分からない */
    public static final String UNREAD_BUILDER_NOTE = "StringBuilder の中身を、位置の決まらない insert や、ほかの変数、メソッド参照、"
            + "中身の見えないメソッドなどで変えているかもしれない所があります";

    /** 文の書き方のまとまり。検索欄の下の「書き方」のボタンに、この順に並べる */
    public enum SourceGroup {
        MYBATIS("MyBatis", "mybatis"),
        JPA("JPA", "jpa"),
        SPRING_DATA_JDBC("Spring Data JDBC", "datajdbc"),
        SPRING_DATA_R2DBC("Spring Data R2DBC", "r2dbc"),
        JDBC("JDBC", "jdbc");

        private final String label;
        private final String keyword;

        SourceGroup(String label, String keyword) {
            this.label = label;
            this.keyword = keyword;
        }

        /** 画面に出す名前 */
        public String label() {
            return label;
        }

        /** 画面とサーバーのあいだで使う名前。絞り込みの条件 source: に書く値と同じ */
        public String keyword() {
            return keyword;
        }
    }

    /** 文の書き方（MyBatis の mapper XML、JPA など）。 */
    public enum Source {
        /** mapper XML */
        XML("MyBatis XML", "xml"),
        /** @Select などのアノテーション */
        ANNOTATION("MyBatis アノテーション", "annotation"),
        /** @SelectProvider などの Provider クラス */
        PROVIDER("MyBatis Provider", "provider"),
        /** JPA（Spring Data JPA の @Query、メソッドの名前から作るクエリ、名前付きクエリ） */
        JPA("JPA", "jpa"),
        /** JDBC と Spring の JdbcTemplate に渡した SQL */
        JDBC("JDBC", "jdbc"),
        /** Spring Data JDBC のリポジトリ（@Query、メソッドの名前から作るクエリ、受け継ぐメソッド） */
        SPRING_DATA_JDBC("Spring Data JDBC", "datajdbc"),
        /** Spring Data R2DBC のリポジトリ（@Query、メソッドの名前から作るクエリ、受け継ぐメソッド） */
        SPRING_DATA_R2DBC("Spring Data R2DBC", "r2dbc"),
        /** MyBatis-Plus の BaseMapper から受け継ぐメソッド（selectById など）。エンティティから SQL を推定した文 */
        MYBATIS_PLUS("MyBatis-Plus", "mybatisplus");

        private final String label;
        private final String keyword;

        Source(String label, String keyword) {
            this.label = label;
            this.keyword = keyword;
        }

        /** 画面と CSV に出す名前 */
        public String label() {
            return label;
        }

        /** 絞り込みの条件 source: に書く値（source:jpa など） */
        public String keyword() {
            return keyword;
        }

        /** MyBatis で実行する文（mapper XML、アノテーション、Provider、MyBatis-Plus が作る文） */
        public boolean mybatis() {
            return group() == SourceGroup.MYBATIS;
        }

        /** 検索欄の下の「書き方」のボタンでのまとめ方 */
        public SourceGroup group() {
            return switch (this) {
                case XML, ANNOTATION, PROVIDER, MYBATIS_PLUS -> SourceGroup.MYBATIS;
                case JPA -> SourceGroup.JPA;
                case SPRING_DATA_JDBC -> SourceGroup.SPRING_DATA_JDBC;
                case SPRING_DATA_R2DBC -> SourceGroup.SPRING_DATA_R2DBC;
                case JDBC -> SourceGroup.JDBC;
            };
        }
    }

    public String fullId() {
        return namespace == null || namespace.isEmpty() ? id : namespace + "." + id;
    }

    /** 一覧に出すテーブル名。例: users(R), orders(CU) */
    public String tables() {
        return analysis.tablesLabel();
    }
}
