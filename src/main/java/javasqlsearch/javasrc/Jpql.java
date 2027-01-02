package javasqlsearch.javasrc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * JPQL（Hibernate の HQL を含む）を、テーブルと列の名前で書いた SQL に置き換える。置き換えた SQL は、mapper の SQL と同じく
 * 構文解析して、テーブルと列を取り出すのに使う。実行できる SQL を作るものではない。
 *
 * <ul>
 *   <li>エンティティの名前はテーブルの名前に、別名.フィールドは別名.列にする。埋め込みのクラスのフィールドも列にする</li>
 *   <li>JOIN u.orders o のような関連のフィールドの結合は、関連先のテーブルの結合にして、外部キーで ON の条件を作る</li>
 *   <li>u.dept.name のような、関連をたどるフィールドは、SELECT では関連先のテーブルを結合して、その列にする</li>
 *   <li>SELECT u は u.*、そのほかの場所の u は主キーの列にする。SELECT NEW Dto(a, b) は SELECT a, b にする</li>
 *   <li>継承の JOINED の親のテーブルと @SecondaryTable のテーブルは、主キーで結合する。UPDATE と DELETE でも同じく結合し、
 *       MySQL の複数のテーブルの書き方（UPDATE a JOIN b SET ...、DELETE a, b FROM a JOIN b）にする</li>
 *   <li>JOIN FETCH の FETCH を外し、Hibernate の JOIN ... WITH を ON にする</li>
 * </ul>
 */
public final class Jpql {

    /** 別名の後ろに来ることのある語。これらは別名として読まない */
    private static final Set<String> KEYWORDS = Set.of("SELECT", "FROM", "WHERE", "JOIN", "LEFT", "RIGHT", "INNER",
            "OUTER", "CROSS", "FETCH", "AS", "ON", "WITH", "GROUP", "ORDER", "BY", "HAVING", "UPDATE", "SET", "DELETE",
            "DISTINCT", "NEW", "AND", "OR", "NOT", "IN", "IS", "NULL", "LIKE", "BETWEEN", "MEMBER", "OF", "EMPTY",
            "EXISTS", "ALL", "ANY", "SOME", "CASE", "WHEN", "THEN", "ELSE", "END", "ASC", "DESC", "UNION", "LIMIT",
            "OFFSET", "INTERSECT", "EXCEPT", "INSERT", "INTO", "VALUES", "FULL", "TRUE", "FALSE");

    private static final java.util.regex.Pattern TREAT = java.util.regex.Pattern.compile(
            "(?i)\\bTREAT\\s*\\(\\s*([\\w$.]+)\\s+AS\\s+([\\w$.]+)\\s*\\)");
    private static final String TREAT_MARK = "treat__";
    /** パッケージから書いた enum の定数（com.example.Status.OPEN） */
    private static final java.util.regex.Pattern SHORT_CONSTANT = java.util.regex.Pattern.compile(
            "[A-Z]\\w*[a-z]\\w*\\.[A-Z][A-Z0-9_]*");
    private static final java.util.regex.Pattern ENUM_CONSTANT = java.util.regex.Pattern.compile(
            "(?:[a-z_][\\w$]*\\.)+(?:[A-Z][\\w$]*\\.)+([A-Z][A-Z0-9_$]*)");

    /** 置き換えた結果 */
    /**
     * @param more JPQL の 1 つの文で、ほかのテーブルにも実行する SQL（継承の JOINED の子のエンティティの INSERT など）
     */
    public record Result(String sql, List<String> notes, List<String> more) {
    }

    private enum Kind { WORD, STRING, PARAM, SPACE, OTHER }

    private record Token(Kind kind, String text) {
        String upper() {
            return text.toUpperCase(Locale.ROOT);
        }

        boolean is(String keyword) {
            return kind == Kind.WORD && upper().equals(keyword);
        }
    }

    /** FROM や JOIN に書いたエンティティか関連のフィールドと、その別名 */
    private static final class Item {
        int itemIndex;
        int aliasIndex = -1;
        /** INSERT INTO の後ろに書いたエンティティか */
        boolean insert;
        boolean join;
        String alias;
        /** 別名を書いていないので、ほかのテーブルと結合するために付けた別名か */
        boolean madeAlias;
        JpaEntities.Entity entity;
        /** 関連のフィールドの結合（JOIN u.orders o）での、元の別名と関連のフィールド */
        String ownerAlias;
        JpaEntities.Entity owner;
        JpaEntities.Field relation;
        /** relation の外部キーが、元のエンティティの主なテーブルとは別のテーブルにあるときの、そのテーブル */
        String relationTable;
        /** JOIN TREAT(o.acct AS Checking) c に書いた、子のエンティティ */
        JpaEntities.Entity treat;
    }

    private final JpaEntities entities;
    private final List<Token> tokens;
    private final Map<String, Item> aliases = new LinkedHashMap<>();
    private final List<Item> items = new ArrayList<>();
    /** 別名を書いていないエンティティ（UPDATE User SET name = ... の User） */
    private final List<Item> unaliased = new ArrayList<>();
    /** トークンごとの、いちばん内側の問い合わせの番号と、問い合わせごとの外側の問い合わせ（無ければ -1） */
    private int[] scopes;
    private final List<Integer> outerScopes = new ArrayList<>();
    private final Set<String> notes = new LinkedHashSet<>();
    private final List<String> more = new ArrayList<>();
    /** トークンの番号ごとに、その後ろに足す文字列（暗黙の結合） */
    private final Map<Integer, StringBuilder> after = new HashMap<>();
    /** 作った暗黙の結合の別名（元の別名.フィールド から） */
    private final Map<String, String> implicitJoins = new HashMap<>();
    private boolean select;
    /** UPDATE の SET の中を書き換えているところか */
    private boolean assigning;
    private int counter;

    /** 同じ名前のエンティティがいくつもあるときに選ぶもの（リポジトリのエンティティ）と、クエリを書いたファイル */
    private final JpaEntities.Entity preferred;
    private final java.nio.file.Path near;

    /** 関連をたどる式でつなぐ JOIN（JPQL では INNER JOIN、Spring Data のメソッドの名前から作るクエリでは LEFT JOIN） */
    private final String implicitJoin;
    /** Spring Data のメソッドの名前から作ったクエリか。削除は 1 件ずつなので、結合のテーブルの行の削除は呼び出し側で足す */
    private final boolean derived;

    private Jpql(JpaEntities entities, String jpql, JpaEntities.Entity preferred, java.nio.file.Path near,
                 boolean outerImplicitJoins) {
        this.entities = entities;
        this.tokens = tokenize(jpql);
        this.preferred = preferred;
        this.near = near;
        this.implicitJoin = outerImplicitJoins ? " LEFT JOIN " : " INNER JOIN ";
        this.derived = outerImplicitJoins;
    }

    /**
     * JPQL を SQL に置き換える。いくつものアプリを 1 つのフォルダに置いて、同じ名前のエンティティがいくつもあるときは、
     * preferred か、near のファイルに近いエンティティにする。関連をたどる式（b.author.name）は、JPA の決まりのとおり
     * INNER JOIN でつなぐ
     */
    public static Result toSql(JpaEntities entities, String jpql, JpaEntities.Entity preferred,
                               java.nio.file.Path near) {
        return toSql(entities, jpql, preferred, near, false);
    }

