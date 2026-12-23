package javasqlsearch.core;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import javasqlsearch.javasrc.JavaSources;

/**
 * 設定ファイル（.properties と application.yml など）に書いた値を、{@code @Value("${app.sql.find}")} のような
 * プレースホルダーから引く。SQL やテーブルの名前を設定ファイルに書いたプロジェクトで使う。
 *
 * <p>設定ファイルやプロファイルによって値が違うときは、どれを使うかが起動のしかたで決まるので、すべての値を返す。
 * 使うのは、ソースにプレースホルダーがあるときだけなので、最初に引いたときに読む。
 */
public final class SettingValues implements Function<String, List<String>> {

    /** 1 つの文字列から作る値の数の上限。超えたら、値が分からないことにする */
    private static final int MAX_VALUES = 64;
    /** 値の中のプレースホルダーをたどる深さの上限 */
    private static final int MAX_DEPTH = 8;

    private final Path root;
    private final List<Path> files;
    private final Consumer<String> warn;
    private Map<String, Set<String>> exact;
    /** 書き方の違い（findSql、find-sql、FIND_SQL）をそろえたキーの値 */
    private final Map<String, Set<String>> relaxed = new LinkedHashMap<>();

    /** @param files 読み込んだファイル。設定ファイルでないものは使わない */
    public SettingValues(Path root, List<Path> files, Consumer<String> warn) {
        this.root = root;
        this.files = files;
        this.warn = warn;
    }

    /**
     * プレースホルダーを含む文字列の値。1 つに決まらなければ、すべての値。値の分からないプレースホルダーは、
     * そのまま残す。文字列の全体が値の分からないプレースホルダーか、SpEL の式（#{...}）なら、空のリスト
     */
    @Override
    public synchronized List<String> apply(String text) {
        if (text.contains("#{")) {
            return List.of();
        }
        List<String> values = expand(text, 0);
        return values.size() > MAX_VALUES || values.equals(List.of(text)) && text.startsWith("${") && end(text, 0) == text.length() - 1
                ? List.of() : values;
    }

    private List<String> expand(String text, int depth) {
        List<String> out = List.of("");
        int from = 0;
        while (true) {
            int start = text.indexOf("${", from);
            int end = start < 0 ? -1 : end(text, start);
            if (end < 0) {
                return append(out, List.of(text.substring(from)));
            }
            out = append(append(out, List.of(text.substring(from, start))), placeholder(text.substring(start, end + 1), depth));
            if (out.size() > MAX_VALUES) {
                return out;
            }
            from = end + 1;
        }
    }

    /** ${名前} か ${名前:既定の値} の値。分からなければ、そのまま返す */
    private List<String> placeholder(String whole, int depth) {
        String body = whole.substring(2, whole.length() - 1);
        if (depth > MAX_DEPTH) {
            return List.of(whole);
        }
        Set<String> found = new LinkedHashSet<>();
        for (String name : expand(body, depth + 1)) {
            Set<String> values = find(name.strip());
            int colon = name.indexOf(':');
            if (values == null && colon >= 0) {
                values = find(name.substring(0, colon).strip());
                if (values == null) {
                    values = Set.of(name.substring(colon + 1));
                }
            }
            if (values == null) {
                return List.of(whole);
            }
            values.forEach(v -> found.addAll(expand(v, depth + 1)));
        }
        return List.copyOf(found);
    }

    private static List<String> append(List<String> left, List<String> right) {
        List<String> out = new ArrayList<>();
        for (String l : left) {
            for (String r : right) {
                out.add(l + r);
            }
        }
        return out;
    }

    /** start の ${ に対応する } の位置。無ければ -1 */
    private static int end(String text, int start) {
        int depth = 0;
        for (int i = start; i < text.length(); i++) {
            if (text.startsWith("${", i)) {
                depth++;
                i++;
            } else if (text.charAt(i) == '}' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private Set<String> find(String name) {
        if (exact == null) {
            exact = new LinkedHashMap<>();
            List<Path> ordered = new ArrayList<>(files);
            // Spring と同じく、プロファイルの付かないファイル（application.yml）の値を先にする
            ordered.sort(Comparator.comparing(f -> f.getFileName().toString().contains("-")));
            ordered.forEach(this::load);
        }
        Set<String> values = exact.get(name);
        return values != null ? values : relaxed.get(relax(name));
    }

    private static String relax(String key) {
        return key.replaceAll("[-_\\[\\]]", "").toLowerCase(Locale.ROOT);
    }

    private void load(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        try {
            if (name.endsWith(".properties")) {
                Properties p = new Properties();
                p.load(new StringReader(JavaSources.decode(Files.readAllBytes(file))));
                p.stringPropertyNames().stream().sorted().forEach(k -> put(k, p.getProperty(k)));
            } else if (name.endsWith(".yml") || name.endsWith(".yaml")) {
                YamlFile yaml = YamlFile.read(file);
                yaml.values().forEach((k, v) -> yaml.all().getOrDefault(k, Set.of(v)).forEach(x -> put(k, x)));
                yaml.blocks().forEach((k, set) -> set.forEach(v -> put(k, v)));
            }
        } catch (IOException | IllegalArgumentException e) {
            warn.accept(root.relativize(file) + ": 設定ファイルを読めないので、@Value などで使う値が分からないことがあります: "
                    + e.getMessage());
        }
    }

    private void put(String key, String value) {
        exact.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(value);
        relaxed.computeIfAbsent(relax(key), k -> new LinkedHashSet<>()).add(value);
    }
}
