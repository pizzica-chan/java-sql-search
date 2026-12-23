package javasqlsearch.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javasqlsearch.xml.XNode;

/**
 * mapper の ${...} を置き換える値を集める。
 *
 * <p>MyBatis は mybatis-config.xml の properties 要素の値で、mapper の ${...} を置き換える。
 * properties 要素は子の property 要素を読んだあとに、resource か url で指定したファイルを読む（同じ名前ならファイルの値が勝つ）。
 * Spring で渡した値（Spring Boot の application.properties と application.yml の mybatis.configuration-properties.*、
 * Spring の XML の設定ファイルの SqlSessionFactoryBean の configurationProperties）も読み、mybatis-config.xml の値より優先する。
 */
final class ConfigProperties {

    /**
     * mybatis.configuration-properties.名前。Spring はキーの書き方の違い（configurationProperties、
     * configuration_properties、[名前] の括弧）を同じキーとして扱う
     */
    private static final Pattern SPRING_KEY = Pattern.compile(
            "(?i)mybatis\\.configuration[-_]?properties(?:\\.\\[(.+)\\]|\\.(.+)|\\[(.+)\\])");
    private final Map<String, String> values = new LinkedHashMap<>();
    /** Spring で渡した値。mybatis-config.xml の値より優先する */
    private final Map<String, String> spring = new LinkedHashMap<>();
    /** MyBatis-Plus のテーブル名の作り方の設定 */
    private final MybatisPlusConfig mybatisPlus = new MybatisPlusConfig();
    /**
     * Spring で渡した値のうち、設定ファイルやプロファイルによって値が違うものの、ほかの値。
     * どれを使うかは起動のしかた（有効にするプロファイル）で決まるので、{@link #values()} の値とは別に持つ
     */
    private final Map<String, List<String>> alternatives = new LinkedHashMap<>();
    private final List<Path> propertyFiles;
    private final Path root;
    private final Consumer<String> warn;

    ConfigProperties(Path root, List<Path> propertyFiles, Consumer<String> warn) {
        this.root = root;
        this.propertyFiles = propertyFiles;
        this.warn = warn;
    }

    Map<String, String> values() {
        return values;
    }

    /**
     * 設定ファイルやプロファイルによって値が違う ${...} の、{@link #values()} に入れたもののほかの値。
     * ${...} にこれらの値を入れた SQL も構文解析して、そのテーブルと列を文に含める
     */
    Map<String, List<String>> alternatives() {
        return alternatives;
    }

    /** application.yml などと Spring の XML から読んだ、MyBatis-Plus がエンティティからテーブル名を作る設定 */
    javasqlsearch.javasrc.MybatisPlusTables.TableNaming mybatisPlusNaming() {
        return mybatisPlus.naming();
    }

    /** 設定サーバーから設定を読むアプリと読まないアプリがあるときの、MyBatis-Plus のテーブル名の警告。無ければ null */
    String mybatisPlusConfigServerWarning() {
        return mybatisPlus.configServerWarning();
    }

    /** mybatis-config.xml の configuration 要素から properties を読む。 */
    void readConfiguration(XNode configuration, String location) {
        for (XNode properties : configuration.childElements("properties")) {
            for (XNode p : properties.childElements("property")) {
                if (p.attr("name") != null) {
                    values.put(p.attr("name"), p.attr("value") == null ? "" : p.attr("value"));
                }
            }
            String resource = properties.attr("resource");
            String url = properties.attr("url");
            String target = resource != null ? resource : url;
            if (target == null || target.isBlank()) {
                continue;
            }
            List<Path> files = findPropertyFiles(target);
            if (files.isEmpty()) {
                warn.accept(location + ": properties のファイルがフォルダの中に見つかりません: " + target);
                continue;
            }
            Properties loaded = load(files.get(0));
            if (loaded == null) {
                continue;
            }
            for (String name : loaded.stringPropertyNames()) {
                values.put(name, loaded.getProperty(name));
            }
            if (files.size() > 1) {
                // 別のモジュールに同じ名前のファイルがある。どれを使うかは実行するときのクラスパスで決まるので、
                // ほかのファイルの違う値も ${...} の候補にする
                List<String> differs = new ArrayList<>();
                for (Path other : files.subList(1, files.size())) {
                    Properties p = load(other);
                    if (p == null) {
                        continue;
                    }
                    for (String name : p.stringPropertyNames()) {
                        String v = p.getProperty(name);
                        if (!loaded.containsKey(name)) {
                            // 先頭のファイルに無いキーはほかのファイルの値を使う
                            if (values.putIfAbsent(name, v) != null && !values.get(name).equals(v)) {
                                List<String> list = alternatives.computeIfAbsent(name, k -> new ArrayList<>());
                                if (!list.contains(v)) {
                                    list.add(v);
                                }
                            }
                            if (!differs.contains(name)) {
                                differs.add(name);
                            }
                        } else if (!v.equals(loaded.getProperty(name))) {
                            List<String> list = alternatives.computeIfAbsent(name, k -> new ArrayList<>());
                            if (!list.contains(v)) {
                                list.add(v);
                            }
                            if (!differs.contains(name)) {
                                differs.add(name);
                            }
                        }
                    }
                }
                warn.accept(location + ": properties のファイル " + target + " に当てはまるファイルが " + files.size()
                        + " 個あります（" + files.stream().map(f -> root.relativize(f).toString().replace('\\', '/'))
                                .collect(java.util.stream.Collectors.joining("、"))
                        + "）。どれを使うかは実行するときのクラスパスで決まるので、先頭のファイルの値を使いました"
                        + (differs.isEmpty() ? "（ほかのファイルとの値の違いはありません）。"
                                : "。値が違うか、先頭のファイルに無い " + String.join("、", differs)
                                        + " は、ほかのファイルの値を入れた SQL のテーブルと列も、検索と表に含めます。"));
            }
        }
    }

