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
    private static final String NAME = "(?!(?:the|an|this|that|these|those|your|our|their|its|each|any|here|there|where|limit|order|group|having|union|fetch|offset)\\b(?!\\.))[\\w.$#@\"`\\[\\]\\u0080-\\uFFFF" + GAP + "%{}:-]+";
    /** 語と名前の間。引用符か括弧で囲んだ名前は、空白を入れずに続けて書ける */
    private static final String SEP = "(?:\\s+|(?=[`\"\\[" + GAP + "]))";
    private static final String FROM = "\\bfrom(?:" + SEP + "|\\s*\\()[\\s(]*" + NAME;
    private static final String SELECT = "select(?=[\\s*(\"'`])(?:.*?[\\s)*\"'`\\]\\d])??" + FROM;
    /** 別名 */
    private static final String ALIAS = "(?:\\s+(?:as\\s+)?(?!(?:where|set|using|limit|order|returning|join|left|right|inner|cross|natural|full|straight_join)\\b)\\w+)?";
    private static final String JOIN = "(?:left|right|inner|cross|natural|full|join|straight_join)\\b";
    /** 条件の始まり（id = 、id in (、id is null） */
    private static final String CONDITION = "[\\w.$#`\"\\[\\]" + GAP + "]+\\s*(?:[=<>!]|\\b(?:in|like|is|not|between)\\b)";

    /** 列に値を入れるか、値と比べる式（name = ?、u.id = :id、status in (、name = '...） */
    private static final String VALUE = "[\\w.$#`\"\\[\\]]+\\s*(?:(?:=|<>|!=|[<>]=?)\\s*(?:\\?|:\\w|'|#\\{|" + GAP + "|\\d+\\b)|(?:not\\s+)?in\\s*\\(|(?:not\\s+)?like\\s+['?:]|is\\s+(?:not\\s+)?null\\b)[^,]*?";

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
            + "|replace\\s+(?:(?:low_priority|delayed)\\s+)?into\\s+" + NAME
            + "|(?:replace\\s+(?:(?:low_priority|delayed)\\s+)?|upsert\\s+into\\s+)" + NAME + "\\s*(?:\\([^()]*\\)\\s*(?:values|select\\s)|values\\s*\\(|select\\s.*?\\sfrom\\s|set\\s+" + CONDITION + ")"
            + "|truncate\\s+table\\s+" + NAME
            + "|with\\s+(?:recursive\\s+)?\\w+\\s*(?:\\([^)]*\\)\\s*)?as\\s*(?:(?:not\\s+)?materialized\\s*)?\\("
            + "|(?:\\?\\s*=\\s*)?call\\s+" + NAME + "\\s*\\("
            + "|drop\\s+(?:table|view)\\s+(?:if\\s+exists\\s+)?" + NAME + "\\s*(?:$|;)"
            + "|(?:create|alter|drop)\\s+(?:(?:or|replace|global|local|temporary|temp|unlogged|unique|materialized|external)\\s+){0,4}(?:table|view|index|sequence)\\s+(?:concurrently\\s+)?(?:only\\s+)?"
            + "(?:if\\s+(?:not\\s+)?exists\\s+)?" + NAME + "\\s*(?:[(;" + GAP + "]|(?:as|add|drop|alter|modify|rename|change|cascade|on|engine)\\b)"
            + "|create\\s+(?:or\\s+replace\\s+)?trigger\\s+" + NAME + "\\s+(?:before|after|instead\\s+of)\\s.*?\\son\\s+" + NAME
            + "|drop\\s+(?:trigger|index|policy|rule)\\s+(?:if\\s+exists\\s+)?" + NAME + "\\s+on\\s+" + NAME + "\\s*(?:$|;|cascade)"
            + "|comment\\s+on\\s+(?:table|column|view|materialized\\s+view|index|sequence)\\s+" + NAME + "\\s+is\\s+(?:'|null\\b|\\?|" + GAP + ")"
            + "|(?:grant|revoke)\\s+(?:all|select|insert|update|delete|references|truncate|trigger|alter|index)\\b.*?\\son\\s+(?:table\\s+)?" + NAME + "\\s*(?:,.*)?\\s(?:to|from)\\s"
            + "|(?:grant|revoke)\\s+[\\w\\s,()]+?\\son\\s+(?:all\\s+(?:tables|sequences|functions)\\s+in\\s+schema|database|schema|sequence|function|procedure|tablespace|directory|type)\\s+" + NAME + "\\s*(?:\\([^()]*\\)\\s*)?(?:,.*)?\\s(?:to|from)\\s"
            + "|reindex\\s+(?:\\([^()]*\\)\\s*)?(?:index|table|schema|database|system)\\s+(?:concurrently\\s+)?" + NAME + "\\s*(?:$|;)"
            + "|truncate\\s+(?:table\\s+)?only\\s+" + NAME
            + "|prepare\\s+(?:" + NAME + "|" + GAP + ")\\s*(?:\\([^()]*\\)\\s*)?(?:from|as)\\s*(?:'|@|\\?|" + GAP + "|(?:select|insert|update|delete|with|values)\\b)"
            + "|exec(?:ute)?\\s+(?:@\\w+\\s*=\\s*)?" + NAME + "\\s+(?:n?'|@\\w+|\\?|:\\w|" + GAP + "|\\d+\\s*(?:,|$))"
            + "|exec(?:ute)?\\s*\\(\\s*n?'"
            + "|unload\\s*\\(\\s*'?\\s*select\\b|update\\s+statistics\\s+" + NAME + "|msck\\s+repair\\s+table\\s+" + NAME
            + "|alter\\s+(?:index|sequence|view|trigger)\\s+" + NAME + "\\s+(?:rebuild|compile|disable|enable|restart|increment|owner|coalesce)\\b"
            + "|copy\\s+" + NAME + "\\s*(?:\\([^()]*\\)\\s*)?(?:from|to)\\s+(?:stdin|stdout|program\\b|'|\\?|" + GAP + ")"
            + "|refresh\\s+materialized\\s+view\\s+(?:concurrently\\s+)?" + NAME
            + "|flashback\\s+table\\s+" + NAME + "\\s+to\\s"
            + "|set\\s+identity_insert\\s+" + NAME + "\\s+(?:on|off)\\b"
            + "|dbcc\\s+\\w+\\s*\\(\\s*n?'"
            + "|pragma\\s+(?:\\w+\\.)?(?:table_info|table_xinfo|index_list|foreign_key_list|foreign_key_check)\\s*[(=]"
            + "|handler\\s+" + NAME + "\\s+(?:open|read|close)\\b"
            + "|values\\s*(?:row\\s*)?\\(.*\\)\\s*union\\s+(?:all\\s+)?" + SELECT
            + "|lock\\s+tables?\\s+" + NAME + "\\s+(?:in|read|write)\\b"
            + "|rename\\s+table\\s+" + NAME + "\\s+to\\s"
            + "|load\\s+data\\s.*?\\sinto\\s+table\\s+" + NAME
            + "|(?:declare|begin)\\s.*?(?:" + SELECT + "|\\b(?:insert\\s+into|update|delete\\s+from)\\s+" + NAME + ").*?;\\s*end\\b"
            + "|show\\s+(?:(?:full|extended)\\s+)*(?:columns|fields|index|indexes|keys)\\s+(?:from|in)\\s+" + NAME
            + "|show\\s+create\\s+(?:table|view)\\s+" + NAME + ")");
    /** あとからつなぐ SQL の一部（" left join orders o on ..."、" from users where "） */
    private static final Pattern PART = Pattern.compile("(?is)^[\\s()" + GAP + "]*(?:"
            + "(?:(?:natural|left|right|inner|full|cross|outer)\\s+|(?<=[\\s" + GAP + "])|^(?=join\\s+" + NAME + "\\s+(?:(?:as\\s+)?\\w+\\s+)?(?:on|using)\\b))+join\\s+(?:fetch\\s+)?" + NAME + "(?:\\s+(?:as\\s+)?\\w+)?\\s*(?:$|on\\b|using\\b|" + GAP + "|,|where\\b|(?:left|right|inner|join|cross)\\b)"
            + "|from\\s+" + NAME + "(?:\\s+(?:as\\s+)?\\w+)?\\s*(?:,\\s*\\w+|where\\b|(?:left|right|inner|join|cross|natural)\\b|order\\s+by\\b|group\\s+by\\b)"
            + "|straight_join\\s+" + NAME
            + "|,\\s*" + NAME + "(?:\\s+(?:as\\s+)?\\w+)?\\s+where\\s+" + CONDITION
            + "|into\\s+" + NAME + "\\s*\\([^()]*\\)\\s*(?:values|select)\\b"
            + "|set\\s+" + VALUE + "(?:\\s*,\\s*" + VALUE + ")*\\s*(?:where\\b|,?\\s*$)"
            + "|(?:where|and|or|having)\\s+" + VALUE
            + "|values\\s*\\(\\s*(?:\\?|:\\w|" + GAP + ")"
            + "|order\\s+by\\s+[\\w.]+\\s+(?:asc|desc)\\s*(?:,|$)"
            // 画面の文言の「Group by name」と見分けるため、前の文字列につなぐ空白から始まるものだけにする
            + "|(?<=^\\s{1,20})(?:group|order)\\s+by\\s+[\\w.]+(?:\\s*,\\s*[\\w.]+)*\\s*$"
            + "|on\\s+(?:duplicate\\s+key\\s+update|conflict\\s*(?:\\(|do\\b|on\\b))"
            + "|(?:union|intersect|except|minus)\\s+(?:all\\s+)?" + SELECT + ")");
    /** 文のどこかに書いた副問い合わせ（exists (select ...)、where id in (select ...)） */
    private static final Pattern SUBQUERY = Pattern.compile("(?is)\\(\\s*" + SELECT);
    /**
     * 語とテーブルの名前だけの、手入れなどの文（analyze table users、desc users、truncate users）。「Check table settings」のような
     * 文言と見分けられないので、名前が分かっているか、SQL を渡す所に書いたか、users_log のような名前のときだけ SQL とする
     */
    private static final Pattern COMMAND = Pattern.compile("(?is)^\\s*(?:/\\*.*?\\*/\\s*)*(?:"
            + "(?:analy[sz]e|optimize|check|checksum|repair|flush|lock|reindex|purge|drop|truncate)\\s+(?:(?:local|no_write_to_binlog|temporary)\\s+)?(?:tables?|view|index|sequence)\\s+(?:concurrently\\s+|if\\s+exists\\s+|only\\s+)?"
            + "|(?:create|alter)\\s+(?:sequence|synonym)\\s+(?:\\w+\\s+for\\s+)?"
            + "|(?:analy[sz]e|vacuum)\\s+(?:(?:full|freeze|verbose|analy[sz]e)\\s+|\\([^)]*\\)\\s*)*"
            + "|(?:desc|describe|explain|truncate|cluster|table|delete|exec|execute|lock)\\s+"
            + "|(?:select|values)\\s+(?:nextval|currval)\\s*(?:\\(\\s*'|for\\s+)|begin\\s+(?=[\\w.]+\\s*\\())"
            + "(" + NAME + ")(.*)$");
    /** {@link #COMMAND} の名前の後ろに書けるもの */
    private static final Pattern COMMAND_END = Pattern.compile("(?is)\\s*(?:\\(.*|'.*|;.*|,.*|(?:purge|compute|estimate|extended|quick|fast|medium|cascade|restrict|restart|start|increment|in"
            + "|read|write|partition|with|using|continue|as|minvalue|maxvalue|validate)\\b.*|@?\\w+\\s*=.*|[?:'\\d].*|)");
    /** 「Delete Users」のような、画面の文言の書き出し。SQL は delete か DELETE と書く */
    private static final Pattern TITLE = Pattern.compile("^\\s*[A-Z][a-z]");
    /** users_log や "users" のように、ふつうの文言には書かない形の名前 */
    private static final Pattern NAME_LIKE = Pattern.compile("(?s).*(?:[_$`\"\\[" + GAP + "]|\\w\\.\\w).*");

    /** テーブルの名前だけを続けるもの。英語の文言と見分けられないので、読めた SQL のテーブルかエンティティの名前のときだけ、SQL とする */
    private static final Pattern KNOWN = Pattern.compile("(?is)^[\\s(]*(?:(?:delete\\s+)?from|(?:left\\s+|inner\\s+)?join|insert\\s+into|update|truncate)\\s+(" + NAME
            + ")(?:\\s+(?:as\\s+)?\\w{1,3})?(?:\\s+set)?\\s*[),;]*\\s*$");

    /** テーブルの名前の前に書く語 */
    private static final Pattern TABLE = Pattern.compile("(?i)(?:\\b(?:from|join|into|references|(?<!\\bkey )update|tables?|insert|using|overwrite|view|sequence|straight_join)[\\s(]+(?:only\\s+|low_priority\\s+|concurrently\\s+|if\\s+(?:not\\s+)?exists\\s+)?"
            + "|^\\s*(?:delete\\s+(?=\\S+\\s*(?:$|;|\\s(?:\\w+\\s+)?where\\b))|(?:desc|describe|explain|truncate|cluster|replace|copy|handler|merge|exec|execute|call|(?:analy[sz]e|vacuum)(?:\\s+(?:full|freeze|verbose|analy[sz]e))*)\\s+)"
            + "|^[\\s{?=]*call\\s+|^\\s*,\\s*|\\bidentity_insert\\s+|\\bdbcc\\s+\\w+\\s*\\(\\s*n?'|\\btable_x?info\\s*[(=]\\s*'?|\\bcomment\\s+on\\s+column\\s+"
            + "|^\\s*(?:grant|revoke|create|drop)\\b.*?\\son\\s+(?:table\\s+)?)(" + NAME + ")");
    /** {@link #TABLE} の後ろに来る、テーブルの名前ではない語 */
    private static final Set<String> WORDS = Set.of("select", "from", "into", "ignore", "only", "table", "if", "overwrite", "low_priority",
            "high_priority", "delayed", "set", "values", "lateral", "unnest", "dual", "top", "where", "fetch", "exists", "not", "with");

    private SqlShape() {
    }

    /**
     * 文か、その一部らしいか
     *
     * @param sql   文字列。文字列ではない所は {@link #GAP} にしたもの
     * @param known 読めた SQL のテーブルの名前（小文字）と、エンティティの名前
     * @param given SQL を渡す名前のメソッドか変数に書いた文字列か
     */
    public static boolean matches(String sql, Set<String> known, boolean given) {
        if (STATEMENT.matcher(sql).find() || PART.matcher(sql).find() || SUBQUERY.matcher(sql).find()) {
            return true;
        }
        Matcher command = COMMAND.matcher(sql);
        if (command.find() && COMMAND_END.matcher(command.group(2)).matches()
                && (given || NAME_LIKE.matcher(command.group(1)).matches() || !TITLE.matcher(sql).find() && known.contains(simple(command.group(1)).toLowerCase(Locale.ROOT)))) {
            return true;
        }
        if (command(sql, known, given)) {
            return true;
        }
        Matcher m = KNOWN.matcher(sql);
        if (!m.find()) {
            return false;
        }
        String first = sql.strip().toLowerCase(Locale.ROOT);
        String name = m.group(1);
        String simple = simple(name);
        // 「Update user」「Truncate log」のような画面の文言は多いので、SET まで書いたものだけにする
        boolean verb = first.startsWith("update") || first.startsWith("truncate");
        return (given || NAME_LIKE.matcher(name).matches() || known.contains(simple) || known.contains(simple.toLowerCase(Locale.ROOT))) && (!verb || first.endsWith("set"));
    }

    /** データベースの文のほかにはほとんど使わない、文の始まりの語 */
    private static final Pattern DATABASE_VERB = Pattern.compile("(?i)(?:truncate|reindex|vacuum|analy[sz]e|optimize|desc|describe|explain|grant|revoke"
            + "|exec|execute|prepare|deallocate|call|checksum|flashback|purge|cluster|copy|unload|bulk|reassign|refresh|comment|pragma|dbcc|upsert|kill)");
    /** ふつうの文言の始まりにも使う、文の始まりの語。SQL を渡す所に書いたときだけ調べる */
    private static final Pattern VERB = Pattern.compile("(?i)(?:" + DATABASE_VERB.pattern().substring(4)
            + "|create|alter|drop|rename|lock|unlock|check|repair|flush|show|load|import|export|attach|detach|backup|restore|declare|do|replace|merge|handler|use|listen|notify|audit|move|set|reset)");
    /** 文の中で、名前のほかに書く語 */
    private static final Set<String> KEYWORDS = Set.of((
            "access add after all alter analyze and as before begin binary buffers by cascade column columns comment "
            + "compute concurrently connect constraint continue create csv database default delete delimiter domain drop each "
            + "end estimate exclusive execute exists extended extension fast for foreign format freeze from full function "
            + "global group header identity if ignore in index indexes insert into is key limit local low_priority "
            + "materialized medium mode not nowait null of on only option or order owned owner partition plan primary "
            + "privileges procedure process public quick read references rename restart restrict role row rows schema select "
            + "sequence session set settings share statistics status stdin stdout structure synonym system table tables "
            + "tablespace temp temporary to trigger truncate type unique update usage user using validate values variables "
            + "verbose view views where with write").split(" "));
    private static final Pattern WORD = Pattern.compile("'(?:[^']|'')*'|[^\\s(),;='?:]+");

    /**
     * 始まりの語と、後ろに並ぶ語から見て、データベースの手入れなどの文らしいか。正規表現に書いていない変形（desc users name、
     * truncate users restart identity）も見つけるため、語の並びは問わずに、名前でも SQL の語でもない語の数だけを調べる
     */
    private static boolean command(String sql, Set<String> known, boolean given) {
        if (TableCommands.withoutTable(sql, true) || NOT_COMMAND.matcher(sql).find()) {
            // SET search_path のように、テーブルを使わない文と、シェルのコマンドなど
            return false;
        }
        List<String> words = new ArrayList<>();
        Matcher m = WORD.matcher(COMMENT.matcher(sql).replaceAll(" "));
        while (m.find()) {
            words.add(m.group());
        }
        if (words.size() < 2 || !(given ? VERB : DATABASE_VERB).matcher(words.get(0)).matches() || sql.strip().matches("(?s).*[.!。]")) {
            return false;
        }
        boolean upper = words.get(0).equals(words.get(0).toUpperCase(Locale.ROOT));
        int names = 0;
        int others = 0;
        // exec java -jar app.jar のようなコマンドもあるので、プロシージャを呼ぶ文は、すぐ後ろの名前だけを見る
        boolean call = !given && words.get(0).matches("(?i)exec(?:ute)?|call");
        for (String w : call ? words.subList(1, 2) : words.subList(1, words.size())) {
            if (w.startsWith("'") || KEYWORDS.contains(w.toLowerCase(Locale.ROOT)) || w.chars().noneMatch(Character::isLetter)) {
                continue;
            }
            if (NAME_LIKE.matcher(w).matches() || known.contains(simple(w).toLowerCase(Locale.ROOT)) || w.startsWith("@")) {
                names++;
            } else {
                others++;
                // VACUUM users のように、語を大文字、名前を小文字で書いたもの
                names += upper && w.equals(w.toLowerCase(Locale.ROOT)) ? 1 : 0;
            }
        }
        return given ? names + others > 0 && others <= 3 && words.stream().noneMatch(w -> PROSE.contains(w.toLowerCase(Locale.ROOT)))
                : names > 0 && others <= 2 && !TITLE.matcher(sql).find();
    }

    /** 始まりの語は同じでも、SQL ではないもの（kill -9 1234、?refresh=true、DESC with ...、comment for ...） */
    private static final Pattern NOT_COMMAND = Pattern.compile(
            "(?i)^\\s*(?:[^\\sa-z(/-]|kill\\s+-|desc(?:ribe)?\\s+(?:with|for|by|in)\\b|comment\\s+(?!on\\b)|refresh\\s*=)");

    /** SQL に書かない、文言の語 */
    private static final Set<String> PROSE = Set.of("the", "a", "an", "this", "that", "your", "my", "our", "its", "it", "of", "is",
            "are", "was", "be", "not", "has", "have", "failed", "error", "please", "cannot", "could", "should", "will", "why", "how", "what");

    private static final Pattern COMMENT = Pattern.compile("(?s)/\\*.*?\\*/|--[^\\n]*");

    private static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    /** 文の始まりから書いた文字列か。違えば、ほかの文字列につなぐ一部 */
    public static boolean starts(String sql) {
        return STATEMENT.matcher(sql).find();
    }

    /** テーブルの名前を書いた文字列か */
    public static boolean namesTable(String sql) {
        return TABLE.matcher(sql).find();
    }

    /** FROM や INTO の後ろに、テーブルの名前を書いていない SQL（delete from where a = 1）か */
    public static boolean lacksName(String sql) {
        return NO_NAME.matcher(sql).find();
    }

    private static final Pattern NO_NAME = Pattern.compile(
            "(?i)(?:\\b(?:from|into|join)|^\\s*update)\\s*(?:$|;|\\b(?:where|set|order\\s+by|group\\s+by|join|on)\\b)");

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
