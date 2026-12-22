package javasqlsearch.javasrc;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Spring Data JPA のメソッドの名前（findByEmailAndStatusOrderByCreatedAtDesc など）から、Spring Data JPA が作るクエリを
 * JPQL にする。条件の値はパラメーター（?1、?2 ...）にする。
 */
final class DerivedQuery {

    /** 動詞と、By までの主語（First10、Distinct など）と、By の後ろ。主語には By を含めない */
    private static final Pattern METHOD = Pattern.compile(
            "^(find|read|get|query|search|stream|count|exists|delete|remove)((?:(?!By)\\p{Lu}[a-z0-9]*)*)By(\\p{Lu}\\w*)?$");
    private static final Pattern LIMIT = Pattern.compile("(?:First|Top)(\\d*)");
    /** ベクトル検索の Near と Within の条件に書く、距離の関数の名前 */
    public static final String VECTOR_DISTANCE = "vector_distance";

    /** 比べ方の語尾と、JPQL の条件。長い語尾から順に並べる。%s に列を入れ、? はパラメーターにする */
    private static final String[][] OPERATORS = {
        {"IsNotNull", "%s IS NOT NULL"}, {"NotNull", "%s IS NOT NULL"},
        {"IsNull", "%s IS NULL"}, {"Null", "%s IS NULL"},
        {"IsNotIn", "%s NOT IN (?)"}, {"NotIn", "%s NOT IN (?)"},
        {"IsIn", "%s IN (?)"}, {"In", "%s IN (?)"},
        {"IsNotLike", "%s NOT LIKE ?"}, {"NotLike", "%s NOT LIKE ?"},
        {"IsLike", "%s LIKE ?"}, {"Like", "%s LIKE ?"},
        {"IsStartingWith", "%s LIKE ?"}, {"StartingWith", "%s LIKE ?"}, {"StartsWith", "%s LIKE ?"},
        {"IsEndingWith", "%s LIKE ?"}, {"EndingWith", "%s LIKE ?"}, {"EndsWith", "%s LIKE ?"},
        {"IsNotContaining", "%s NOT LIKE ?"}, {"NotContaining", "%s NOT LIKE ?"}, {"NotContains", "%s NOT LIKE ?"},
        {"IsContaining", "%s LIKE ?"}, {"Containing", "%s LIKE ?"}, {"Contains", "%s LIKE ?"},
        {"IsNotEmpty", "%s IS NOT EMPTY"}, {"NotEmpty", "%s IS NOT EMPTY"},
        {"IsEmpty", "%s IS EMPTY"}, {"Empty", "%s IS EMPTY"},
        {"IsBetween", "%s BETWEEN ? AND ?"}, {"Between", "%s BETWEEN ? AND ?"},
        // Spring Data JPA 4 のベクトル検索。実際の関数（cosine_distance など）は Score の型とデータベースで決まる
        {"IsNear", VECTOR_DISTANCE + "(%s, ?) <= ?"}, {"Near", VECTOR_DISTANCE + "(%s, ?) <= ?"},
        {"IsWithin", VECTOR_DISTANCE + "(%s, ?) <= ?"}, {"Within", VECTOR_DISTANCE + "(%s, ?) <= ?"},
        {"IsLessThanEqual", "%s <= ?"}, {"LessThanEqual", "%s <= ?"},
        {"IsLessThan", "%s < ?"}, {"LessThan", "%s < ?"},
        {"IsGreaterThanEqual", "%s >= ?"}, {"GreaterThanEqual", "%s >= ?"},
        {"IsGreaterThan", "%s > ?"}, {"GreaterThan", "%s > ?"},
        {"IsBefore", "%s < ?"}, {"Before", "%s < ?"},
        {"IsAfter", "%s > ?"}, {"After", "%s > ?"},
        {"IsTrue", "%s = TRUE"}, {"True", "%s = TRUE"},
        {"IsFalse", "%s = FALSE"}, {"False", "%s = FALSE"},
        {"IsNot", "%s <> ?"}, {"Not", "%s <> ?"},
        {"Is", "%s = ?"}, {"Equals", "%s = ?"},
    };

    private DerivedQuery() {
    }

    /**
     * メソッドの名前から JPQL を作る。Spring Data JPA のクエリのメソッドの名前でなければ null
     *
     * @param method メソッドの名前
     * @param entity リポジトリのエンティティ
     */
    static String toJpql(String method, JpaEntities.Entity entity, JpaEntities entities) {
        Matcher m = METHOD.matcher(method);
        if (!m.matches()) {
            return null;
        }
        String verb = m.group(1);
        String subject = m.group(2);
        String rest = m.group(3) == null ? "" : m.group(3);
        String order = "";
        int orderAt = rest.indexOf("OrderBy");
        if (orderAt >= 0) {
            order = rest.substring(orderAt + "OrderBy".length());
            rest = rest.substring(0, orderAt);
        }
        boolean allIgnoreCase = false;
        if (rest.endsWith("AllIgnoreCase") || rest.endsWith("AllIgnoringCase")) {
            allIgnoreCase = true;
            rest = rest.replaceFirst("AllIgnor(?:e|ing)Case$", "");
        }
        int[] param = {1};
        List<String> ors = new ArrayList<>();
        if (!rest.isEmpty()) {
            for (String or : rest.split("Or(?=\\p{Lu})")) {
                List<String> ands = new ArrayList<>();
                for (String part : or.split("And(?=\\p{Lu})")) {
                    ands.add(condition(part, entity, entities, allIgnoreCase, param));
                }
                ors.add(String.join(" AND ", ands));
            }
        }
        String alias = "x";
        String from = " FROM " + entity.entityName() + " " + alias;
        String where = ors.isEmpty() ? "" : " WHERE " + String.join(" OR ", ors);
        String orderBy = order.isEmpty() ? "" : " ORDER BY " + orderBy(order, entity, entities);
        boolean distinct = subject.contains("Distinct");
        Matcher limit = LIMIT.matcher(subject);
        String limitText = "";
        if (limit.find()) {
            limitText = " LIMIT " + (limit.group(1).isEmpty() ? "1" : limit.group(1));
        }
        return switch (verb) {
            case "count" -> "SELECT COUNT(" + (distinct ? "DISTINCT " : "") + alias + ")" + from + where;
            case "exists" -> "SELECT " + alias + from + where + " LIMIT 1";
            case "delete", "remove" -> "DELETE" + from + where;
            default -> "SELECT " + (distinct ? "DISTINCT " : "") + alias + from + where + orderBy + limitText;
        };
    }