    /** Spring の XML の設定ファイルで、SqlSessionFactoryBean の configurationProperties に書いた値を読む。 */
    void readSpringXml(byte[] bytes, String location) {
        SpringXmlBeans.sessionFactoryProperties(bytes).forEach(spring::putIfAbsent);
        mybatisPlus.checkSpringXml(MapperScanner.decode(bytes), location);
    }

    /**
     * Spring Boot の application*.properties と application*.yml から mybatis.configuration-properties.* を読み、
     * Spring で渡した値を mybatis-config.xml の値に重ねる。MyBatis は Spring から渡した値を、mybatis-config.xml の
     * properties 要素の値より優先する。MyBatis-Plus のテーブル名の作り方の設定も読み、bootstrap*.yml からは
     * 設定サーバーを使うかだけを見る。最後に 1 回だけ呼ぶ
     */
    void readSpringBoot() {
        // Spring と同じく、プロファイルの付かないファイル（application.yml）の値を先に読み、
        // プロファイルのファイル（application-prod.yml）の値はほかの値として扱う
        List<Path> ordered = new java.util.ArrayList<>(propertyFiles);
        ordered.sort(java.util.Comparator.comparing(f -> f.getFileName().toString().contains("-")));
        Map<String, java.util.Set<String>> springValues = new LinkedHashMap<>();
        Map<String, java.util.Set<String>> springFiles = new LinkedHashMap<>();
        for (Path file : ordered) {
            String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            boolean bootstrap = name.startsWith("bootstrap");
            if (!name.startsWith("application") && !bootstrap) {
                continue;
            }
            Map<String, String> loaded;
            Map<String, java.util.Set<String>> all = Map.of();
            if (name.endsWith(".yml") || name.endsWith(".yaml")) {
                YamlFile yaml;
                try {
                    yaml = YamlFile.read(file);
                } catch (IOException e) {
                    warn.accept(root.relativize(file) + ": YAML のファイルを読めません: " + e.getMessage());
                    yaml = new YamlFile(Map.of(), Map.of(), Map.of(), java.util.Set.of());
                }
                loaded = yaml.values();
                all = yaml.all();
                // 1 つのファイルの中で値が違う（--- で区切ったプロファイルごとの値）か、読まない書き方（{ } など）で書いた
                for (String unread : yaml.unread()) {
                    // 「<<: *base」（ほかのマップを取り込むキー）は、取り込む先のキーの値を読まなかったことにする
                    String key = unread.endsWith(".<<") ? unread.substring(0, unread.length() - 3) : unread;
                    mybatisPlus.unreadYamlKey(key, root.relativize(file).toString());
                    if (!bootstrap && !all.containsKey(key) && isSpringKey(key)) {
                        warn.accept(root.relativize(file) + ": " + key + " を読まない書き方（{ }、[ ]、|、アンカーなど）で"
                                + "書いています。その値を ${...} に入れていないので、値のテーブルと列は検索と表に入りません");
                    }
                }
            } else {
                Properties p = load(file);
                loaded = new LinkedHashMap<>();
                if (p != null) {
                    p.stringPropertyNames().forEach(k -> loaded.put(k, p.getProperty(k)));
                }
            }
            String relative = root.relativize(file).toString();
            mybatisPlus.configFile(relative);
            loaded.forEach((key, value) -> mybatisPlus.checkConfigServer(key, value, relative));
            if (bootstrap) {
                // bootstrap.yml は設定サーバーを使うかを見るだけにする
                continue;
            }
            Map<String, java.util.Set<String>> fileValues = all;
            loaded.forEach((key, value) -> {
                mybatisPlus.put(key, value, relative);
                Matcher m = SPRING_KEY.matcher(key);
                if (m.matches()) {
                    String name2 = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
                    spring.putIfAbsent(name2, value);
                    springValues.computeIfAbsent(name2, k -> new java.util.LinkedHashSet<>())
                            .addAll(fileValues.getOrDefault(key, java.util.Set.of(value)));
                    springFiles.computeIfAbsent(name2, k -> new java.util.LinkedHashSet<>()).add(relative);
                }
            });
        }
        values.putAll(spring);
        // Spring で渡した値は mybatis-config.xml の properties のファイルの値より優先するので、そのファイルのほかの値は使わない
        alternatives.keySet().removeAll(spring.keySet());
        // 設定ファイルやプロファイルによって値が違うときは、どの値を使うかが起動のしかたで決まる。
        // 最初の値を ${...} に入れ、ほかの値を入れた SQL も構文解析するので、そのことを警告に出す
        springValues.forEach((key, set) -> {
            if (set.size() < 2) {
                return;
            }
            List<String> others = set.stream().filter(v -> !v.equals(spring.get(key))).toList();
            alternatives.put(key, others);
            warn.accept(String.join("、", springFiles.get(key)) + ": mybatis.configuration-properties." + key
                    + " の値が設定ファイルかプロファイルによって違います（" + String.join("、", set)
                    + "）。どの値を使うかは起動のしかたで決まるので、${" + key + "} には " + spring.get(key)
                    + " を入れて表示し、ほかの値を入れた SQL のテーブルと列も、検索と表に含めます。"
                    + "SQL の文字の検索ではほかの値は探しません");
        });
    }

