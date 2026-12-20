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
    /** YAML の「キー: 値」。キーは引用符で囲んでもよい */
    private static final Pattern YAML_ENTRY = Pattern.compile(
            "(\"[^\"]*\"|'[^']*'|[^:\\s][^:]*?)\\s*:(?:\\s+(.*))?");

    private final Map<String, String> values = new LinkedHashMap<>();
    /** Spring で渡した値。mybatis-config.xml の値より優先する */
    private final Map<String, String> spring = new LinkedHashMap<>();
    /** MyBatis-Plus のテーブル名の作り方の設定 */
    private final MybatisPlusConfig mybatisPlus = new MybatisPlusConfig();
    /** YAML の、1 つのファイルの中で値が違うキーと、読まない書き方（{ }、| など）で書いたキー（loadYaml で集める） */
    private final java.util.Set<String> yamlUnread = new java.util.LinkedHashSet<>();
    /** YAML の 1 つのファイルの中で、--- で区切ったプロファイルごとに値が違うキーの、すべての値（loadYaml で集める） */
    private final Map<String, java.util.Set<String>> yamlValues = new LinkedHashMap<>();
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
                yamlUnread.clear();
                yamlValues.clear();
                loaded = loadYaml(file);
                all = new LinkedHashMap<>(yamlValues);
                // 1 つのファイルの中で値が違う（--- で区切ったプロファイルごとの値）か、読まない書き方（{ } など）で書いた
                for (String unread : yamlUnread) {
                    // 「<<: *base」（ほかのマップを取り込むキー）は、取り込む先のキーの値を読まなかったことにする
                    String key = unread.endsWith(".<<") ? unread.substring(0, unread.length() - 3) : unread;
                    mybatisPlus.unreadYamlKey(key, root.relativize(file).toString());
                    if (!bootstrap && !yamlValues.containsKey(key) && isSpringKey(key)) {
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

    /**
     * YAML のファイルを、Spring と同じ「a.b.c」の形のキーにして読む。入れ子のマップと、1 行に書いた値だけを読む。
     * リストの項目、複数行の値（| や &gt;）、{ } や [ ] で書いた値は読まない
     */
    private Map<String, String> loadYaml(Path file) {
        Map<String, String> out = new LinkedHashMap<>();
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException | java.io.UncheckedIOException e) {
            warn.accept(root.relativize(file) + ": YAML のファイルを読めません: " + e.getMessage());
            return out;
        }
        Deque<int[]> indents = new ArrayDeque<>();
        Deque<String> keys = new ArrayDeque<>();
        int skipDeeperThan = -1;
        for (String raw : lines) {
            String line = stripYamlComment(raw);
            if (line.isBlank()) {
                continue;
            }
            int indent = line.length() - line.stripLeading().length();
            String body = line.strip();
            if (indent == 0 && (body.equals("---") || body.equals("..."))) {
                indents.clear();
                keys.clear();
                skipDeeperThan = -1;
                continue;
            }
            if (skipDeeperThan >= 0) {
                if (indent > skipDeeperThan) {
                    continue;
                }
                skipDeeperThan = -1;
            }
            while (!indents.isEmpty() && indents.peek()[0] >= indent) {
                indents.pop();
                keys.pop();
            }
            if (body.startsWith("- ") || body.equals("-")) {
                skipDeeperThan = indent;
                continue;
            }
            Matcher m = YAML_ENTRY.matcher(body);
            if (!m.matches()) {
                continue;
            }
            String key = unquote(m.group(1).strip());
            String value = m.group(2) == null ? "" : m.group(2).strip();
            String full = keys.isEmpty() ? key : keys.peek() + "." + key;
            if (value.isEmpty() || value.matches("&\\S+")) {
                // 「mybatis: &base」のように、アンカーだけを付けたキーも、次の行からの入れ子のマップとして読む
                indents.push(new int[] {indent});
                keys.push(full);
            } else if (value.startsWith("|") || value.startsWith(">")) {
                skipDeeperThan = indent;
                yamlUnread.add(full);
            } else if (!value.startsWith("{") && !value.startsWith("[") && !value.startsWith("&")
                    && !value.startsWith("*")) {
                String old = out.putIfAbsent(full, unquote(value));
                if (old != null && !old.equals(unquote(value))) {
                    yamlUnread.add(full);
                    yamlValues.computeIfAbsent(full, k -> new java.util.LinkedHashSet<>(List.of(old)))
                            .add(unquote(value));
                }
            } else {
                yamlUnread.add(full);
            }
        }
        return out;
    }

    /** 行の # から後ろ（コメント）を除く。引用符の中の # は残す */
    private static String stripYamlComment(String line) {
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '#' && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                return line.substring(0, i);
            }
        }
        return line;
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
