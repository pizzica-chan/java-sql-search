package javasqlsearch.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文字列の形から、SQL か JPQL の文か、その一部らしいかを見分ける。構文解析はしない。画面やログの文言（Select an item from the list）
 * と見分けるために、テーブルの名前と、その前後の語まで書いたものだけにする
 */
public final class SqlShape {

    /** 文字列ではない所（変数など）の目印 */
    public static final char GAP = '\u0001';

    /** 英語の文の中の from the のような語は、テーブルの名前ではない */
    private static final String NAME = "(?!(?:the|an|this|that|these|those|your|our|their|its|each|any|here|there)\\b(?!\\.))[\\w.$#@\"`\\[\\]\\u0080-\\uFFFF" + GAP + "%{}:-]+";
    /** 語と名前の間。引用符か括弧で囲んだ名前は、空白を入れずに続けて書ける */
    private static final String SEP = "(?:\\s+|(?=[`\"\\[" + GAP + "]))";
    private static final String FROM = "\\bfrom(?:" + SEP + "|\\s*\\()[\\s(]*" + NAME;
    private static final String SELECT = "select(?=[\\s*(\"'`])(?:.*?[\\s)*\"'`\\]\\d])??" + FROM;
    /** 別名 */
    private static final String ALIAS = "(?:\\s+(?:as\\s+)?(?!(?:where|set|using|limit|order|returning|join|left|right|inner|cross|natural|full|straight_join)\\b)\\w+)?";
    private static final String JOIN = "(?:left|right|inner|cross|natural|full|join|straight_join)\\b";
    /** 条件の始まり（id = 、id in (、id is null） */
    private static final String CONDITION = "[\\w.$#`\"\\[\\]" + GAP + "]+\\s*(?:[=<>!]|\\b(?:in|like|is|not|between)\\b)";

    /** 文の始まり */
    private static final Pattern STATEMENT = Pattern.compile("(?is)^\\s*(?:/\\*.*?\\*/\\s*|--[^\\n]*\\n\\s*)*[({]*\\s*"
            + "(?:explain\\s+(?:(?:plan\\s+for|analy[sz]e|verbose|extended|format\\s*=\\s*\\w+|\\([^)]*\\))\\s+)*)?(?:"
            + SELECT
            + "|insert\\s+(?:\\w+\\s+){0,3}?(?:into|overwrite)\\s+(?:table\\s+)?" + NAME + "\\s*(?:[(" + GAP + "]|values|select|set\\b|default\\s+values|partition\\b|as\\s+\\w+\\s*\\(|$)"
            // INTO は省略できるデータベースがある
            + "|insert\\s+(?:(?:ignore|low_priority|high_priority|delayed)\\s+)*" + NAME + "\\s*(?:\\([^()]*\\)\\s*(?:values|select\\s)|values\\s*\\(|select\\s.*?\\sfrom\\s|set\\s+" + CONDITION + ")"
            + "|update\\s+" + NAME + "(?:\\s+(?:as\\s+)?\\w+)?\\s+set\\s"
            // 2 つ以上のテーブルを使う UPDATE（UPDATE a JOIN b ON ... SET、UPDATE a, b SET）
            + "|update\\s+(?:(?:only|ignore|low_priority|top\\s*\\(?\\d+\\)?)\\s+)*" + NAME + ALIAS + "\\s*(?:,|\\b" + JOIN + "|with\\s*\\().*?\\sset\\s+(?:$|" + GAP + "|" + CONDITION + ")"
            + "|update\\s+(?:only|ignore|low_priority|top\\s*\\(?\\d+\\)?)\\s+" + NAME + ALIAS + "\\s+set\\s"
            + "|update\\s+" + NAME + ALIAS + "\\s+set\\s*\\([^)]*\\)\\s*="
            + "|delete\\s+from\\s+(?:only\\s+)?" + NAME + "\\s*(?:$|;|" + GAP + "|(?:(?:as\\s+)?\\w+\\s+)?(?:where|using|limit|order\\s+by|returning|" + JOIN + "))"
            // 消すテーブルを並べる DELETE（DELETE a, b FROM a JOIN b）
            + "|delete\\s+(?:(?:low_priority|quick|ignore|top\\s*\\(?\\d+\\)?)\\s+)*" + NAME + "(?:\\.\\*)?(?:\\s*,\\s*" + NAME + "(?:\\.\\*)?)*\\s+from\\s+" + NAME + ALIAS
            + "\\s*(?:,\\s*(?!where\\b)\\w|" + GAP + "|\\b(?:where\\s+" + CONDITION + "|using\\b|" + JOIN + "))"
            + "|delete\\s+(?:top\\s*\\(?\\d+\\)?\\s+)?" + NAME + ALIAS + "\\s+where\\s+" + CONDITION
            + "|merge\\s+into\\s+" + NAME
            + "|merge\\s+" + NAME + ALIAS + "\\s+using\\s+[\\w(]"
            + "|replace\\s+into\\s+" + NAME
            + "|truncate\\s+table\\s+" + NAME
            + "|with\\s+(?:recursive\\s+)?\\w+\\s*(?:\\([^)]*\\)\\s*)?as\\s*(?:(?:not\\s+)?materialized\\s*)?\\("
            + "|(?:\\?\\s*=\\s*)?call\\s+" + NAME + "\\s*\\("
            + "|drop\\s+(?:table|view)\\s+(?:if\\s+exists\\s+)?" + NAME + "\\s*(?:$|;)"
            + "|(?:create|alter|drop)\\s+(?:(?:or|replace|global|local|temporary|temp|unlogged|unique|materialized|external)\\s+){0,4}(?:table|view|index|sequence)\\s+"
            + "(?:if\\s+(?:not\\s+)?exists\\s+)?" + NAME + "\\s*(?:[(;" + GAP + "]|(?:as|add|drop|alter|modify|rename|change|cascade|on|engine)\\b)"
            + "|lock\\s+tables?\\s+" + NAME + "\\s+(?:in|read|write)\\b"
            + "|rename\\s+table\\s+" + NAME + "\\s+to\\s"
            + "|load\\s+data\\s.*?\\sinto\\s+table\\s+" + NAME
            + "|(?:declare|begin)\\s.*?(?:" + SELECT + "|\\b(?:insert\\s+into|update|delete\\s+from)\\s+" + NAME + ").*?;\\s*end\\b"
            + "|show\\s+(?:(?:full|extended)\\s+)*(?:columns|fields|index|indexes|keys)\\s+(?:from|in)\\s+" + NAME
            + "|show\\s+create\\s+(?:table|view)\\s+" + NAME + ")");
    /** あとからつなぐ SQL の一部（" left join orders o on ..."、" from users where "） */
    private static final Pattern PART = Pattern.compile("(?is)^[\\s()" + GAP + "]*(?:"
            + "(?:(?:natural|left|right|inner|full|cross|outer)\\s+|(?<=[\\s" + GAP + "]))+join\\s+(?:fetch\\s+)?" + NAME + "(?:\\s+(?:as\\s+)?\\w+)?\\s*(?:$|on\\b|using\\b|" + GAP + "|,|where\\b|(?:left|right|inner|join|cross)\\b)"
            + "|from\\s+" + NAME + "(?:\\s+(?:as\\s+)?\\w+)?\\s*(?:,\\s*\\w+|where\\b|(?:left|right|inner|join|cross|natural)\\b|order\\s+by\\b|group\\s+by\\b)"
            + "|(?:union|intersect|except|minus)\\s+(?:all\\s+)?" + SELECT + ")");
    /** 文のどこかに書いた副問い合わせ（exists (select ...)、where id in (select ...)） */
    private static final Pattern SUBQUERY = Pattern.compile("(?is)\\(\\s*" + SELECT);
    /** テーブルの名前だけを続けるもの。英語の文言と見分けられないので、読めた SQL のテーブルかエンティティの名前のときだけ、SQL とする */
    private static final Pattern KNOWN = Pattern.compile("(?is)^[\\s(]*(?:(?:delete\\s+)?from|(?:left\\s+|inner\\s+)?join|insert\\s+into|update|truncate)\\s+(" + NAME
            + ")(?:\\s+(?:as\\s+)?\\w{1,3})?(?:\\s+set)?\\s*[),;]*\\s*$");

