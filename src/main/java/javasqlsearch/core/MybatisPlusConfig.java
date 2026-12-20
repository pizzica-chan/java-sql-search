package javasqlsearch.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javasqlsearch.javasrc.MybatisPlusTables.ColumnNaming;
import javasqlsearch.javasrc.MybatisPlusTables.TableNaming;

/**
 * application.yml などと Spring の XML の設定ファイルから、MyBatis-Plus がエンティティからテーブル名と列の名前を作る設定
 * （mybatis-plus.global-config.db-config）を集める。値が 1 つに決まらないときは、テーブル名を推定しない
 */
final class MybatisPlusConfig {

    private static final String DB_CONFIG = "mybatisplus.globalconfig.dbconfig.";
    private static final String GLOBAL_CONFIG = "mybatisplus.globalconfig";
    /** フィールドの名前を、userName から user_name のように列の名前にするかの設定（既定は true） */
    private static final String UNDERSCORE = "mybatisplus.configuration.mapunderscoretocamelcase";
    /** 設定を設定サーバーから読むときのキー（relaxedKey の形） */
    private static final List<String> CONFIG_SERVER = List.of("spring.cloud.nacos.config.", "spring.cloud.config.uri",
            "spring.cloud.consul.config.", "apollo.meta", "apollo.bootstrap.");
    private static final Pattern CONFIG_SERVER_IMPORT = Pattern.compile("(?i)\\b(?:nacos|configserver|consul|apollo):");
    /** Spring の XML の、GlobalConfig.DbConfig の bean でテーブル名の作り方を決めるプロパティ */
    private static final Pattern XML_NAMING = Pattern.compile(
            "name\\s*=\\s*[\"'](?:tablePrefix|tableFormat|tableUnderline|schema)[\"']");

    /** テーブル名の作り方を決めるキー（db-config より後ろを relaxedKey の形にしたもの） */
    private static final Set<String> TABLE_KEYS = Set.of("tableprefix", "tableunderline", "schema", "tableformat");
    /** 列の名前と論理削除の条件を決めるキー */
    private static final Set<String> COLUMN_KEYS = Set.of("mapunderscoretocamelcase", "columnformat",
            "logicdeletefield", "logicdeletevalue", "logicnotdeletevalue");
    /** 列の名前の作り方が設定ファイルによって違うときの理由。同じなら null */
    private String columnConflict;

    /** db-config の値。キーは db-config より後ろを relaxedKey の形にしたもの（tableprefix） */
    private final Map<String, String> dbConfig = new LinkedHashMap<>();
    /**
     * テーブル名の作り方が分からない理由（分かるときは null）。設定ファイルによって値が違う（application.yml と
     * application-prod.yml など、どれを使うかは起動のしかたで決まる）、YAML を読まない書き方で書いた、設定サーバーから
     * 設定を読む、Spring の XML の設定ファイルで設定しているとき。最初に見つけた理由だけを残す
     */
    private String unknownReason;
    /** 設定ファイルを置いたフォルダ（アプリごとのフォルダ）のすべて */
    private final Set<String> configDirs = new java.util.LinkedHashSet<>();
    /** 設定サーバーから設定を読むアプリのフォルダと、そのことを書いた設定ファイル */
    private final Map<String, String> configServer = new LinkedHashMap<>();

    /** Spring はキーの - と _ と大文字小文字の違いを同じキーとして扱う */
    static String relaxedKey(String key) {
        return key.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
    }

    private void unknown(String reason) {
        if (unknownReason == null) {
            unknownReason = reason;
        }
    }

    private static String folder(String file) {
        java.nio.file.Path parent = java.nio.file.Path.of(file).getParent();
        return parent == null ? "" : parent.toString();
    }

    /** application.yml か bootstrap.yml を読んだことを受け取る。そのフォルダを 1 つのアプリの設定とみなす */
    void configFile(String file) {
        configDirs.add(folder(file));
    }

    /**
     * 設定サーバー（Nacos など）から設定を読むキーなら、そのアプリのテーブル名の作り方は分からない。
     * すべてのアプリが設定サーバーから読むときだけ、テーブル名を推定しない
     */
    void checkConfigServer(String key, String value, String file) {
        String relaxed = relaxedKey(key);
        if (CONFIG_SERVER.stream().anyMatch(relaxed::startsWith)
                || relaxed.equals("spring.config.import") && CONFIG_SERVER_IMPORT.matcher(value).find()) {
            configFile(file);
            configServer.putIfAbsent(folder(file), file);
        }
    }

    /** どのアプリも設定サーバーから設定を読むなら true */
    private boolean allFromConfigServer() {
        return !configServer.isEmpty() && configServer.keySet().containsAll(configDirs);
    }