    /**
     * JPQL を SQL に置き換える。outerImplicitJoins なら、関連をたどる式を LEFT JOIN でつなぐ。Spring Data JPA が
     * メソッドの名前から作るクエリは、null にできる関連を LEFT JOIN でつなぐ
     */
    public static Result toSql(JpaEntities entities, String jpql, JpaEntities.Entity preferred,
                               java.nio.file.Path near, boolean outerImplicitJoins) {
        String text = jpql.replaceAll("[:?]#\\{(?:[^{}]|\\{[^{}]*\\})*\\}", "?");
        // TREAT(a AS Savings).rate は、子のエンティティの名前を書いた印を挟んだ a.treat__Savings.rate にして、path で読む
        text = TREAT.matcher(text).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(m.group(1) + "." + TREAT_MARK
                + m.group(2).substring(m.group(2).lastIndexOf('.') + 1)));
        // 埋め込みのフィールドの結合（JOIN c.billing cb）は、別名を元のパスに戻してから置き換える
        for (int round = 0; round < 5; round++) {
            String inlined = new Jpql(entities, text, preferred, near, outerImplicitJoins).inlineEmbeddedJoin();
            if (inlined == null) {
                break;
            }
            text = inlined;
        }
        Jpql j = new Jpql(entities, text, preferred, near, outerImplicitJoins);
        Result result = j.translate();
        // 継承の TABLE_PER_CLASS の親のエンティティは、子のテーブルでも同じ SQL を実行するので、子ごとに置き換えたものを足す
        // INSERT INTO の相手だけに書いた親は、親のテーブルだけに入れる
        j.items.stream().filter(i -> i.insert && i.entity != null && j.items.stream().noneMatch(x -> !x.insert
                && x.entity == i.entity)).forEach(i -> j.unionParents.remove(i.entity));
        if (j.unionParents.isEmpty()) {
            return result;
        }
        Set<String> more = new java.util.LinkedHashSet<>(result.more());
        Set<String> notes = new java.util.LinkedHashSet<>(result.notes());
        for (JpaEntities.Entity parent : j.unionParents) {
            for (JpaEntities.Entity child : entities.unionEntities(parent)) {
                Jpql c = new Jpql(entities, text, preferred, near, outerImplicitJoins);
                c.unionParent = parent;
                c.unionChild = child;
                Result of = c.translate();
                more.add(of.sql());
                more.addAll(of.more());
                notes.addAll(of.notes());
            }
        }
        if (j.unionParents.size() == 1 && entities.abstractUnion(j.unionParents.iterator().next())) {
            // abstract の親のエンティティには自分のテーブルが無いので、子のテーブルの SQL だけにする
            List<String> children = new ArrayList<>(more);
            children.removeAll(result.more());
            if (!children.isEmpty()) {
                return new Result(children.remove(0), List.copyOf(notes), children);
            }
        }
        return new Result(result.sql(), List.copyOf(notes), List.copyOf(more));
    }

    /** SELECT の列か JOIN FETCH で、行をまるごと読むエンティティ */
    private final Set<JpaEntities.Entity> read = new java.util.LinkedHashSet<>();
    /** 文で使った、継承の TABLE_PER_CLASS の親のエンティティ */
    private final Set<JpaEntities.Entity> unionParents = new java.util.LinkedHashSet<>();

    /** INSERT INTO の相手のエンティティを決めているところか。相手は子のエンティティに置き換えない */
    private boolean inserting;
    /** 継承の TABLE_PER_CLASS の親のエンティティと、その代わりに使う子のエンティティ。置き換えないなら null */
    private JpaEntities.Entity unionParent;
    private JpaEntities.Entity unionChild;

    /**
     * 埋め込みのフィールドの結合（Hibernate の LEFT JOIN FETCH c.billing cb）を 1 つ取り除き、その別名を使う式を
     * 元のパス（cb.country を c.billing.country）にした JPQL。埋め込みのフィールドの結合が無ければ null
     */
    private String inlineEmbeddedJoin() {
        declare();
        for (Item item : items) {
            if (item.join || item.alias == null) {
                continue;
            }
            item.entity = entities.byName(tokens.get(item.itemIndex).text(), preferred, near);
        }
        for (Item item : items) {
            String[] parts = tokens.get(item.itemIndex).text().split("\\.");
            Item owner = parts.length == 2 ? aliases.get(parts[0].toLowerCase(Locale.ROOT)) : null;
            if (!item.join || item.alias == null || owner == null || owner == item || owner.entity == null) {
                continue;
            }
            JpaEntities.Field f = owner.entity.field(parts[1]);
            if (f == null || !f.embedded()) {
                continue;
            }
            int start = item.itemIndex;
            for (int k = start - 1; k >= 0; k--) {
                Token t = tokens.get(k);
                if (t.kind() == Kind.SPACE || t.is("JOIN") || t.is("FETCH") || t.is("LEFT") || t.is("INNER")
                        || t.is("OUTER")) {
                    start = k;
                    if (t.kind() != Kind.SPACE && !t.is("FETCH") && !t.is("JOIN")) {
                        continue;
                    }
                } else {
                    break;
                }
            }
            StringBuilder sb = new StringBuilder();
            String prefix = item.alias + ".";
            for (int k = 0; k < tokens.size(); k++) {
                if (k >= start && k <= item.aliasIndex) {
                    continue;
                }
                Token t = tokens.get(k);
                if (t.kind() == Kind.WORD && t.text().startsWith(prefix)) {
                    sb.append(owner.alias).append('.').append(parts[1]).append('.')
                            .append(t.text().substring(prefix.length()));
                } else {
                    sb.append(t.text());
                }
            }
            return sb.toString();
        }
        return null;
    }

    private Result translate() {
        Token first = firstWord(0);
        select = first != null && !first.is("UPDATE") && !first.is("DELETE");
        declare();
        for (Item item : items) {
            resolveItem(item);
        }
        dropValueCalls();
        findScopes();
        typeUsed = java.util.stream.IntStream.range(0, tokens.size())
                .anyMatch(i -> tokens.get(i).is("TYPE") && followedBy(i, "("));
        for (Item item : items) {
            if (item.alias == null && item.relation == null) {
                unaliased.add(item);
            }
            if (item.alias == null && item.relation == null && item.entity != null && !item.insert
                    && (!entities.otherTables(item.entity).isEmpty() || !entities.childTables(item.entity).isEmpty()
                            || followsRelation(item))) {
                item.alias = "j" + (++counter);
                item.madeAlias = true;
            }
        }
        qualifyBareFields();
        for (Item item : items) {
            if (item.entity != null && !item.insert && item.relation == null) {
                addCondition(item, condition(item, item.alias, item.entity));
            }
        }
        StringBuilder out = new StringBuilder();
        if (first != null && first.is("DELETE") && !derived && !items.isEmpty() && items.get(0).entity != null) {
            Map<String, String> links = entities.collectionTables(items.get(0).entity);
            more.addAll(links.values());
            if (!links.isEmpty()) {
                notes.add("JPQL の DELETE は、結合のテーブルと要素のコレクションのテーブル（" + String.join("、", links.keySet())
                        + "）の行も削除します。");
            }
        }
        if (first != null && first.is("FROM")) {
            Item main = items.isEmpty() ? null : items.get(0);
            out.append("SELECT ").append(main != null && main.alias != null ? allColumns(main) : "*").append(' ');
        }
        boolean inSelectList = false;
        int depth = 0;
        int selectDepth = -1;
        List<Integer> droppedParens = new ArrayList<>();
        // @SoftDelete のエンティティの DELETE は、削除したことを書く UPDATE になる
        Item target = items.isEmpty() ? null : items.get(0);
        JpaEntities.Discriminator softDelete = first != null && first.is("DELETE") && target != null
                && target.entity != null ? entities.softDelete(target.entity) : null;
        boolean dropFrom = softDelete != null;
        // トークンの番号ごとの、そのトークンを出す前の位置
        int[] starts = new int[tokens.size() + 1];
        // 暗黙の結合は、別名を出したあとの式で見つかるので、すべて出してから別名の後ろに入れる
        Map<Integer, Integer> ends = new HashMap<>();
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            String text = t.text();
            starts[i] = out.length();
            if (t.is("SET")) {
                assigning = true;
            } else if (t.is("WHERE")) {
                assigning = false;
            }
            if (versioned(i)) {
                continue;
            }
            if (t.kind() == Kind.OTHER && text.equals("(")) {
                depth++;
            } else if (t.kind() == Kind.OTHER && text.equals(")")) {
                if (!droppedParens.isEmpty() && droppedParens.get(droppedParens.size() - 1) == depth) {
                    droppedParens.remove(droppedParens.size() - 1);
                    depth--;
                    continue;
                }
                depth--;
            }
            if (t.is("SELECT")) {
                inSelectList = true;
                selectDepth = depth;
            } else if (t.is("FROM") && depth == selectDepth) {
                inSelectList = false;
            }
            Item item = itemAt(i);
            if (item != null) {
                out.append(item.entity != null ? item.entity.table() : text);
                int close = item.insert ? insertColumns(item, i, out) : -1;
                if (close >= 0) {
                    ends.put(i, out.length());
                    i = close;
                    continue;
                }
                if (item.madeAlias) {
                    out.append(' ').append(item.alias);
                }
                if (item.relation != null && item.aliasIndex < 0) {
                    // 別名の無い関連の結合には、ON の条件のために別名を付ける
                    item.alias = "j" + (++counter);
                    out.append(' ').append(item.alias);
                    if (hasOn(i)) {
                        ends.put(i, out.length());
                    }
                    appendOn(out, item, i);
                }
                if (item.alias != null && item.entity != null && previousWord(i) != null && previousWord(i).is("FETCH")) {
                    // JOIN FETCH で読むエンティティは、親と子のテーブルも読む
                    columnsOf(item, item.alias, item.entity);
                }
            } else if (t.is("SIZE") && collectionArgument(i) >= 0) {
                int path = collectionArgument(i);
                out.append("(SELECT COUNT(*)").append(collectionFrom(collectionAt(path))).append(')');
                i = nextNonSpace(path + 1);
            } else if (keyArgument(i) != null) {
                out.append(keyArgument(i));
                i = nextNonSpace(nextNonSpace(nextNonSpace(i + 1) + 1) + 1);
            } else if (t.is("TYPE") && typeArgument(i) != null) {
                // TYPE(a) = Card は、子を見分ける列か、子のテーブルを結合してどの子の行かを調べる
                Reached of = typeArgument(i);
                JpaEntities.Discriminator kind = entities.kind(of.entity());
                Item from = itemOf(nextNonSpace(nextNonSpace(i + 1) + 1));
                String at = of.alias();
                if (kind == null) {
                    allAliases(from, of.alias(), of.entity());
                } else if (!kind.table().equals(of.entity().table())) {
                    at = tableAlias(from, of.alias(), of.entity(), kind.table());
                }
                out.append(at).append('.').append(kind != null ? kind.column() : idColumn(of.entity()));
                i = nextNonSpace(nextNonSpace(nextNonSpace(i + 1) + 1) + 1);
            } else if (emptyCheck(i) >= 0 && collectionAt(i) != null) {
                // a.tags IS [NOT] EMPTY
                int empty = emptyCheck(i);
                boolean not = previousWord(empty) != null && previousWord(empty).is("NOT");
                out.append(not ? "EXISTS (SELECT 1" : "NOT EXISTS (SELECT 1").append(collectionFrom(collectionAt(i)))
                        .append(')');
                i = empty;
            } else if (memberPath(i) >= 0 && collectionAt(memberPath(i)) != null) {
                // x [NOT] MEMBER [OF] a.tags
                int path = memberPath(i);
                Collection c = collectionAt(path);
                out.append(t.is("NOT") ? "NOT IN (SELECT ct" : "IN (SELECT ct").append(c.number()).append('.')
                        .append(c.source().valueColumn()).append(collectionFrom(c)).append(')');
                i = path;
            } else if (t == first && softDelete != null) {
                out.append("UPDATE");
            } else if (dropFrom && t.is("FROM")) {
                dropFrom = false;
            } else if (t == first && t.is("DELETE") && deleteTargets() != null) {
                out.append("DELETE ").append(deleteTargets());
                if (firstWordAfter(i) == null || !firstWordAfter(i).is("FROM")) {
                    out.append(" FROM");
                }
            } else if (t.is("FETCH") && previousWord(i) != null && previousWord(i).is("JOIN")) {
                continue;
            } else if (t.is("EMPTY") && previousWord(i) != null
                    && (previousWord(i).is("IS") || previousWord(i).is("NOT"))) {
                // テーブルの分からないコレクションの IS [NOT] EMPTY は、構文解析できるように IS [NOT] NULL にする
                out.append("NULL");
            } else if (t.is("MEMBER") || t.is("NOT") && firstWordAfter(i) != null && firstWordAfter(i).is("MEMBER")) {
                // テーブルの分からない x MEMBER OF u.roles は x = u.id、NOT MEMBER OF は <> にする
                out.append(t.is("NOT") ? "<>" : "=");
                int j = t.is("NOT") ? nextNonSpace(i + 1) : i;
                int k = nextNonSpace(j + 1);
                i = k >= 0 && tokens.get(k).is("OF") ? k : j;
            } else if (t.is("NEW") && inSelectList) {
                // SELECT NEW com.example.Dto(a, b) は SELECT a, b にする
                int j = nextNonSpace(i + 1);
                int k = j < 0 ? -1 : nextNonSpace(j + 1);
                if (j >= 0 && k >= 0 && tokens.get(k).text().equals("(")) {
                    i = k;
                    depth++;
                    droppedParens.add(depth);
                    continue;
                }
                out.append(text);
            } else if (isAliasDeclaration(i)) {
                out.append(text);
                Item declared = declaredAt(i);
                if (declared != null && declared.relation != null) {
                    if (hasOn(i)) {
                        // ON の条件の途中ではなく、別名のすぐ後ろに、ほかの結合を入れる
                        ends.put(i, out.length());
                    }
                    appendOn(out, declared, i);
                }
            } else if (t.kind() == Kind.WORD) {
                constructorArgument = !droppedParens.isEmpty() && depth == selectDepth + 1
                        && droppedParens.get(droppedParens.size() - 1) == depth;
                out.append(rewriteWord(i, t, inSelectList && (depth == selectDepth || constructorArgument)));
            } else {
                out.append(text);
            }
            ends.putIfAbsent(i, out.length());
        }
        starts[tokens.size()] = out.length();
        // 同じ位置では、先に入れたものが後ろになる
        List<Insert> inserts = new ArrayList<>();
        conditions.forEach((scope, list) -> conditionInserts(scope, list, starts, ends, inserts));
        if (softDelete != null) {
            int end = target.aliasIndex >= 0 ? target.aliasIndex : target.itemIndex;
            inserts.add(new Insert(ends.get(end), " SET " + (softDelete.table().equals(target.entity.table()) ? ""
                    : tableAlias(target, target.alias, target.entity, softDelete.table()) + ".")
                    + softDelete.column() + " = " + softDelete.value() + " "));
            notes.add("@SoftDelete のエンティティ " + target.entity.entityName() + " の DELETE は、削除したことを書く UPDATE にしました。");
        }
        List<Integer> at = new ArrayList<>(after.keySet());
        at.sort(java.util.Comparator.reverseOrder());
        for (int i : at) {
            Integer end = ends.get(i);
            if (end != null) {
                inserts.add(new Insert(end, after.get(i).toString()));
            }
        }
        inserts.sort(java.util.Comparator.comparingInt(Insert::position).reversed());
        inserts.forEach(x -> out.insert(x.position(), x.text()));
        String sql = out.toString().replaceAll("[ \\t]+", " ").trim();
        // 子のテーブルに置き換えたときは、親のテーブルも、置き換える前の SQL に入っている
        String used = unionParent == null ? sql : sql + " FROM " + unionParent.table();
        read.stream().map(e -> entities.eagerNote(e, used)).filter(java.util.Objects::nonNull).forEach(notes::add);
        return new Result(sql, List.copyOf(notes), List.copyOf(more));
    }

    /** できあがった SQL に、あとから入れる文字列 */
    private record Insert(int position, String text) {
    }

    /** 問い合わせの番号ごとの、WHERE に足す条件（Hibernate がいつも付ける条件と、FROM に書いたコレクションの条件） */
    private final Map<Integer, Set<String>> conditions = new java.util.TreeMap<>();

    /** エンティティのテーブルに Hibernate がいつも付ける条件。無ければ null */
    private String condition(Item item, String alias, JpaEntities.Entity entity) {
        return entity == null ? null : entities.condition(entity,
                table -> table == null || alias == null ? alias : tableAlias(item, alias, entity, table));
    }

    private void addCondition(Item item, String condition) {
        if (condition != null) {
            conditions.computeIfAbsent(item.itemIndex < scopes.length ? scopes[item.itemIndex] : 0, k -> new LinkedHashSet<>()).add(condition);
        }
    }

    /** 問い合わせの WHERE の先頭に条件を足す。WHERE が無ければ、GROUP BY などの前か、問い合わせの終わりに WHERE を足す */
    private void conditionInserts(int scope, Set<String> list, int[] starts, Map<Integer, Integer> ends,
                                  List<Insert> out) {
        int from = items.stream().filter(i -> !i.insert && scopes[i.itemIndex] == scope).mapToInt(i -> i.itemIndex)
                .min().orElse(tokens.size());
        int where = -1;
        boolean or = false;
        int end = from;
        int depth = 0;
        for (; end < tokens.size(); end++) {
            Token t = tokens.get(end);
            if (t.text().equals("(")) {
                depth++;
            } else if (t.text().equals(")") && depth-- == 0) {
                break;
            } else if (depth == 0 && t.kind() == Kind.WORD) {
                if (t.is("WHERE")) {
                    where = end;
                } else if (t.is("OR")) {
                    or |= where >= 0;
                } else if (QUERY_ENDS.contains(t.upper()) && end > from
                        && !(t.is("FETCH") && previousWord(end) != null && previousWord(end).is("JOIN"))) {
                    break;
                }
            }
        }
        String condition = String.join(" AND ", list);
        if (where < 0) {
            out.add(new Insert(starts[end], " WHERE " + condition + " "));
            return;
        }
        if (or) {
            out.add(new Insert(starts[end], ") "));
        }
        out.add(new Insert(ends.get(where), " " + condition + " AND" + (or ? " (" : "")));
    }

    /** WHERE の条件の後ろに書く句の、はじめの語 */
    private static final Set<String> QUERY_ENDS = Set.of("GROUP", "ORDER", "HAVING", "UNION", "INTERSECT", "EXCEPT",
            "LIMIT", "OFFSET", "FETCH");

    /** Map の関連の VALUE(a) と ENTRY(a) は、a と同じに読む */
    private void dropValueCalls() {
        for (int i = 0; i < tokens.size(); i++) {
            int open = tokens.get(i).is("VALUE") || tokens.get(i).is("ENTRY") ? nextNonSpace(i + 1) : -1;
            int name = open < 0 || !tokens.get(open).text().equals("(") ? -1 : nextNonSpace(open + 1);
            Item item = name < 0 || !followedBy(name, ")") ? null
                    : aliases.get(tokens.get(name).text().toLowerCase(Locale.ROOT));
            if (item != null && item.relation != null) {
                for (int k : new int[] {i, open, nextNonSpace(name + 1)}) {
                    tokens.set(k, new Token(Kind.SPACE, " "));
                }
            }
        }
    }

    /** Map の関連の KEY(a) と、順番のある List の INDEX(a) の列。違うか、分からなければ null */
    private String keyArgument(int index) {
        if (!tokens.get(index).is("KEY") && !tokens.get(index).is("INDEX")) {
            return null;
        }
        int open = nextNonSpace(index + 1);
        int name = open < 0 || !tokens.get(open).text().equals("(") ? -1 : nextNonSpace(open + 1);
        Item item = name < 0 || !followedBy(name, ")") ? null
                : aliases.get(tokens.get(name).text().toLowerCase(Locale.ROOT));
        if (item == null || item.relation == null || item.owner == null) {
            return null;
        }
        JpaEntities.Field f = item.owner.field(item.relation.name());
        String column = entities.keyColumn(f);
        JpaEntities.CollectionSource source = f == null ? null : entities.collection(item.owner, f);
        if (column == null || source == null || !source.table().equals(item.entity.table())) {
            notes.add(tokens.get(index).upper() + "(" + item.alias + ") の列は入っていません。");
            return null;
        }
        return item.alias + "." + column;
    }

    /** 別名の無いエンティティの関連かコレクションを式に書いていて、ほかのテーブルと結合するために別名が要るか */
    private boolean followsRelation(Item item) {
        for (int i = 0; i < tokens.size(); i++) {
            String[] parts = bareParts(i, item);
            JpaEntities.Field f = parts == null ? null : item.entity.field(parts[0]);
            if (f != null && (f.relation() || f.embedded() && parts.length > 1)
                    && (parts.length > 1 || f.collection() || f.column() == null)) {
                return true;
            }
        }
        return false;
    }

    /** 別名を付けずに書いた item のフィールドの式。違えば null。Savings.owner のようなエンティティの名前は外す */
    private String[] bareParts(int index, Item item) {
        Token t = tokens.get(index);
        if (t.kind() != Kind.WORD || KEYWORDS.contains(t.upper()) || followedBy(index, "(") || precededByDot(index)
                || itemAt(index) != null || isAliasDeclaration(index)
                || previousWord(index) != null && previousWord(index).is("AS")) {
            return null;
        }
        String[] parts = t.text().split("\\.");
        if (aliases.containsKey(parts[0].toLowerCase(Locale.ROOT)) || unaliasedItem(index, parts) != item) {
            return null;
        }
        return item.entity.entityName().equals(parts[0]) && parts.length > 1
                ? java.util.Arrays.copyOfRange(parts, 1, parts.length) : parts;
    }

    /** 別名を作ったエンティティのフィールドに、その別名を付ける */
    private void qualifyBareFields() {
        for (Item item : unaliased) {
            if (!item.madeAlias) {
                continue;
            }
            for (int i = 0; i < tokens.size(); i++) {
                String[] parts = bareParts(i, item);
                if (parts != null && item.entity.field(parts[0]) != null) {
                    tokens.set(i, new Token(Kind.WORD, item.alias + "." + String.join(".", parts)));
                }
            }
            aliases.put(item.alias.toLowerCase(Locale.ROOT), item);
        }
    }

    /** index に書いた式の、はじめの語が指すエンティティ */
    private Item itemOf(int index) {
        return aliases.get(tokens.get(index).text().split("\\.")[0].toLowerCase(Locale.ROOT));
    }

    /** JPQL に TYPE(a) を書いているか。書いていれば、エンティティの名前だけの語を値の文字列にする */
    private boolean typeUsed;

    /** 式に書いたコレクション。alias は持ち主のエンティティのテーブルの別名、field はコレクションのフィールド、number は副問い合わせで使う別名の番号 */
    private record Collection(String alias, JpaEntities.Field field, JpaEntities.CollectionSource source, int number,
                              Outer outer) {
    }

    /** UPDATE と DELETE で、関連の先のコレクションを書いた式。副問い合わせの中で、関連先のテーブルも読む */
    private record Outer(Item item, String condition) {
    }

    /** 副問い合わせの中だけで使うテーブル。結合を足す場所を、ほかのテーブルと分ける */
    private Item inner(JpaEntities.Entity entity) {
        Item item = new Item();
        item.itemIndex = tokens.size() + 1 + (++counter);
        item.alias = "s" + counter;
        item.entity = entity;
        return item;
    }

    /** inner のテーブルと、それに足した結合。取り出した結合は、ほかの所には入れない */
    private String takeTables(Item inner) {
        StringBuilder joins = after.remove(inner.itemIndex);
        return inner.entity.table() + " " + inner.alias + (joins == null ? "" : joins);
    }

    /** 関連 f の先を副問い合わせで読むときの、外側の行と結ぶ条件 */
    private String innerCondition(Item inner, String alias, JpaEntities.Entity entity, JpaEntities.Field f) {
        String cond = joinCondition(tableAlias(items.get(0), alias, entity, entities.tableOf(f)), entity, f, inner.alias,
                inner.entity, inner);
        String always = condition(inner, inner.alias, inner.entity);
        return cond + (always == null ? "" : " AND " + always);
    }

    private final Map<Integer, Collection> collections = new HashMap<>();

    /** index に書いた a.tags や a.branch.accts が指すコレクション。コレクションでなければ null */
    private Collection collectionAt(int index) {
        if (index < 0 || tokens.get(index).kind() != Kind.WORD) {
            return null;
        }
        if (collections.containsKey(index)) {
            return collections.get(index);
        }
        String[] parts = tokens.get(index).text().split("\\.");
        Item item = parts.length < 2 ? null : aliases.get(parts[0].toLowerCase(Locale.ROOT));
        Collection found = null;
        if (item != null && item.entity != null) {
            Outer[] outer = new Outer[1];
            Reached at = reach(item, parts, parts.length - 1, outer);
            JpaEntities.Field f = at == null ? null : at.embedded() != null ? at.embedded().get(parts[parts.length - 1])
                    : at.entity().field(parts[parts.length - 1]);
            JpaEntities.CollectionSource source = f == null ? null : entities.collection(at.entity(), f);
            found = source == null ? null : new Collection(at.alias(), f, source, ++counter, outer[0]);
        }
        collections.put(index, found);
        return found;
    }

    /** 関連をたどって着いたエンティティと、そのテーブルの別名。埋め込みのクラスに着いたときは、そのフィールド */
    private record Reached(String alias, JpaEntities.Entity entity, Map<String, JpaEntities.Field> embedded) {
    }

    /**
     * a.branch.region のような 1 対 1 か多対 1 の関連と埋め込みのクラスだけのパスを、end の手前までたどって結合する。
     * パスの最後の関連は、コレクションでもよい。ほかのパスなら null
     */
    private Reached reach(Item item, String[] parts, int end) {
        return reach(item, parts, end, null);
    }

    /** outer があれば、UPDATE と DELETE でも関連をたどり、副問い合わせで読む関連先のテーブルを入れる */
    private Reached reach(Item item, String[] parts, int end, Outer[] outer) {
        String alias = item.alias;
        JpaEntities.Entity cur = item.entity;
        Map<String, JpaEntities.Field> embedded = null;
        for (int i = 1; i < end; i++) {
            JpaEntities.Field f = embedded != null ? embedded.get(parts[i]) : cur.field(parts[i]);
            if (f != null && f.embedded()) {
                embedded = entities.embeddedFields(f);
                continue;
            }
            embedded = null;
            JpaEntities.Entity target = f == null || !f.relation() || f.collection() && i < parts.length - 1 ? null
                    : entities.byClass(f.target());
            if (target == null || !select && item == items.get(0) && outer == null) {
                return null;
            }
            if (!select && item == items.get(0)) {
                Item inner = inner(use(target));
                outer[0] = new Outer(inner, innerCondition(inner, alias, cur, f));
                item = inner;
                alias = inner.alias;
                cur = inner.entity;
                continue;
            }
            alias = implicitJoin(item, alias, cur, f, entities.tableOf(f), use(target));
            cur = use(target);
        }
        return new Reached(alias, cur, embedded);
    }

    /** コレクションの行を持ち主で絞る「 FROM 結合のテーブル ct1 WHERE ct1.持ち主の列 = a.id」 */
    private String collectionFrom(Collection c) {
        String ct = "ct" + c.number();
        JpaEntities.Entity target = c.source().target();
        String from = " FROM " + c.source().table() + " " + ct;
        String at = ct;
        if (target == null && c.field().relation()) {
            // 結合のテーブルの先のエンティティに条件（@SQLRestriction など）があれば、そのテーブルも結合して絞る
            JpaEntities.Entity other = entities.byClass(c.field().target());
            if (other != null && (entities.condition(other, table -> ct) != null
                    || entities.restriction(c.field(), other, ct) != null)) {
                target = other;
                at = "cj" + c.number();
                from += " JOIN " + other.table() + " " + at + " ON " + at + "." + idColumn(other) + " = " + ct + "."
                        + c.source().valueColumn();
            }
        }
        String alias = at;
        List<String> where = new ArrayList<>();
        where.add(JpaEntities.on(ct, c.alias(), c.source().owner()));
        where.add(target == null ? null : entities.condition(target, table -> alias));
        where.add(target == null ? null : entities.restriction(c.field(), target, alias));
        where.add(c.source().link() == null ? null : entities.linkRestriction(c.source().link(), ct));
        if (c.outer() != null) {
            from += " CROSS JOIN " + takeTables(c.outer().item());
            where.add(c.outer().condition());
        }
        where.removeIf(java.util.Objects::isNull);
        return from + " WHERE " + String.join(" AND ", where);
    }

    /** SIZE(a.tags) の a.tags の番号。コレクションを 1 つだけ渡していなければ -1 */
    private int collectionArgument(int index) {
        int open = nextNonSpace(index + 1);
        int path = open < 0 || !tokens.get(open).text().equals("(") ? -1 : nextNonSpace(open + 1);
        return path >= 0 && followedBy(path, ")") && collectionAt(path) != null ? path : -1;
    }

    /** TYPE(a) か TYPE(a.maker) の引数のエンティティ。違えば null */
    private Reached typeArgument(int index) {
        int open = nextNonSpace(index + 1);
        int name = open < 0 || !tokens.get(open).text().equals("(") ? -1 : nextNonSpace(open + 1);
        Item item = name < 0 || !followedBy(name, ")") ? null : itemOf(name);
        if (item == null || item.entity == null) {
            return null;
        }
        String[] parts = tokens.get(name).text().split("\\.");
        Reached at = reach(item, parts, parts.length);
        return at == null || at.embedded() != null ? null : at;
    }

    /** 語のすぐ後ろに IS [NOT] EMPTY があれば、EMPTY の番号。無ければ -1 */
    private int emptyCheck(int index) {
        int is = tokens.get(index).kind() == Kind.WORD ? nextNonSpace(index + 1) : -1;
        int next = is < 0 || !tokens.get(is).is("IS") ? -1 : nextNonSpace(is + 1);
        if (next >= 0 && tokens.get(next).is("NOT")) {
            next = nextNonSpace(next + 1);
        }
        return next >= 0 && tokens.get(next).is("EMPTY") ? next : -1;
    }

    /** [NOT] MEMBER [OF] a.tags の a.tags の番号。index が NOT か MEMBER でなければ -1 */
    private int memberPath(int index) {
        int i = index;
        if (tokens.get(i).is("NOT")) {
            i = nextNonSpace(i + 1);
        }
        if (i < 0 || !tokens.get(i).is("MEMBER")) {
            return -1;
        }
        int path = nextNonSpace(i + 1);
        return path >= 0 && tokens.get(path).is("OF") ? nextNonSpace(path + 1) : path;
    }

    /** 関連の結合に ON の条件を付ける。JPQL に ON か WITH を書いていれば、その条件の前に足す */
    private void appendOn(StringBuilder out, Item item, int aliasIndex) {
        Item owner = aliases.get(item.ownerAlias.toLowerCase(Locale.ROOT));
        String ownerAlias = tableAlias(owner, item.ownerAlias, item.owner, item.relationTable);
        String cond = joinCondition(ownerAlias, item.owner, item.relation, item.alias, item.entity, item);
        String always = condition(item, item.alias, item.entity);
        if (!item.join) {
            // (SELECT k FROM i.kids k) のように FROM に書いたコレクションは、WHERE で絞る
            addCondition(item, cond);
            addCondition(item, always);
            return;
        }
        if (always != null) {
            cond += " AND " + always;
        }
        int next = nextNonSpace(aliasIndex + 1);
        if (hasOn(aliasIndex)) {
            out.append(" ON ").append(cond).append(" AND");
            // ON / WITH の語は出さない
            tokens.set(next, new Token(Kind.SPACE, " "));
        } else {
            out.append(" ON ").append(cond);
        }
    }

    /** 別名の後ろに、JPQL で ON か WITH の条件を書いているか */
    private boolean hasOn(int aliasIndex) {
        Token next = firstWordAfter(aliasIndex);
        return next != null && (next.is("ON") || next.is("WITH"));
    }

    /**
     * 関連のフィールドで、元の別名から関連先の別名へ結合する条件
     *
     * @param at 関連先のほかのテーブル（継承の JOINED の親など）が要るときに、その結合を後ろに足すエンティティ
     */
    private String joinCondition(String ownerAlias, JpaEntities.Entity owner, JpaEntities.Field f, String alias,
                                 JpaEntities.Entity target, Item at) {
        String written = entities.restriction(f, target, alias);
        return keyCondition(ownerAlias, owner, f, alias, target, at) + (written == null ? "" : " AND " + written);
    }

    /** 関連の外部キーか結合のテーブルで結ぶ条件 */
    private String keyCondition(String ownerAlias, JpaEntities.Entity owner, JpaEntities.Field f, String alias,
                                JpaEntities.Entity target, Item at) {
        if (f.column() != null) {
            return String.join(" AND ", entities.foreignKey(f, target).stream()
                    .map(p -> alias + "." + p.referenced() + " = " + ownerAlias + "." + p.column()).toList());
        }
        if (f.targetColumn() != null && target != null) {
            return JpaEntities.on(alias, ownerAlias, entities.foreignKey(f, owner));
        }
        if (f.mappedBy() != null && target != null) {
            JpaEntities.Field back = target.field(f.mappedBy());
            if (back != null && back.column() != null) {
                return JpaEntities.on(tableAlias(at, alias, target, entities.tableOf(back)), ownerAlias,
                        entities.foreignKey(back, owner));
            }
            if (back != null && back.collection() && owner != null) {
                return joinTableCondition(ownerAlias, owner, back, alias, target, true);
            }
        }
        if (f.collection() && f.mappedBy() == null && target != null && owner != null) {
            return joinTableCondition(ownerAlias, owner, f, alias, target, false);
        }
        notes.add("関連 " + ownerAlias + "." + f.name() + " の結合の条件が分からないので、ON 1 = 1 にしました。"
                + "結合の条件に書いた列は入っていません。");
        return "1 = 1";
    }

    /**
     * 多対多の結合のテーブルを足して、結合の条件を返す。結合のテーブルと列の名前を書いていなければ、JPA の既定の名前で作る
     *
     * @param inverse 関連のフィールドが関連先のエンティティにある（mappedBy で書いた側から結合する）か
     */
    private String joinTableCondition(String ownerAlias, JpaEntities.Entity owner, JpaEntities.Field f, String alias,
                                      JpaEntities.Entity target, boolean inverse) {
        JpaEntities.Entity owning = inverse ? target : owner;
        JpaEntities.Entity other = inverse ? owner : target;
        JpaEntities.JoinTable join = entities.joinTable(owning, f, other);
        String table = join.table();
        String jt = "jt" + (++counter);
        List<JpaEntities.JoinPair> ownerPairs = inverse ? join.others() : join.owners();
        List<JpaEntities.JoinPair> targetPairs = inverse ? join.owners() : join.others();
        String written = entities.linkRestriction(f, jt);
        notes.add("関連 " + f.name() + " の結合のテーブル " + table + " を足しました。" + join.guessNote());
        // 結合のテーブルは、ON の条件の副問い合わせで使う
        String left = String.join(", ", targetPairs.stream().map(p -> alias + "." + p.referenced()).toList());
        return (targetPairs.size() == 1 ? left : "(" + left + ")") + " IN (SELECT "
                + String.join(", ", targetPairs.stream().map(p -> jt + "." + p.column()).toList()) + " FROM " + table + " "
                + jt + " WHERE " + JpaEntities.on(jt, ownerAlias, ownerPairs)
                + (written == null ? "" : " AND " + written) + ")";
    }

    /** エンティティの行を table で見分ける主キーの列 */
    private List<String> idsIn(JpaEntities.Entity e, String table) {
        return entities.idColumnsIn(e, table);
    }

    private String idColumn(JpaEntities.Entity e) {
        return entities.idColumn(e);
    }

    /**
     * INSERT INTO エンティティ (a, b) の列の並びを、列の入るテーブルごとに分ける。主なテーブルの分を out に書き、ほかの
     * テーブルの INSERT を more に足して、閉じ括弧の番号を返す。ほかのテーブルが無ければ何もせず -1
     */
    private int insertColumns(Item item, int index, StringBuilder out) {
        int open = nextNonSpace(Math.max(index, item.aliasIndex) + 1);
        if (item.entity == null || open < 0
                || !tokens.get(open).text().equals("(")) {
            return -1;
        }
        List<String> ids = entities.idColumns(item.entity);
        Map<String, Set<String>> columns = new LinkedHashMap<>();
        Set<String> main = new LinkedHashSet<>();
        for (String parent : entities.parentTables(item.entity)) {
            // 親のテーブルには、列を書かなくても主キーの行ができる
            columns.put(parent, new LinkedHashSet<>(idsIn(item.entity, parent)));
        }
        int close = open + 1;
        for (; close < tokens.size() && !tokens.get(close).text().equals(")"); close++) {
            if (tokens.get(close).kind() != Kind.WORD) {
                continue;
            }
            String[] parts = tokens.get(close).text().split("\\.");
            Map<String, JpaEntities.Field> fields = item.entity.fields();
            String table = null;
            String column = entities.physical(parts[parts.length - 1]);
            for (String part : parts) {
                JpaEntities.Field f = fields.get(part);
                if (f == null) {
                    break;
                }
                table = entities.tableOf(f) != null ? entities.tableOf(f) : table;
                if (f.embedded()) {
                    fields = entities.embeddedFields(f);
                } else {
                    column = f.column() != null ? f.column() : column;
                    break;
                }
            }
            if (table == null) {
                main.add(column);
            } else {
                columns.computeIfAbsent(table, k -> new LinkedHashSet<>(idsIn(item.entity, k))).add(column);
            }
        }
        if (close >= tokens.size()) {
            return -1;
        }
        if (main.isEmpty()) {
            main.addAll(ids);
        }
        for (JpaEntities.Discriminator d : entities.extraColumns(item.entity)) {
            // 継承の子を見分ける列は、JPQL に書かなくても Hibernate が値を入れる。@SoftDelete の列には入れない
            JpaEntities.Discriminator soft = entities.softDelete(item.entity);
            if (soft != null && soft.column().equals(d.column())) {
                continue;
            }
            if (!d.table().equals(item.entity.table())) {
                columns.computeIfAbsent(d.table(), k -> new LinkedHashSet<>(idsIn(item.entity, k))).add(d.column());
            } else if (main.add(d.column())) {
                notes.add("INSERT では、継承の子を見分ける列 " + d.column() + " に値 " + d.value() + " も入れます。"
                        + "列の並びにだけ足していて、入れる値の並びには足していません。");
            }
        }
        out.append(" (").append(String.join(", ", main)).append(')');
        columns.forEach((table, list) -> more.add("INSERT INTO " + table + " (" + String.join(", ", list) + ") VALUES ("
                + String.join(", ", java.util.Collections.nCopies(list.size(), "?")) + ")"));
        if (!columns.isEmpty()) {
            notes.add("エンティティ " + item.entity.entityName() + " の行は、継承の JOINED か @SecondaryTable で "
                    + String.join("、", columns.keySet()) + " にも作ります。列の入るテーブルごとに INSERT を分けて書いています。");
        }
        return close;
    }

    /** SELECT NEW com.example.Dto(a, b.author) の引数の中を置き換えているところか */
    private boolean constructorArgument;

    /** index の語が、SELECT に並べた 1 つの項目（SELECT NEW の引数を含む）のはじめか */
    private boolean selected(int index) {
        if (constructorArgument) {
            int before = index - 1;
            while (before >= 0 && tokens.get(before).kind() == Kind.SPACE) {
                before--;
            }
            return before >= 0 && (tokens.get(before).text().equals("(") || tokens.get(before).text().equals(","));
        }
        Token prev = previousWord(index);
        return !insideCall(index) && (prev == null || prev.is("SELECT") || prev.is("DISTINCT") || isComma(index));
    }

    /** 語（別名.フィールド、別名だけ、別名の無いエンティティのフィールド）を置き換える */
    private String rewriteWord(int index, Token t, boolean inSelectList) {
        String text = t.text();
        String[] parts = text.split("\\.", -1);
        if (parts.length == 2 && parts[1].startsWith(TREAT_MARK)) {
            // TREAT(a AS Savings) だけを書いた式は、a と同じ
            text = parts[0];
            parts = new String[] {text};
        }
        Item item = aliases.get(parts[0].toLowerCase(Locale.ROOT));
        if (item != null && item.entity != null) {
            if (parts.length == 1) {
                if (followedByDot(index)) {
                    return text;
                }
                // SELECT u、SELECT DISTINCT u は u.*、COUNT(u) などそのほかの場所の u は主キーの列
                return inSelectList && selected(index) ? allColumns(item) : item.alias + "." + idColumn(item.entity);
            }
            JpaEntities.Field end = inSelectList && select && selected(index) ? toOne(item.entity, parts) : null;
            Reached reached = end == null ? null : reach(item, parts, parts.length);
            if (reached != null) {
                // SELECT p.keeper は、関連先のエンティティを読む
                return columnsOf(item, reached.alias(), reached.entity());
            }
            return path(item.alias, item, item.entity, parts, 1);
        }
        if (typeUsed && parts.length == 1 && !followedBy(index, "(") && !KEYWORDS.contains(t.upper())
                && entities.byName(text, preferred, near) != null) {
            // TYPE(a) = Card の Card
            JpaEntities.Discriminator kind = entities.kind(entities.byName(text, preferred, near));
            return kind != null ? kind.value() : "'" + text + "'";
        }
        java.util.regex.Matcher constant = ENUM_CONSTANT.matcher(text);
        if (constant.matches() && !followedBy(index, "(")) {
            // テーブルの列と読まないように、値の文字列にする
            return "'" + constant.group(1) + "'";
        }
        if (item == null && SHORT_CONSTANT.matcher(text).matches() && !followedBy(index, "(")
                && entities.byName(parts[0], preferred, near) == null) {
            // パッケージを書かない enum の定数（Status.OPEN）
            return "'" + parts[1] + "'";
        }
        if (!KEYWORDS.contains(t.upper()) && !followedBy(index, "(") && !precededByDot(index)) {
            Item bare = unaliasedItem(index, parts);
            if (bare == null) {
                return text;
            }
            if (!bare.entity.entityName().equals(parts[0])) {
                // 別名の無いエンティティのフィールド
            } else if (parts.length > 1) {
                // エンティティの名前を別名の代わりに書いた式（Savings.owner）
                parts = java.util.Arrays.copyOfRange(parts, 1, parts.length);
            } else {
                return text;
            }
            JpaEntities.Field f = bare.entity.field(parts[0]);
            if (f != null && bare.madeAlias) {
                return path(bare.alias, bare, bare.entity, parts, 0);
            }
            if (f != null && parts.length == 1 && f.relation() && f.column() != null) {
                return f.column();
            }
            if (f != null && !f.relation() && !f.embedded() && f.column() != null && parts.length == 1) {
                return f.column();
            }
        }
        return text;
    }

    /** 関連 f の先の parts[from] 以降が、外部キーの参照する列なら、その外部キーの列。関連先のテーブルの結合が要るなら null */
    private String foreignKeyFor(JpaEntities.Field f, JpaEntities.Entity target, String[] parts, int from) {
        if (target == null || target.idField() == null) {
            return from == parts.length - 1 && "id".equals(parts[from]) ? f.column() : null;
        }
        JpaEntities.Field at = target.field(parts[from]);
        int i = from;
        while (at != null && at.embedded() && i < parts.length - 1) {
            at = entities.embeddedFields(at).get(parts[++i]);
        }
        if (at == null || i < parts.length - 1) {
            return null;
        }
        List<JpaEntities.JoinPair> keys = entities.foreignKey(f, target);
        if (at == target.idField() && at.embedded()) {
            return keys.size() == 1 ? keys.get(0).column() : null;
        }
        String column = at.column();
        return entities.tableOf(at) != null || column == null ? null : keys.stream()
                .filter(p -> p.referenced().equalsIgnoreCase(column)).map(JpaEntities.JoinPair::column).findFirst()
                .orElse(null);
    }

    /** TREAT に書いた子のエンティティ。見つからなければ注意に出して null */
    private JpaEntities.Entity treated(String mark) {
        String name = mark.substring(TREAT_MARK.length());
        JpaEntities.Entity e = entities.byName(name, null, near);
        if (e == null) {
            notes.add("TREAT に書いたエンティティ " + name + " のクラスが読み込んだフォルダに見つからないので、"
                    + "そのフィールドの列は、ほかの子のエンティティか名前から推定しました。");
        }
        return e;
    }

    /** 別名.フィールド.フィールド... を列にする。関連をたどるときは、SELECT では関連先のテーブルを結合する */
    private String path(String alias, Item owner, JpaEntities.Entity entity, String[] parts, int from) {
        JpaEntities.Entity cur = entity;
        String curAlias = alias;
        java.util.Map<String, JpaEntities.Field> embedded = null;
        // 埋め込みのフィールドの列が入る、主なテーブルとは別のテーブル。主なテーブルに入るなら null
        String embeddedTable = null;
        // TREAT に書いた子のエンティティ
        JpaEntities.Entity treat = entity == owner.entity ? owner.treat : null;
        for (int i = from; i < parts.length; i++) {
            String name = parts[i];
            boolean last = i == parts.length - 1;
            if (name.startsWith(TREAT_MARK)) {
                treat = treated(name);
                if (last) {
                    return curAlias + "." + idColumn(cur);
                }
                continue;
            }
            JpaEntities.Field f = embedded != null ? embedded.get(name) : cur.field(name);
            String table = f == null || entities.tableOf(f) == null ? embeddedTable : entities.tableOf(f);
            JpaEntities.Entity child = null;
            if (f == null && embedded == null && treat != null) {
                child = treat.field(name) != null ? treat : null;
            } else if (f == null && embedded == null) {
                List<JpaEntities.Entity> children = entities.childrenWithField(cur, name);
                child = children.isEmpty() ? null : children.get(0);
                if (children.size() > 1) {
                    notes.add("フィールド " + name + " は、" + cur.entityName() + " の子のエンティティ " + String.join("、",
                            children.stream().map(JpaEntities.Entity::entityName).toList()) + " のどれにもあるので、"
                            + child.entityName() + " のものとしました。ほかの子のテーブルの列は入っていません。");
                }
            }
            if (treat != null && child == treat && entities.discriminator(treat) != null) {
                addCondition(owner, condition(owner, curAlias, treat));
            }
            if (child != null) {
                // 子のエンティティのフィールド。JOINED なら、子のテーブルを結合してその列にする
                f = child.field(name);
                table = entities.tableOf(f) != null ? entities.tableOf(f) : child.table();
                table = table.equals(cur.table()) ? null : table;
            }
            if (f == null) {
                JpaEntities.Field id = embedded == null ? cur.idField() : null;
                String column = id != null && id.name().equals(name) && id.column() != null ? id.column()
                        : entities.physical(name);
                // m.${...} のように、ソースから値の決まらない式でフィールドを選ぶときは、${...} の値の注意だけにする
                if (embedded == null && (id == null || !id.name().equals(name)) && !"id".equals(name)
                        && !name.startsWith("$")) {
                    notes.add("エンティティ " + cur.entityName() + " にフィールド " + name + " が見つからないので、列の名前を "
                            + column + " と推定しました。");
                }
                return join(tableAlias(owner, curAlias, cur, table), column, parts, i + 1);
            }
            if (f.embedded()) {
                embeddedTable = table;
                embedded = entities.embeddedFields(f);
                if (last && embedded.size() == 1) {
                    // 値が 1 つの埋め込みのクラス（CustomerId など）は、そのフィールドの列と比べる
                    JpaEntities.Field only = embedded.values().iterator().next();
                    if (only.column() != null && !only.relation() && !only.embedded()) {
                        return tableAlias(owner, curAlias, cur, table) + "." + only.column();
                    }
                }
                if (embedded.isEmpty() || last) {
                    notes.add("埋め込みのフィールド " + name + " の列が分からないので、列の名前を推定しました。");
                    return join(tableAlias(owner, curAlias, cur, table), entities.physical(last ? name : parts[i + 1]),
                            parts, i + 2);
                }
                continue;
            }
            embedded = null;
            embeddedTable = null;
            if (!f.relation()) {
                if (f.column() == null && !f.collection()) {
                    notes.add("@Formula のフィールド " + name + " は SQL の式なので、その式のテーブルと列は入っていません。");
                    return curAlias + "." + idColumn(cur);
                }
                if (f.column() == null) {
                    notes.add("要素のコレクション " + name + " は別のテーブルに入るので、そのテーブルと列は入っていません。");
                    return curAlias + "." + idColumn(cur);
                }
                return join(tableAlias(owner, curAlias, cur, table), f.column(), parts, i + 1);
            }
            JpaEntities.Entity elements = entities.elementEntity(cur, f);
            if (elements != null) {
                if (!select && owner == items.get(0)) {
                    notes.add("UPDATE と DELETE で使う要素のコレクション " + name + " のテーブル " + elements.table()
                            + " は入っていません。");
                    return curAlias + "." + idColumn(cur);
                }
                // 要素のコレクションの値のテーブルを結合する
                curAlias = implicitJoin(owner, curAlias, cur, entities.elementRelation(cur, f), table, elements);
                cur = elements;
                treat = null;
                if (last) {
                    return curAlias + "." + (cur.idField() != null ? idColumn(cur)
                            : entities.elementRelation(entity, f).targetColumn());
                }
                continue;
            }
            JpaEntities.Entity target = entities.byClass(f.target());
            if (last) {
                if (f.column() != null) {
                    String at = tableAlias(owner, curAlias, cur, table);
                    List<JpaEntities.JoinPair> keys = entities.foreignKey(f, target);
                    if (keys.size() == 1 || assigning) {
                        if (keys.size() > 1) {
                            notes.add("関連 " + name + " の外部キーは " + String.join("、", keys.stream()
                                    .map(JpaEntities.JoinPair::column).toList()) + " の列ですが、1 つめの列だけを入れています。");
                        }
                        return at + "." + keys.get(0).column();
                    }
                    // 複合の外部キーは、列を並べて比べる
                    return "(" + String.join(", ", keys.stream().map(p -> at + "." + p.column()).toList()) + ")";
                }
                if (!f.collection() && target != null && select) {
                    // 相手の側に外部キーのある OneToOne は、相手のテーブルを結合して、その主キーで比べる
                    return implicitJoin(owner, curAlias, cur, f, table, use(target), " LEFT JOIN ") + "."
                            + idColumn(target);
                }
                if ((!f.collection() || items.stream().noneMatch(it -> it.entity != null && it.entity == target))) {
                    notes.add("関連 " + name + " を式に書いています（IS NULL、IS EMPTY、MEMBER OF、SIZE など）。"
                            + "関連先のテーブル" + (target == null ? "" : " " + target.table()) + " は入っていません。");
                }
                return curAlias + "." + idColumn(cur);
            }
            String key = f.column() == null ? null : foreignKeyFor(f, target, parts, i + 1);
            // Spring Data のメソッドの名前から作るクエリは、関連先に条件（@SQLRestriction など）があれば結合して絞る
            if (key != null && !(derived && select && entities.condition(target, x -> "x") != null)) {
                // u.dept.id は結合せずに外部キーの列で比べる
                return tableAlias(owner, curAlias, cur, table) + "." + key;
            }
            if (target == null) {
                notes.add("関連 " + name + " の先のエンティティ " + f.target() + " が見つからないので、"
                        + String.join(".", parts) + " の列を推定できません。");
                return String.join(".", parts);
            }
            if (!select && owner == items.get(0)) {
                // UPDATE と DELETE には結合を書けないので、関連先の値を副問い合わせで読む
                Item inner = inner(use(target));
                String condition = innerCondition(inner, curAlias, cur, f);
                String value = path(inner.alias, inner, inner.entity, parts, i + 1);
                return "(SELECT " + value + " FROM " + takeTables(inner) + " WHERE " + condition + ")";
            }
            curAlias = implicitJoin(owner, curAlias, cur, f, table, use(target));
            cur = target;
            treat = null;
        }
        return curAlias;
    }

    /**
     * エンティティのテーブルの別名。継承の JOINED の親と子のテーブルと、@SecondaryTable のテーブルも主キーで結合し、
     * その別名を後ろに並べる
     */
    private List<String> allAliases(Item item, String alias, JpaEntities.Entity entity) {
        List<String> out = new ArrayList<>(List.of(alias));
        for (String table : entities.otherTables(entity).keySet()) {
            out.add(tableAlias(item, alias, entity, table));
        }
        for (String table : entities.childTables(entity)) {
            // 子のエンティティとは限らないので、子のテーブルは外部結合にする
            out.add(tableAlias(item, alias, entity, table, " LEFT JOIN "));
        }
        return out;
    }

    /** エンティティを読む SELECT の列（s.*）。ほかのテーブルにも列があれば、その列も並べる */
    private String columnsOf(Item item, String alias, JpaEntities.Entity entity) {
        read.add(entity);
        return String.join(", ", allAliases(item, alias, entity).stream().map(a -> a + ".*").toList());
    }

    /** 1 対 1 か多対 1 の関連と埋め込みのクラスだけをたどり、関連で終わるパスの、最後のフィールド。ほかのパスなら null */
    private JpaEntities.Field toOne(JpaEntities.Entity entity, String[] parts) {
        JpaEntities.Entity cur = entity;
        JpaEntities.Field f = null;
        Map<String, JpaEntities.Field> embedded = null;
        for (int i = 1; i < parts.length; i++) {
            f = embedded != null ? embedded.get(parts[i]) : cur == null ? null : cur.field(parts[i]);
            if (f != null && f.embedded() && i < parts.length - 1) {
                embedded = entities.embeddedFields(f);
                continue;
            }
            embedded = null;
            if (f == null || !f.relation() || f.collection() && i < parts.length - 1) {
                return null;
            }
            cur = entities.byClass(f.target());
        }
        return cur == null ? null : f;
    }

    /** エンティティを読む SELECT の列（s.*）。ほかのテーブルにも列があれば、その列も並べる */
    private String allColumns(Item item) {
        if (item.entity == null) {
            return item.alias + ".*";
        }
        return columnsOf(item, item.alias, item.entity);
    }

    /**
     * DELETE で行を消すテーブルの別名の並び。エンティティを削除すると、継承の JOINED の親と子のテーブルと、
     * @SecondaryTable のテーブルの行も消える。消すテーブルが 1 つなら null
     */
    private String deleteTargets() {
        Item main = items.isEmpty() ? null : items.get(0);
        if (main == null || main.alias == null || main.entity == null) {
            return null;
        }
        List<String> tables = new ArrayList<>(entities.otherTables(main.entity).keySet());
        tables.addAll(entities.childTables(main.entity));
        if (tables.isEmpty()) {
            return null;
        }
        notes.add("エンティティ " + main.entity.entityName() + " の行は、継承の JOINED か @SecondaryTable で "
                + String.join("、", tables) + " にもあります。JPA の実装は"
                + "テーブルごとに DELETE を実行しますが、ここでは 1 つの DELETE にまとめて書いています。");
        return String.join(", ", allAliases(main, main.alias, main.entity));
    }

    /**
     * エンティティの列が入るテーブルの別名。継承の JOINED で親のエンティティに書いたフィールドと、@SecondaryTable の
     * テーブルの列は、そのテーブルを主キーで結合して、その別名を返す
     *
     * @param table 主なテーブルとは別のテーブル。主なテーブルの列なら null で、alias をそのまま返す
     */
    private String tableAlias(Item owner, String alias, JpaEntities.Entity entity, String table) {
        return tableAlias(owner, alias, entity, table, implicitJoin);
    }

    /** join は、テーブルを結合する語（INNER JOIN か LEFT JOIN） */
    private String tableAlias(Item owner, String alias, JpaEntities.Entity entity, String table, String join) {
        if (table == null) {
            return alias;
        }
        Token first = firstWord(0);
        if (first != null && first.is("UPDATE") && !items.isEmpty() && owner == items.get(0)) {
            notes.add("エンティティ " + entity.entityName() + " の列の一部は、継承の JOINED か @SecondaryTable でテーブル "
                    + table + " にあります。JPA の実装はテーブルごとに UPDATE を実行しますが、ここでは結合した 1 つの UPDATE に"
                    + "まとめて書いています。");
        }
        String key = alias + "#" + table;
        String existing = implicitJoins.get(key);
        if (existing != null) {
            return existing;
        }
        String joined = (alias + "_" + table).replaceAll("[^A-Za-z0-9_]", "_");
        implicitJoins.put(key, joined);
        List<String> ids = entities.idColumns(entity);
        List<String> joinedIds = idsIn(entity, table);
        String on = String.join(" AND ", java.util.stream.IntStream.range(0, ids.size())
                .mapToObj(i -> joined + "." + joinedIds.get(i) + " = " + alias + "." + ids.get(i)).toList());
        int at = owner.aliasIndex >= 0 ? owner.aliasIndex : owner.itemIndex;
        after.computeIfAbsent(at, k -> new StringBuilder()).append(join).append(table).append(' ')
                .append(joined).append(" ON ").append(on);
        return joined;
    }

    /** 関連をたどる式のために、関連先のテーブルを JOIN で足し、その別名を返す */
    private String implicitJoin(Item owner, String alias, JpaEntities.Entity entity, JpaEntities.Field f,
                                String table, JpaEntities.Entity target) {
        return implicitJoin(owner, alias, entity, f, table, target, implicitJoin);
    }

    /** join は、テーブルを結合する語（INNER JOIN か LEFT JOIN） */
    private String implicitJoin(Item owner, String alias, JpaEntities.Entity entity, JpaEntities.Field f,
                                String table, JpaEntities.Entity target, String join) {
        String key = alias + "." + f.name();
        String existing = implicitJoins.get(key);
        if (existing != null) {
            return existing;
        }
        String joined = (alias + "_" + f.name()).replaceAll("[^A-Za-z0-9_]", "_");
        implicitJoins.put(key, joined);
        String fkAlias = tableAlias(owner, alias, entity, table);
        int at = owner.aliasIndex >= 0 ? owner.aliasIndex : owner.itemIndex;
        StringBuilder sb = after.computeIfAbsent(at, k -> new StringBuilder());
        int start = sb.length();
        // 条件を作るときに関連先のほかのテーブルの結合を足すことがあるので、その前に入れる
        String cond = joinCondition(fkAlias, entity, f, joined, target, owner);
        String always = condition(owner, joined, target);
        sb.insert(start, join + target.table() + " " + joined + " ON " + cond + (always == null ? "" : " AND " + always));
        return joined;
    }

    private static String join(String alias, String column, String[] parts, int rest) {
        StringBuilder sb = new StringBuilder(alias).append('.').append(column);
        for (int i = rest; i < parts.length; i++) {
            sb.append('.').append(parts[i]);
        }
        return sb.toString();
    }

    /** FROM、JOIN、UPDATE、DELETE の後ろに書いたエンティティと別名を集める */
    private void declare() {
        int depth = 0;
        boolean fromList = false;
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.text().equals("(")) {
                depth++;
                continue;
            }
            if (t.text().equals(")")) {
                depth--;
                fromList = false;
                continue;
            }
            boolean join = t.is("JOIN");
            boolean starts = t.is("FROM") || t.is("UPDATE") || t.is("INTO") || join
                    || t.is("DELETE") && (firstWordAfter(i) == null || !firstWordAfter(i).is("FROM"))
                    || fromList && t.text().equals(",");
            if (!starts) {
                if (t.kind() == Kind.WORD && KEYWORDS.contains(t.upper()) && !t.is("AS")) {
                    fromList = false;
                }
                continue;
            }
            int j = nextNonSpace(i + 1);
            if (j >= 0 && (tokens.get(j).is("FETCH") || versioned(j))) {
                j = nextNonSpace(j + 1);
            }
            if (j < 0 || tokens.get(j).kind() != Kind.WORD
                    || KEYWORDS.contains(tokens.get(j).upper()) && !keywordEntity(j)) {
                fromList = false;
                continue;
            }
            Item item = new Item();
            item.itemIndex = j;
            item.join = join;
            item.insert = t.is("INTO");
            int k = nextNonSpace(j + 1);
            if (k >= 0 && tokens.get(k).is("AS")) {
                k = nextNonSpace(k + 1);
            }
            if (k >= 0 && tokens.get(k).kind() == Kind.WORD && !KEYWORDS.contains(tokens.get(k).upper())
                    && !tokens.get(k).text().contains(".")) {
                item.aliasIndex = k;
                item.alias = tokens.get(k).text();
                aliases.putIfAbsent(item.alias.toLowerCase(Locale.ROOT), item);
                i = k;
            } else {
                i = j;
            }
            items.add(item);
            fromList = t.is("FROM") || fromList && t.text().equals(",");
            if (!fromList && !join) {
                fromList = false;
            }
        }
    }

    /**
     * FROM などの後ろに書いた、キーワードと同じ名前のエンティティ（Spring Data の例の Order）か。
     * 後ろが BY のとき（ORDER BY）は、エンティティにしない
     */
    private boolean keywordEntity(int index) {
        int next = nextNonSpace(index + 1);
        if (next >= 0 && tokens.get(next).is("BY")) {
            return false;
        }
        return entities.byName(tokens.get(index).text(), preferred, near) != null;
    }

    private void resolveItem(Item item) {
        String text = tokens.get(item.itemIndex).text();
        String[] parts = text.split("\\.");
        if (parts.length > 1 && parts[parts.length - 1].startsWith(TREAT_MARK)) {
            // JOIN TREAT(o.acct AS Checking) c
            item.treat = treated(parts[parts.length - 1]);
            parts = java.util.Arrays.copyOf(parts, parts.length - 1);
        }
        Item owner = parts.length >= 2 ? aliases.get(parts[0].toLowerCase(Locale.ROOT)) : null;
        if (owner != null && owner != item) {
            JpaEntities.Entity cur = owner.entity;
            JpaEntities.Field f = null;
            java.util.Map<String, JpaEntities.Field> embedded = null;
            String table = null;
            // 元の別名のテーブルの列だけでたどる（あいだが埋め込みのフィールドだけの）関連か
            boolean direct = true;
            for (int i = 1; i < parts.length && cur != null; i++) {
                f = embedded != null ? embedded.get(parts[i]) : cur.field(parts[i]);
                if (f == null) {
                    cur = null;
                    continue;
                }
                table = entities.tableOf(f) != null ? entities.tableOf(f) : embedded != null ? table : null;
                if (f.embedded()) {
                    embedded = entities.embeddedFields(f);
                } else if (i < parts.length - 1) {
                    embedded = null;
                    direct = false;
                    cur = f.relation() ? entities.byClass(f.target()) : null;
                }
            }
            JpaEntities.Entity elements = f != null && direct ? entities.elementEntity(owner.entity, f) : null;
            if (elements != null) {
                item.owner = owner.entity;
                item.ownerAlias = owner.alias;
                item.relation = entities.elementRelation(owner.entity, f);
                item.relationTable = table;
                item.entity = elements;
                return;
            }
            if (f != null && f.relation() && entities.byClass(f.target()) != null && direct) {
                item.owner = owner.entity;
                item.ownerAlias = owner.alias;
                item.relation = f;
                item.relationTable = table;
                item.entity = use(entities.byClass(f.target()));
                return;
            }
            if (f != null && f.relation() && entities.byClass(f.target()) != null) {
                // JOIN u.dept.company c のような深い関連は、ON の条件を作らずに関連先のテーブルにする
                item.entity = use(entities.byClass(f.target()));
                notes.add("関連をたどる結合 " + text + " は、結合の条件を作っていません。");
                return;
            }
            notes.add("結合 " + text + " の関連先のエンティティが分からないので、テーブルにできません。");
            return;
        }
        inserting = item.insert;
        item.entity = use(entities.byName(text, preferred, near));
        inserting = false;
        if (item.entity == null) {
            notes.add("エンティティ " + text + " のクラスが読み込んだフォルダに見つからないので、テーブルの名前にできません。");
        }
    }

    /** テーブルとして使うエンティティ。@Table でテーブルの名前を書いていなければ、作った名前を注意に出す */
    private JpaEntities.Entity use(JpaEntities.Entity e) {
        if (e != null && unionParent != null && !inserting && e.className().equals(unionParent.className())) {
            return unionChild;
        }
        if (e != null && !entities.unionEntities(e).isEmpty()) {
            unionParents.add(e);
        }
        String note = e == null ? null : entities.tableNote(e);
        if (note != null) {
            notes.add(note);
        }
        String formula = e == null ? null : entities.formulaNote(e);
        if (formula != null) {
            notes.add(formula);
        }
        String transform = e == null ? null : entities.transformNote(e);
        if (transform != null) {
            notes.add(transform);
        }
        String custom = e == null ? null : entities.customNote(e);
        if (custom != null) {
            notes.add(custom);
        }
        return e;
    }

    /** Hibernate の UPDATE VERSIONED の VERSIONED か */
    private boolean versioned(int index) {
        Token prev = previousWord(index);
        Token next = firstWordAfter(index);
        return tokens.get(index).is("VERSIONED") && prev != null && prev.is("UPDATE") && next != null
                && !next.is("SET");
    }

    /** トークンを問い合わせごとに分ける。副問い合わせと、UNION や INSERT の後ろの SELECT は、別の問い合わせにする */
    private void findScopes() {
        scopes = new int[tokens.size()];
        outerScopes.add(-1);
        java.util.Deque<Integer> stack = new java.util.ArrayDeque<>();
        int current = 0;
        // いまの問い合わせに、もう語を書いているか
        boolean started = false;
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.is("SELECT") && started) {
                outerScopes.add(outerScopes.get(current));
                current = outerScopes.size() - 1;
            }
            scopes[i] = current;
            if (t.kind() == Kind.WORD) {
                started = true;
            } else if (t.text().equals("(")) {
                stack.push(current);
                Token next = firstWordAfter(i);
                if (next != null && (next.is("SELECT") || next.is("FROM"))) {
                    outerScopes.add(current);
                    current = outerScopes.size() - 1;
                    started = false;
                }
            } else if (t.text().equals(")") && !stack.isEmpty()) {
                current = stack.pop();
                started = true;
            }
        }
    }

    /**
     * 別名を付けずに書いた語が指す、別名の無いエンティティ。内側の問い合わせから順に、その名前のフィールドを持つ
     * エンティティを探す。1 つに決まらなければ null
     */
    private Item unaliasedItem(int index, String[] parts) {
        for (int scope = scopes[index]; scope >= 0; scope = outerScopes.get(scope)) {
            List<Item> found = new ArrayList<>();
            for (Item item : unaliased) {
                if (item.entity != null && scopes[item.itemIndex] == scope
                        && (item.entity.field(parts[0]) != null || item.entity.entityName().equals(parts[0]))) {
                    found.add(item);
                }
            }
            if (!found.isEmpty()) {
                return found.size() == 1 ? found.get(0) : null;
            }
        }
        return null;
    }

    private Item itemAt(int index) {
        for (Item item : items) {
            if (item.itemIndex == index) {
                return item;
            }
        }
        return null;
    }

    private Item declaredAt(int index) {
        for (Item item : items) {
            if (item.aliasIndex == index) {
                return item;
            }
        }
        return null;
    }

    private boolean isAliasDeclaration(int index) {
        return declaredAt(index) != null;
    }

    private boolean insideCall(int index) {
        int depth = 0;
        for (int i = index - 1; i >= 0; i--) {
            String s = tokens.get(i).text();
            if (s.equals(")")) {
                depth++;
            } else if (s.equals("(")) {
                if (depth == 0) {
                    return true;
                }
                depth--;
            } else if (tokens.get(i).is("SELECT")) {
                return false;
            }
        }
        return false;
    }

    private boolean isComma(int index) {
        int p = previousNonSpace(index - 1);
        return p >= 0 && tokens.get(p).text().equals(",");
    }

    private boolean followedByDot(int index) {
        return followedBy(index, ".");
    }

    private boolean followedBy(int index, String text) {
        int n = nextNonSpace(index + 1);
        return n >= 0 && tokens.get(n).text().equals(text);
    }

    private boolean precededByDot(int index) {
        int p = previousNonSpace(index - 1);
        return p >= 0 && tokens.get(p).text().equals(".");
    }

    private Token previousWord(int index) {
        int p = previousNonSpace(index - 1);
        return p >= 0 && tokens.get(p).kind() == Kind.WORD ? tokens.get(p) : null;
    }

    private Token firstWord(int from) {
        int i = nextNonSpace(from);
        return i >= 0 && tokens.get(i).kind() == Kind.WORD ? tokens.get(i) : null;
    }

    private Token firstWordAfter(int index) {
        return firstWord(index + 1);
    }

    private int nextNonSpace(int from) {
        for (int i = from; i < tokens.size(); i++) {
            if (tokens.get(i).kind() != Kind.SPACE) {
                return i;
            }
        }
        return -1;
    }

    private int previousNonSpace(int from) {
        for (int i = from; i >= 0; i--) {
            if (tokens.get(i).kind() != Kind.SPACE) {
                return i;
            }
        }
        return -1;
    }

    /** 語（ドットでつないだ名前を 1 つの語にする）、文字列、パラメーター、空白、記号に分ける */
    private static List<Token> tokenize(String s) {
        List<Token> list = new ArrayList<>();
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                int j = i;
                while (j < n && Character.isWhitespace(s.charAt(j))) {
                    j++;
                }
                list.add(new Token(Kind.SPACE, " "));
                i = j;
            } else if (c == '\'' || c == '"' || c == '`') {
                int j = i + 1;
                while (j < n) {
                    if (s.charAt(j) == c) {
                        if (j + 1 < n && s.charAt(j + 1) == c) {
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    j++;
                }
                j = Math.min(j + 1, n);
                list.add(new Token(Kind.STRING, s.substring(i, j)));
                i = j;
            } else if ((c == ':' || c == '?') && i + 1 < n
                    && (Character.isJavaIdentifierPart(s.charAt(i + 1)) || c == '?')) {
                int j = i + 1;
                while (j < n && Character.isJavaIdentifierPart(s.charAt(j))) {
                    j++;
                }
                list.add(new Token(Kind.PARAM, s.substring(i, j)));
                i = j;
            } else if (Character.isJavaIdentifierStart(c)) {
                int j = i;
                while (j < n && (Character.isJavaIdentifierPart(s.charAt(j))
                        || s.charAt(j) == '.' && j + 1 < n && Character.isJavaIdentifierStart(s.charAt(j + 1)))) {
                    j++;
                }
                list.add(new Token(Kind.WORD, s.substring(i, j)));
                i = j;
            } else {
                list.add(new Token(Kind.OTHER, String.valueOf(c)));
                i++;
            }
        }
        return list;
    }
}
