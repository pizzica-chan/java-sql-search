package javasqlsearch.javasrc;

import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * MyBatis-Plus が作る文の、テーブル名の推定。MyBatis-Plus のソース（3.0 のブランチの TableInfoHelper、
 * StringUtils.camelToUnderline、TableName）と同じ規則で、エンティティからテーブル名を作る
 */
public final class MybatisPlusTables {

    /** テーブル名の作り方を Java のコードで変える、MyBatis-Plus の設定 */
    private static final Pattern NAMING_IN_CODE = Pattern.compile(
            "\\b(?:setTablePrefix|setTableFormat|setTableUnderline)\\s*\\(");
    /** 実行するときにテーブル名を変えるプラグイン。変える前のテーブル名はエンティティから作る */
    private static final Pattern DYNAMIC_NAMES = Pattern.compile(
            "DynamicTableName(?:InnerInterceptor|Parser)|TableNameHandler");
    /** 実行するときに文の WHERE などに条件を足すプラグイン（テナントとデータ権限）と、その条件を決める型 */
    private static final Pattern SQL_REWRITERS = Pattern.compile(
            "\\b(?:TenantLine(?:InnerInterceptor|Handler)|DataPermissionInterceptor"
                    + "|(?:Multi)?DataPermissionHandler)\\b");

    /**
     * MyBatis-Plus がエンティティからテーブル名を作る設定（application.yml の mybatis-plus.global-config.db-config）。
     *
     * @param prefix    table-prefix
     * @param underline table-underline（クラス名を小文字とアンダースコアにする）
     * @param schema    schema（テーブル名の前に「schema.」を付ける）
     * @param unknownReason テーブル名を推定できない理由（table-format を書いた、設定ファイルによって値が違う など）。
     *                      推定できるときは null
     */
    public record TableNaming(String prefix, boolean underline, String schema, String unknownReason,
                              ColumnNaming columns) {
        public static final TableNaming DEFAULT = new TableNaming("", true, "", null);

        public TableNaming(String prefix, boolean underline, String schema, String unknownReason) {
            this(prefix, underline, schema, unknownReason, ColumnNaming.DEFAULT);
        }

        public boolean unknown() {
            return unknownReason != null;
        }

        TableNaming asUnknown(String reason) {
            return new TableNaming(prefix, underline, schema, reason, columns);
        }
    }

    /**
     * MyBatis-Plus がエンティティのフィールドから列の名前を作る設定と、論理削除の設定。
     *
     * @param underline      mybatis-plus.configuration.map-underscore-to-camel-case（userName を user_name にする）
     * @param logicField     db-config の logic-delete-field（論理削除に使うフィールドの名前）。無ければ空文字
     * @param logicDelete    db-config の logic-delete-value（削除したときの値）
     * @param logicNotDelete db-config の logic-not-delete-value（削除していないときの値）
     * @param unknownReason  列の名前の作り方が分からない理由（column-format を書いた など）。分かるときは null
     */
    public record ColumnNaming(boolean underline, String logicField, String logicDelete, String logicNotDelete,
                               String unknownReason) {
        public static final ColumnNaming DEFAULT = new ColumnNaming(true, "", "1", "0", null);
    }

    /**
     * MyBatis-Plus がエンティティから作る文の、テーブルと列。
     *
     * @param name           エンティティの単純名
     * @param table          テーブル名（小文字）
     * @param idColumn       主キーの列（@TableId のフィールドか、id という名前のフィールドの列）。無ければ null
     * @param columns        主キーを除く列（フィールドの順）
     * @param selectColumns  select の列（主キーと、@TableField(select = false) を除いた列）
     * @param logicColumn    論理削除の列。無ければ null
     * @param logicDelete    論理削除で、削除したときの値（SQL に書く形）
     * @param logicNotDelete 論理削除で、削除していないときの値（SQL に書く形）
     * @param versionColumn  楽観ロックの列（@Version）。無ければ null
     * @param insertColumns  insert の列（主キーと、挿入しない設定の列を除く）
     * @param sets           update の SET に書く式（論理削除の列と、更新しない設定の列を除く）
     * @param deleteSets     論理削除の UPDATE で、一緒に値を入れる列（@TableField の fill が更新のとき）の式
     * @param orderBy        @OrderBy の ORDER BY に書く列と向き。無ければ空文字
     * @param properties     フィールドの名前（小文字）から列。主キーと論理削除の列も含む
     * @param classNames     エンティティと、その親クラスの単純名
     * @param notes          列を読み切れなかったこと（親クラスのソースが無い など）
     */
    public record Entity(String name, String table, String idColumn, List<String> columns, List<String> selectColumns,
                         String logicColumn, String logicDelete, String logicNotDelete, String versionColumn,
                         List<String> insertColumns, List<String> sets, List<String> deleteSets,
                         String orderBy, Map<String, String> properties, Set<String> classNames,
                         List<String> notes) {
    }