    /**
     * 設定サーバーから設定を読むアプリと、読まないアプリがあるときの警告の文。テーブル名は読まないアプリの設定ファイルから
     * 推定するので、設定サーバーの設定が違えば、推定したテーブル名も違う。そうでなければ null
     */
    String configServerWarning() {
        if (configServer.isEmpty() || allFromConfigServer()) {
            return null;
        }
        String first = configServer.values().iterator().next();
        String more = configServer.size() > 1 ? " ほか " + (configServer.size() - 1) + " か所" : "";
        return first + more + ": 設定サーバー（Nacos など）から設定を読んでいます。MyBatis-Plus のテーブル名と列の名前は、"
                + "設定サーバーを使わないアプリの設定ファイルから推定しました。設定サーバーにある設定がそれと違えば、"
                + "推定したテーブル名と列の名前も違います";
    }

    /** 設定ファイルの値を受け取る。db-config の値がほかのファイルの値と違えば、テーブル名の作り方は分からない */
    void put(String key, String value, String file) {
        String relaxed = relaxedKey(key);
        String name;
        if (relaxed.equals(UNDERSCORE)) {
            name = "mapunderscoretocamelcase";
        } else if (relaxed.startsWith(DB_CONFIG)) {
            name = relaxed.substring(DB_CONFIG.length());
        } else {
            return;
        }
        String old = dbConfig.putIfAbsent(name, value.trim());
        if (old == null || old.equals(value.trim())) {
            return;
        }
        // id-type のように、テーブルと列の名前に関係しないキーの値は違ってもよい
        if (TABLE_KEYS.contains(name)) {
            unknown("設定ファイルによって " + key + " の値が違います: " + file);
        } else if (COLUMN_KEYS.contains(name) && columnConflict == null) {
            columnConflict = "設定ファイルによって " + key + " の値が違います: " + file;
        }
    }

    /**
     * YAML の、1 つのファイルの中で値が違うキーか、読まない書き方（{ } など）で書いたキーを受け取る。
     * MyBatis-Plus のテーブル名の作り方の設定のキーなら、テーブル名の作り方は分からない。
     * map-underscore-to-camel-case のキーなら、列の名前の作り方は分からない
     */
    void unreadYamlKey(String key, String file) {
        String relaxed = relaxedKey(key);
        // ファイルの一番上の「<<: *base」は、取り込んだマップのキーがどのキーにもなりうる
        boolean any = relaxed.equals("<<");
        if (any || relaxed.startsWith(GLOBAL_CONFIG) || GLOBAL_CONFIG.startsWith(relaxed + ".")) {
            unknown("テーブル名の作り方の設定（" + key + "）の値が 1 つに決まらないか、読まない書き方です: " + file);
        }
        if ((any || relaxed.equals(UNDERSCORE) || UNDERSCORE.startsWith(relaxed + "."))
                && columnConflict == null) {
            columnConflict = "列の名前の作り方の設定（" + key + "）の値が 1 つに決まらないか、読まない書き方です: " + file;
        }
    }

    /** Spring の XML の設定ファイルを調べる。GlobalConfig.DbConfig の bean でテーブル名の作り方を設定していれば、分からない */
    void checkSpringXml(String text, String location) {
        if (text.contains("com.baomidou") && XML_NAMING.matcher(text).find()) {
            unknown("Spring の XML でテーブル名の作り方を設定しています: " + location);
        }
    }

    /**
     * テーブル名の作り方の設定。table-format を書いたとき、値に ${...} を書いたときと、ほかの理由で分からないときは、
     * テーブル名を推定できないものとする
     */
    TableNaming naming() {
        String prefix = dbConfig.getOrDefault("tableprefix", "");
        String underline = dbConfig.getOrDefault("tableunderline", "true");
        String schema = dbConfig.getOrDefault("schema", "");
        String columnUnderline = dbConfig.getOrDefault("mapunderscoretocamelcase", "true");
        String logicField = dbConfig.getOrDefault("logicdeletefield", "");
        String logicDelete = dbConfig.getOrDefault("logicdeletevalue", "1");
        String logicNotDelete = dbConfig.getOrDefault("logicnotdeletevalue", "0");
        String reason = unknownReason != null ? unknownReason
                : allFromConfigServer() ? "設定サーバー（Nacos など）から設定を読んでいるので、テーブル名の作り方の設定が"
                + "分かりません: " + configServer.values().iterator().next()
                : dbConfig.containsKey("tableformat") ? "db-config の table-format を設定しています"
                : (prefix + underline + schema).contains("${") ? "db-config の値に ${...} を書いています"
                : null;
        // 列の名前の作り方が分からないときは、列を推定しない（テーブル名は推定する）
        String columnReason = columnConflict != null ? columnConflict
                : dbConfig.containsKey("columnformat") ? "db-config の column-format を設定しています"
                : (columnUnderline + logicField + logicDelete + logicNotDelete).contains("${")
                ? "列の名前か論理削除の設定の値に ${...} を書いています" : null;
        return new TableNaming(ConfigProperties.unquote(prefix), !underline.equalsIgnoreCase("false"),
                ConfigProperties.unquote(schema), reason,
                new ColumnNaming(!ConfigProperties.unquote(columnUnderline).equalsIgnoreCase("false"),
                        ConfigProperties.unquote(logicField), ConfigProperties.unquote(logicDelete),
                        ConfigProperties.unquote(logicNotDelete), columnReason));
    }
}