    private static String condition(String part, JpaEntities.Entity entity, JpaEntities entities,
                                    boolean allIgnoreCase, int[] param) {
        String text = part;
        boolean ignoreCase = allIgnoreCase;
        if (text.endsWith("IgnoreCase") || text.endsWith("IgnoringCase")) {
            ignoreCase = true;
            text = text.replaceFirst("Ignor(?:e|ing)Case$", "");
        }
        String template = "%s = ?";
        for (String[] op : OPERATORS) {
            if (text.endsWith(op[0]) && text.length() > op[0].length()) {
                String property = text.substring(0, text.length() - op[0].length());
                if (property(property, entity, entities) != null || property(text, entity, entities) == null) {
                    template = op[1];
                    text = property;
                }
                break;
            }
        }
        String path = property(text, entity, entities);
        String column = "x." + (path != null ? path : uncapitalize(text));
        if (ignoreCase && !template.contains("NULL") && !template.contains("EMPTY")) {
            column = "UPPER(" + column + ")";
        }
        StringBuilder sb = new StringBuilder();
        String filled = String.format(template, column);
        for (int i = 0; i < filled.length(); i++) {
            char c = filled.charAt(i);
            if (c == '?') {
                String p = "?" + param[0]++;
                sb.append(ignoreCase ? "UPPER(" + p + ")" : p);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String orderBy(String order, JpaEntities.Entity entity, JpaEntities entities) {
        List<String> list = new ArrayList<>();
        // 並べ方の語（Asc / Desc）の後ろで区切る。区切りが無ければ全体を 1 つのプロパティにする
        String[] pieces = order.split("(?<=Asc|Desc)(?=\\p{Lu})");
        for (String piece : pieces) {
            String dir = "";
            String name = piece;
            if (name.endsWith("Desc")) {
                dir = " DESC";
                name = name.substring(0, name.length() - 4);
            } else if (name.endsWith("Asc")) {
                dir = " ASC";
                name = name.substring(0, name.length() - 3);
            }
            String path = property(name, entity, entities);
            list.add("x." + (path != null ? path : uncapitalize(name)) + dir);
        }
        return String.join(", ", list);
    }

    /**
     * Spring Data と同じく、プロパティの名前（EmailAddress、Address_ZipCode、AddressZipCode）をフィールドのパス
     * （emailAddress、address.zipCode）にする。見つからなければ null
     */
    static String property(String name, JpaEntities.Entity entity, JpaEntities entities) {
        if (name.isEmpty()) {
            return null;
        }
        if (name.contains("_")) {
            String[] parts = name.split("_");
            StringBuilder sb = new StringBuilder();
            for (String p : parts) {
                if (sb.length() > 0) {
                    sb.append('.');
                }
                sb.append(uncapitalize(p));
            }
            return sb.toString();
        }
        return walk(name, entity.fields(), entities, 0);
    }

    private static String walk(String name, Map<String, JpaEntities.Field> fields, JpaEntities entities, int depth) {
        String whole = uncapitalize(name);
        if (fields.containsKey(whole)) {
            return whole;
        }
        if (depth > 4) {
            return null;
        }
        // 右から大文字の位置で分け、前の部分がフィールドなら、その先を続けて探す
        for (int i = name.length() - 1; i > 0; i--) {
            if (!Character.isUpperCase(name.charAt(i))) {
                continue;
            }
            String head = uncapitalize(name.substring(0, i));
            JpaEntities.Field f = fields.get(head);
            if (f == null) {
                continue;
            }
            Map<String, JpaEntities.Field> next;
            if (f.embedded()) {
                next = entities.embeddedFields(f);
            } else if (f.relation() && entities.byClass(f.target()) != null) {
                next = entities.byClass(f.target()).fields();
            } else if (f.collection() && !entities.embeddedFields(f).isEmpty()) {
                // @ElementCollection の要素の、@Embeddable のクラスのフィールド
                next = entities.embeddedFields(f);
            } else {
                continue;
            }
            String tail = walk(name.substring(i), next, entities, depth + 1);
            if (tail != null) {
                return head + "." + tail;
            }
        }
        return null;
    }

    private static String uncapitalize(String s) {
        if (s.isEmpty()) {
            return s;
        }
        // URL のように大文字が続く名前は、Java Beans と同じくそのままにする
        if (s.length() > 1 && Character.isUpperCase(s.charAt(1)) && Character.isUpperCase(s.charAt(0))) {
            return s;
        }
        return s.substring(0, 1).toLowerCase(Locale.ROOT) + s.substring(1);
    }
}