    /**
     * mybatis.configuration-properties の値を書いたキーか。その祖先の mybatis も含める（mybatis: { ... } のように、
     * 祖先のキーを読まない書き方で書くと、その中の値も読まないため）
     */
    private static boolean isSpringKey(String key) {
        return SPRING_KEY.matcher(key).matches() || key.equalsIgnoreCase("mybatis")
                || key.toLowerCase(Locale.ROOT).replace("_", "-").replace("configurationproperties",
                        "configuration-properties").equals("mybatis.configuration-properties");
    }

    static String unquote(String s) {
        if (s.length() >= 2 && s.charAt(0) == '\'' && s.charAt(s.length() - 1) == '\'') {
            return s.substring(1, s.length() - 1).replace("''", "'");
        }
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            return s.substring(1, s.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return s;
    }

    /**
     * resource（クラスパスの中の位置）や url で指定したファイルを、読み込むフォルダの中から探す。
     * 実行時のクラスパスは分からないので、パスの末尾が一致するファイルをすべて返す。
     * 末尾が一致するファイルが無ければ、ファイル名が同じファイルをすべて返す
     */
    private List<Path> findPropertyFiles(String target) {
        String normalized = target.replace('\\', '/');
        for (String prefix : List.of("classpath:", "file:")) {
            if (normalized.startsWith(prefix)) {
                normalized = normalized.substring(prefix.length());
            }
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        int slash = normalized.lastIndexOf('/');
        String fileName = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        List<Path> exact = new ArrayList<>();
        List<Path> sameName = new ArrayList<>();
        for (Path f : propertyFiles) {
            String rel = root.relativize(f).toString().replace('\\', '/');
            if (rel.equals(normalized) || rel.endsWith("/" + normalized)) {
                exact.add(f);
            } else if (f.getFileName().toString().equals(fileName)) {
                sameName.add(f);
            }
        }
        return exact.isEmpty() ? sameName : exact;
    }

    private Properties load(Path file) {
        try {
            Properties p = new Properties();
            // MyBatis と同じく、InputStream から読む（ISO-8859-1 と \\uXXXX の書き方）
            p.load(new ByteArrayInputStream(Files.readAllBytes(file)));
            return p;
        } catch (IOException | IllegalArgumentException e) {
            warn.accept(root.relativize(file) + ": properties のファイルを読めません: " + e.getMessage());
            return null;
        }
    }
}