    private MybatisPlusTables() {
    }

    /** ソースがテーブル名の作り方を Java のコードで変えているか（setTablePrefix、DbConfig の setSchema など） */
    static boolean setsNamingInCode(String text) {
        if (!NAMING_IN_CODE.matcher(text).find() && !(text.contains("DbConfig") && text.contains("setSchema("))) {
            return false;
        }
        String code = withoutComments(text);
        return NAMING_IN_CODE.matcher(code).find() || code.contains("DbConfig") && code.contains("setSchema(");
    }

    /**
     * ソースが、実行するときにテーブル名を変えるプラグイン（DynamicTableNameInnerInterceptor など）を使っているか。
     * コメントに書いた名前（設定のクラスの説明にある「DynamicTableNameInnerInterceptor 动态表名插件」など）は見ない
     */
    static boolean dynamicTableNames(String text) {
        return DYNAMIC_NAMES.matcher(text).find() && DYNAMIC_NAMES.matcher(withoutComments(text)).find();
    }

    /**
     * ソースが、実行するときに文の WHERE などに条件を足すプラグイン（TenantLineInnerInterceptor など）を使っていれば、
     * その型の名前。使っていなければ null。コメントに書いた名前は見ない
     */
    static String sqlRewriter(String text) {
        if (!text.contains("com.baomidou") || !SQL_REWRITERS.matcher(text).find()) {
            return null;
        }
        java.util.regex.Matcher m = SQL_REWRITERS.matcher(withoutComments(text));
        return m.find() ? m.group() : null;
    }