    /** テーブルの名前の前に書く語 */
    private static final Pattern TABLE = Pattern.compile("(?i)(?:\\b(?:from|join|into|update|table|insert|using|overwrite)[\\s(]+(?:only\\s+|if\\s+(?:not\\s+)?exists\\s+)?"
            + "|^\\s*delete\\s+(?=\\S+\\s+where\\b))(" + NAME + ")");
    /** {@link #TABLE} の後ろに来る、テーブルの名前ではない語 */
    private static final Set<String> WORDS = Set.of("select", "into", "ignore", "only", "table", "if", "overwrite", "low_priority",
            "high_priority", "delayed", "set", "values", "lateral", "unnest", "dual", "top", "where", "fetch", "exists", "not", "with");

    private SqlShape() {
    }

    /**
     * 文か、その一部らしいか
     *
     * @param sql   文字列。文字列ではない所は {@link #GAP} にしたもの
     * @param known 読めた SQL のテーブルの名前（小文字）と、エンティティの名前
     */
    public static boolean matches(String sql, Set<String> known) {
        if (STATEMENT.matcher(sql).find() || PART.matcher(sql).find() || SUBQUERY.matcher(sql).find()) {
            return true;
        }
        Matcher m = KNOWN.matcher(sql);
        if (!m.find()) {
            return false;
        }
        String first = sql.strip().toLowerCase(Locale.ROOT);
        String name = m.group(1);
        String simple = name.substring(name.lastIndexOf('.') + 1);
        // 「Update user」「Truncate log」のような画面の文言は多いので、SET まで書いたものだけにする
        boolean verb = first.startsWith("update") || first.startsWith("truncate");
        return (known.contains(simple) || known.contains(simple.toLowerCase(Locale.ROOT))) && (!verb || first.endsWith("set"));
    }

    /** 文の始まりから書いた文字列か。違えば、ほかの文字列につなぐ一部 */
    public static boolean starts(String sql) {
        return STATEMENT.matcher(sql).find();
    }

    /** テーブルの名前を書いた文字列か */
    public static boolean namesTable(String sql) {
        return TABLE.matcher(sql).find();
    }

    /** 書いてあるテーブルの名前。変数から作る名前は入れない */
    public static List<String> tables(String sql) {
        List<String> out = new ArrayList<>();
        Matcher m = TABLE.matcher(sql);
        for (int at = 0; m.find(at); at = m.start(1)) {
            String name = m.group(1);
            if (name.indexOf(GAP) < 0 && !name.contains("%") && !WORDS.contains(name.toLowerCase(Locale.ROOT)) && !out.contains(name)) {
                out.add(name);
            }
        }
        return out;
    }
}