    /** Java のソースから、行末までのコメントと範囲のコメントを除いたもの。文字列と文字のリテラルの中はそのままにする */
    static String withoutComments(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '/' && i + 1 < text.length() && text.charAt(i + 1) == '/') {
                while (i < text.length() && text.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '/' && i + 1 < text.length() && text.charAt(i + 1) == '*') {
                int end = text.indexOf("*/", i + 2);
                i = end < 0 ? text.length() : end + 2;
                out.append(' ');
            } else if (c == '"' || c == '\'') {
                int start = i++;
                while (i < text.length() && text.charAt(i) != c && text.charAt(i) != '\n') {
                    i += text.charAt(i) == '\\' ? 2 : 1;
                }
                i = Math.min(i + 1, text.length());
                out.append(text, start, i);
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /**
     * エンティティのテーブル名を推定する。エンティティの @TableName の値か、無ければクラス名を小文字とアンダースコアにした名前
     * （UserInfo なら user_info）に、table-prefix を付ける（@TableName に名前を書いたときは keepGlobalPrefix = true のときだけ）。
     * schema（@TableName の schema か、application.yml などの schema）があれば、前に「schema.」を付ける。
     * 設定から推定できないとき、エンティティのソースが無いとき、@TableName の値が決まらない式や ${...} で書いたときは null
     *
     * @param entity        エンティティの単純名
     * @param entityPackage エンティティのパッケージ（同じ単純名のクラスが複数あるときに優先する）
     */
    static String table(JavaSources sources, String entity, String entityPackage, TableNaming naming) {
        if (naming.unknown() || entity == null) {
            return null;
        }
        Optional<JavaSources.TypeLocation> loc;
        try {
            loc = sources.findType(entity, entityPackage);
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            return null;
        }
        if (loc.isEmpty()) {
            return null;
        }
        TypeDeclaration<?> type = loc.get().type();
        String value = null;
        String schema = null;
        boolean keepPrefix = false;
        for (AnnotationExpr a : type.getAnnotations()) {
            String an = a.getNameAsString();
            if (!an.equals("TableName") && !an.endsWith(".TableName")) {
                continue;
            }
            Expression v = null;
            Expression s = null;
            if (a instanceof SingleMemberAnnotationExpr single) {
                v = single.getMemberValue();
            } else if (a instanceof NormalAnnotationExpr normal) {
                for (MemberValuePair pair : normal.getPairs()) {
                    switch (pair.getNameAsString()) {
                        case "value" -> v = pair.getValue();
                        case "schema" -> s = pair.getValue();
                        case "keepGlobalPrefix" -> {
                            if (!(pair.getValue() instanceof BooleanLiteralExpr b)) {
                                return null;
                            }
                            keepPrefix = b.getValue();
                        }
                        default -> {
                        }
                    }
                }
            }
            // 値の決まらない式や ${...} で書いた名前は推定しない
            if (v != null) {
                value = literal(v, sources, loc.get());
                if (value == null) {
                    return null;
                }
            }
            if (s != null) {
                schema = literal(s, sources, loc.get());
                if (schema == null) {
                    return null;
                }
            }
        }
        String name;
        boolean prefix = true;
        if (value != null && !value.isEmpty()) {
            name = value;
            prefix = keepPrefix;
        } else {
            name = naming.underline() ? camelToUnderline(type.getNameAsString()) : type.getNameAsString();
        }
        if (prefix && !naming.prefix().isBlank()) {
            name = naming.prefix() + name;
        }
        if (schema == null || schema.isEmpty()) {
            schema = naming.schema().trim();
        }
        if (!schema.isEmpty()) {
            name = schema + "." + name;
        }
        return name.toLowerCase(Locale.ROOT);
    }

    /**
     * エンティティのテーブルと列を、MyBatis-Plus と同じ規則（3.0 のブランチの TableInfoHelper）で推定する。
     * static と transient のフィールド、@TableField(exist = false) のフィールドは列にしない。列の名前は @TableId か
     * @TableField の value か、無ければフィールド名を（map-underscore-to-camel-case が true なら）小文字とアンダースコアに
     * したもの。親クラスのフィールドも列にする。テーブルか列の名前を推定できなければ null
     */
    static Entity entity(JavaSources sources, String entity, String entityPackage, TableNaming naming) {
        String table = table(sources, entity, entityPackage, naming);
        ColumnNaming cn = naming.columns();
        if (table == null || cn.unknownReason() != null) {
            return null;
        }
        Optional<JavaSources.TypeLocation> loc;
        try {
            loc = sources.findType(entity, entityPackage);
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            return null;
        }
        if (loc.isEmpty()) {
            return null;
        }
        String idColumn = null;
        String idFieldColumn = null;
        List<String> columns = new ArrayList<>();
        List<String> select = new ArrayList<>();
        String logicColumn = null;
        String logicDelete = null;
        String logicNotDelete = null;
        String versionColumn = null;
        List<String> notes = new ArrayList<>();
        Set<String> seenFields = new HashSet<>();
        // @TableName の excludeProperty に書いたフィールドは列にしない
        Set<String> excluded = excluded(loc.get(), sources);
        Set<String> notInserted = new HashSet<>();
        Set<String> notUpdated = new HashSet<>();
        Map<String, String> updates = new HashMap<>();
        List<String> filled = new ArrayList<>();
        TreeMap<Integer, List<String>> orders = new TreeMap<>();
        boolean annotatedLogic = false;
        Map<String, String> properties = new HashMap<>();
        Set<String> classNames = new HashSet<>();
        JavaSources.TypeLocation cur = loc.get();
        for (int depth = 0; cur != null && depth < 10; depth++) {
            classNames.add(cur.type().getNameAsString());
            for (FieldDeclaration f : cur.type().getFields()) {
                if (f.isStatic() || f.hasModifier(Modifier.Keyword.TRANSIENT)) {
                    continue;
                }
                for (VariableDeclarator v : f.getVariables()) {
                    String field = v.getNameAsString();
                    // 子クラスで同じ名前のフィールドを宣言していれば、親クラスのフィールドは使わない
                    if (!seenFields.add(field) || excluded.contains(field)) {
                        continue;
                    }
                    String update = null;
                    String strategies = "";
                    String fill = "";
                    int sort = Short.MAX_VALUE;
                    boolean ordered = false;
                    boolean asc = false;
                    String column = cn.underline() ? camelToUnderline(field) : field;
                    boolean isId = false;
                    boolean selectable = true;
                    boolean isLogic = !cn.logicField().isEmpty() && field.equals(cn.logicField());
                    boolean isVersion = false;
                    for (AnnotationExpr a : f.getAnnotations()) {
                        String an = a.getNameAsString();
                        an = an.substring(an.lastIndexOf('.') + 1);
                        switch (an) {
                            case "TableId" -> {
                                isId = true;
                                String value = member(a, "value", sources, cur);
                                if (value == null) {
                                    return null;
                                }
                                if (!value.isEmpty()) {
                                    column = value;
                                }
                            }
                            case "TableField" -> {
                                String exist = rawMember(a, "exist");
                                if ("false".equals(exist)) {
                                    column = null;
                                    break;
                                }
                                String value = member(a, "value", sources, cur);
                                if (value == null) {
                                    return null;
                                }
                                if (!value.isEmpty()) {
                                    column = value;
                                }
                                selectable = !"false".equals(rawMember(a, "select"));
                                update = member(a, "update", sources, cur);
                                fill = String.valueOf(rawMember(a, "fill"));
                                strategies = a.toString().replaceAll("\\s", "");
                            }
                            case "TableLogic" -> {
                                isLogic = true;
                                if (!annotatedLogic) {
                                    // 設定の logic-delete-field より、アノテーションを書いたフィールドを使う
                                    annotatedLogic = true;
                                    logicColumn = null;
                                }
                                logicDelete = member(a, "delval", sources, cur);
                                logicNotDelete = member(a, "value", sources, cur);
                            }
                            case "Version" -> isVersion = true;
                            case "OrderBy" -> {
                                ordered = true;
                                asc = "true".equals(rawMember(a, "asc"));
                                String at = rawMember(a, "sort");
                                sort = at != null && at.matches("-?\\d{1,9}") ? Integer.parseInt(at) : sort;
                            }
                            default -> {
                            }
                        }
                        if (column == null) {
                            break;
                        }
                    }
                    if (column == null) {
                        continue;
                    }
                    column = column.toLowerCase(Locale.ROOT);
                    properties.putIfAbsent(field.toLowerCase(Locale.ROOT), column);
                    if (isLogic && logicColumn == null) {
                        logicColumn = column;
                    }
                    if (isVersion && versionColumn == null) {
                        versionColumn = column;
                    }
                    if (isId) {
                        if (idColumn == null) {
                            idColumn = column;
                        }
                        continue;
                    }
                    if (field.equals("id") && idFieldColumn == null) {
                        idFieldColumn = column;
                        continue;
                    }
                    if (NO_INSERT.matcher(strategies).find()) {
                        notInserted.add(column);
                    }
                    if (NO_UPDATE.matcher(strategies).find()) {
                        notUpdated.add(column);
                    } else if (fill.endsWith("UPDATE")) {
                        filled.add(column);
                    }
                    if (update != null && !update.isEmpty()) {
                        // update = "%s + 1" の %s は列の名前になる
                        updates.put(column, update.replace("%s", column));
                    }
                    if (ordered) {
                        orders.computeIfAbsent(sort, k -> new ArrayList<>()).add(column + (asc ? " ASC" : " DESC"));
                    }
                    columns.add(column);
                    if (selectable) {
                        select.add(column);
                    }
                }
            }
            cur = parent(sources, cur, notes);
        }
        if (idColumn == null) {
            idColumn = idFieldColumn;
        } else if (idFieldColumn != null) {
            // @TableId を書いたほかのフィールドがあれば、id という名前のフィールドはふつうの列
            columns.add(0, idFieldColumn);
            select.add(0, idFieldColumn);
        }
        String delete = logicDelete != null && !logicDelete.isEmpty() ? logicDelete : cn.logicDelete();
        String notDelete = logicNotDelete != null && !logicNotDelete.isEmpty() ? logicNotDelete : cn.logicNotDelete();
        String logic = logicColumn;
        return new Entity(loc.get().type().getNameAsString(), table, idColumn, List.copyOf(columns),
                List.copyOf(select), logicColumn, sqlValue(delete), sqlValue(notDelete), versionColumn,
                columns.stream().filter(c -> !notInserted.contains(c)).toList(),
                columns.stream().filter(c -> !c.equals(logic) && !notUpdated.contains(c))
                        .map(c -> c + " = " + updates.getOrDefault(c, "?")).toList(),
                filled.stream().filter(c -> !c.equals(logic)).map(c -> c + " = " + updates.getOrDefault(c, "?")).toList(),
                orders.values().stream().flatMap(List::stream).collect(java.util.stream.Collectors.joining(", ")),
                Map.copyOf(properties), Set.copyOf(classNames), List.copyOf(notes));
    }

    /** 挿入しない設定（insertStrategy か、古いバージョンの strategy が NEVER）と、更新しない設定 */
    private static final Pattern NO_INSERT = Pattern.compile("\\b(?:insertStrategy|strategy)=(?:\\w+\\.)*NEVER\\b");
    private static final Pattern NO_UPDATE = Pattern.compile("\\b(?:updateStrategy|strategy)=(?:\\w+\\.)*NEVER\\b");

    /** @TableName の excludeProperty に書いたフィールドの名前 */
    private static Set<String> excluded(JavaSources.TypeLocation loc, JavaSources sources) {
        Set<String> out = new HashSet<>();
        for (AnnotationExpr a : loc.type().getAnnotations()) {
            if (a instanceof NormalAnnotationExpr normal && a.getName().getIdentifier().equals("TableName")) {
                for (MemberValuePair pair : normal.getPairs()) {
                    if (pair.getNameAsString().equals("excludeProperty")) {
                        List<Expression> values = pair.getValue() instanceof ArrayInitializerExpr arr
                                ? new ArrayList<>(arr.getValues()) : List.of(pair.getValue());
                        values.forEach(v -> out.add(literal(v, sources, loc)));
                    }
                }
            }
        }
        return out;
    }

    /** 論理削除の値を SQL に書く形にする。数と null と関数（now() など）はそのまま、ほかは引用符で囲む */
    private static String sqlValue(String value) {
        if (value.matches("-?\\d+(\\.\\d+)?") || value.equalsIgnoreCase("null") || value.endsWith(")")
                || value.startsWith("'")) {
            return value;
        }
        return "'" + value.replace("'", "''") + "'";
    }

    /** 親クラスの宣言。Object か、ソースが無ければ null（ソースが無いときは notes に書く） */
    private static JavaSources.TypeLocation parent(JavaSources sources, JavaSources.TypeLocation loc,
                                                   List<String> notes) {
        if (!(loc.type() instanceof ClassOrInterfaceDeclaration c) || c.getExtendedTypes().isEmpty()) {
            return null;
        }
        String name = c.getExtendedTypes(0).getNameAsString();
        String imported = Imports.of(loc.unit()).single(name);
        String pkg = imported != null && imported.contains(".") ? imported.substring(0, imported.lastIndexOf('.'))
                : loc.unit().getPackageDeclaration().map(d -> d.getNameAsString()).orElse("");
        Optional<JavaSources.TypeLocation> parent;
        try {
            parent = sources.findType(name, pkg);
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            parent = Optional.empty();
        }
        if (parent.isEmpty()) {
            if (!name.equals("Object") && !(imported != null && imported.startsWith("com.baomidou."))) {
                notes.add("親クラス " + name + " のソースが無いので、そのフィールドの列は入っていません。");
            }
            return null;
        }
        return parent.get();
    }

    /** アノテーションの文字列の値（@TableId("uid") と @TableId(value = "uid")）。書いていなければ空文字、値が決まらなければ null */
    private static String member(AnnotationExpr a, String name, JavaSources sources, JavaSources.TypeLocation loc) {
        Expression e = null;
        if (a instanceof SingleMemberAnnotationExpr single) {
            e = name.equals("value") ? single.getMemberValue() : null;
        } else if (a instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair pair : normal.getPairs()) {
                if (pair.getNameAsString().equals(name)) {
                    e = pair.getValue();
                }
            }
        }
        if (e == null) {
            return "";
        }
        return literal(e, sources, loc);
    }

    /** アノテーションの値を、書いたままの文字列で（exist = false の false）。書いていなければ null */
    private static String rawMember(AnnotationExpr a, String name) {
        if (a instanceof NormalAnnotationExpr normal) {
            for (MemberValuePair pair : normal.getPairs()) {
                if (pair.getNameAsString().equals(name)) {
                    return pair.getValue().toString();
                }
            }
        }
        return null;
    }

    /** 文字列のリテラルか、定数とその連結の値（前後の空白を除く）。値が決まらないか、${...} を含めば null */
    private static String literal(Expression e, JavaSources sources, JavaSources.TypeLocation loc) {
        String value = e instanceof StringLiteralExpr str ? str.getValue()
                : new ExprEvaluator(sources).eval(e, new ExprEvaluator.Ctx(loc.unit(), loc.type(), null));
        return value == null || value.contains("${") ? null : value.trim();
    }

    /** MyBatis-Plus の StringUtils.camelToUnderline と同じく、2 文字目からの大文字の前に _ を入れて小文字にする */
    static String camelToUnderline(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c) && i > 0) {
                sb.append('_');
            }
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }
}
