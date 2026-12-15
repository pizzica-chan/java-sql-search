package mybatissqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * JPA のエンティティ（@Entity のクラス）と、エンティティ名、テーブル名、フィールドと列の名前の対応。
 * JPQL をテーブルと列の SQL に置き換えるのと、Spring Data JPA のメソッドの名前から SQL を作るのに使う。
 *
 * <p>@Table や @Column で名前を書いていないときの名前は、Hibernate の命名規則で決める。Spring Boot のアプリでは、
 * Spring Boot の既定（CamelCaseToUnderscoresNamingStrategy）と同じく、userName を user_name にする。
 * 設定で PhysicalNamingStrategyStandardImpl を使うときは、書いたままの名前にする。
 */
public final class JpaEntities {

    /** エンティティ、埋め込みのクラス、共通のフィールドを持つ親クラスのアノテーション */
    private static final Set<String> ENTITY_MARKS = Set.of("Entity", "Embeddable", "MappedSuperclass");
    /** ほかのエンティティとの関連を表すアノテーション */
    private static final Set<String> RELATIONS = Set.of("ManyToOne", "OneToOne", "OneToMany", "ManyToMany");
    private static final Set<String> COLLECTIONS = Set.of("List", "Set", "Collection", "SortedSet", "Iterable",
            "ArrayList", "HashSet", "LinkedHashSet", "TreeSet", "LinkedList");

    /**
     * エンティティの 1 つのフィールド。
     *
     * @param name       フィールドの名前
     * @param column     列の名前。関連（ManyToOne など）では外部キーの列。外部キーを持たない関連では null
     * @param target     関連先か埋め込みのクラスの完全な名前。それ以外は null
     * @param collection コレクションか（OneToMany、ManyToMany、要素のコレクション）
     * @param embedded   埋め込みのクラスのフィールドか（@Embedded、@EmbeddedId）
     * @param mappedBy   OneToMany などの mappedBy に書いた、関連先のフィールドの名前。無ければ null
     * @param joinTable  ManyToMany の結合のテーブル。無ければ null
     */
    public record Field(String name, String column, String target, boolean collection, boolean embedded,
                        String mappedBy, String joinTable) {
        public boolean relation() {
            return target != null && !embedded;
        }
    }

    /**
     * @param className  クラスの完全な名前
     * @param entityName JPQL で使うエンティティの名前（@Entity(name = ...) か、クラスの単純名）
     * @param table      テーブル名。@Table が無ければ命名規則で作った名前
     * @param tableNamed @Table でテーブル名を書いたか
     * @param fields     フィールド（親クラスのものを含む）。名前で引く
     * @param file       クラスを書いたファイル
     */
    public record Entity(String className, String entityName, String table, boolean tableNamed,
                         Map<String, Field> fields, Path file) {
        /** 主キーのフィールド。無ければ null */
        public Field idField() {
            return fields.get(ID_KEY);
        }

        public Field field(String name) {
            return ID_KEY.equals(name) ? null : fields.get(name);
        }
    }

    /** fields の中で主キーを指すための名前（Java のフィールドの名前には使えない文字を含める） */
    private static final String ID_KEY = "#id";

    private final JavaSources sources;
    private final ExprEvaluator evaluator;
    private final boolean snakeCase;
    private final Map<String, Entity> byClass = new LinkedHashMap<>();
    private final Map<String, Entity> byName = new HashMap<>();
    /** 埋め込みのクラスと共通の親クラス（完全な名前から、そのクラス） */
    private final Map<String, JavaSources.TypeLocation> parts = new HashMap<>();

    /**
     * @param snakeCase 名前を書いていないテーブルと列を、userName から user_name のように作るか
     */
    public JpaEntities(JavaSources sources, List<Path> javaFiles, boolean snakeCase) {
        this.sources = sources;
        this.evaluator = new ExprEvaluator(sources);
        this.snakeCase = snakeCase;
        List<JavaSources.TypeLocation> entities = new ArrayList<>();
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            if (!text.contains("persistence") || !(text.contains("@Entity") || text.contains("@Embeddable")
                    || text.contains("@MappedSuperclass"))) {
                continue;
            }
            Optional<CompilationUnit> unit;
            try {
                unit = sources.parse(file);
            } catch (RuntimeException | StackOverflowError e) {
                continue;
            }
            if (unit.isEmpty()) {
                continue;
            }
            for (TypeDeclaration<?> t : unit.get().findAll(TypeDeclaration.class)) {
                String mark = mark(t);
                if (mark == null) {
                    continue;
                }
                JavaSources.TypeLocation loc = new JavaSources.TypeLocation(file, unit.get(), t);
                if (mark.equals("Entity")) {
                    entities.add(loc);
                } else {
                    parts.put(JavaMapperReader.namespace(unit.get(), t).replace('$', '.'), loc);
                }
            }
        }
        for (JavaSources.TypeLocation loc : entities) {
            Entity e = read(loc);
            byClass.put(e.className(), e);
            byName.putIfAbsent(e.entityName(), e);
        }
    }

    /** 名前を書いていないテーブルと列の名前の作り方の説明 */
    public String namingLabel() {
        return snakeCase ? "Spring Boot の既定の命名規則で、userName を user_name のようにして" : "クラスとフィールドの名前のままで";
    }

    /** エンティティが 1 つも無いか */
    public boolean isEmpty() {
        return byClass.isEmpty();
    }

    /** JPQL のエンティティ名か、クラスの単純名か完全な名前で探す */
    public Entity byName(String name) {
        Entity e = byName.get(name);
        if (e != null) {
            return e;
        }
        e = byClass.get(name);
        if (e != null) {
            return e;
        }
        for (Entity x : byClass.values()) {
            if (x.className().endsWith("." + name) || x.className().equals(name)) {
                return x;
            }
        }
        return null;
    }

    /** クラスの完全な名前で探す */
    public Entity byClass(String className) {
        return className == null ? null : byClass.get(className);
    }

    /** ソースに書いた型の名前（単純名か完全な名前）を、その場所の import から探す */
    public Entity resolve(String typeName, CompilationUnit unit) {
        if (typeName == null) {
            return null;
        }
        String name = stripGenerics(typeName);
        Entity direct = byClass.get(name);
        if (direct != null) {
            return direct;
        }
        String full = Imports.of(unit).resolve(name.replaceFirst("^.*\\.", ""), byClass::containsKey);
        return full != null ? byClass.get(full) : byName(name.replaceFirst("^.*\\.", ""));
    }

    private static String mark(TypeDeclaration<?> t) {
        for (AnnotationExpr a : t.getAnnotations()) {
            String n = a.getName().getIdentifier();
            if (ENTITY_MARKS.contains(n)) {
                return n;
            }
        }
        return null;
    }

    private Entity read(JavaSources.TypeLocation loc) {
        TypeDeclaration<?> t = loc.type();
        CompilationUnit unit = loc.unit();
        String className = JavaMapperReader.namespace(unit, t).replace('$', '.');
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, t, null);
        String entityName = annotation(t.getAnnotations(), "Entity")
                .flatMap(a -> JavaMapperReader.member(a, "name")).map(e -> evaluator.eval(e, ctx))
                .filter(s -> !s.isBlank()).orElse(t.getNameAsString());
        String table = null;
        Optional<AnnotationExpr> tableAnn = annotation(t.getAnnotations(), "Table");
        if (tableAnn.isPresent()) {
            String name = JavaMapperReader.member(tableAnn.get(), "name").map(e -> unquote(evaluator.eval(e, ctx)))
                    .orElse("");
            String schema = JavaMapperReader.member(tableAnn.get(), "schema").map(e -> unquote(evaluator.eval(e, ctx)))
                    .orElse("");
            if (!name.isBlank()) {
                table = schema.isBlank() ? name : schema + "." + name;
            }
        }
        boolean named = table != null;
        if (table == null) {
            // 継承の SINGLE_TABLE では、子のエンティティも親のテーブルを使う
            table = inheritedTable(loc);
            named = table != null;
        }
        if (table == null) {
            table = physical(entityName);
        }
        Map<String, Field> fields = new LinkedHashMap<>();
        collectFields(loc, fields, new java.util.HashSet<>());
        return new Entity(className, entityName, table, named, fields, loc.file());
    }

    /** 親のエンティティが継承の SINGLE_TABLE（既定）なら、そのテーブル。そうでなければ null */
    private String inheritedTable(JavaSources.TypeLocation loc) {
        JavaSources.TypeLocation cur = loc;
        for (int depth = 0; depth < 10; depth++) {
            JavaSources.TypeLocation parent = parent(cur).orElse(null);
            if (parent == null) {
                return null;
            }
            List<AnnotationExpr> anns = parent.type().getAnnotations();
            if (annotation(anns, "Entity").isEmpty()) {
                cur = parent;
                continue;
            }
            Optional<AnnotationExpr> inh = annotation(anns, "Inheritance");
            if (inh.isPresent() && !inh.get().toString().contains("SINGLE_TABLE")) {
                return null;
            }
            Entity p = read(parent);
            return p.table();
        }
        return null;
    }

    private Optional<JavaSources.TypeLocation> parent(JavaSources.TypeLocation loc) {
        if (!(loc.type() instanceof ClassOrInterfaceDeclaration c) || c.getExtendedTypes().isEmpty()) {
            return Optional.empty();
        }
        return evaluator.resolveType(c.getExtendedTypes(0).getNameWithScope(),
                new ExprEvaluator.Ctx(loc.unit(), loc.type(), null));
    }

    /** 親クラス（@MappedSuperclass と @Entity）のフィールドから順に集める */
    private void collectFields(JavaSources.TypeLocation loc, Map<String, Field> out, Set<TypeDeclaration<?>> seen) {
        if (!seen.add(loc.type())) {
            return;
        }
        parent(loc).ifPresent(p -> collectFields(p, out, seen));
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(loc.unit(), loc.type(), null);
        boolean propertyAccess = loc.type().getMembers().stream().noneMatch(m -> m instanceof FieldDeclaration)
                && !loc.type().getMethods().isEmpty();
        if (propertyAccess) {
            return;
        }
        for (FieldDeclaration fd : loc.type().getFields()) {
            if (fd.isStatic() || fd.isTransient() || annotation(fd.getAnnotations(), "Transient").isPresent()) {
                continue;
            }
            for (VariableDeclarator v : fd.getVariables()) {
                Field f = field(fd, v, loc.unit(), ctx);
                out.put(f.name(), f);
                if (annotation(fd.getAnnotations(), "Id").isPresent()
                        || annotation(fd.getAnnotations(), "EmbeddedId").isPresent()) {
                    out.put(ID_KEY, f);
                }
            }
        }
    }

    private Field field(FieldDeclaration fd, VariableDeclarator v, CompilationUnit unit, ExprEvaluator.Ctx ctx) {
        List<AnnotationExpr> anns = fd.getAnnotations();
        String name = v.getNameAsString();
        Type type = v.getType();
        String relation = null;
        for (AnnotationExpr a : anns) {
            if (RELATIONS.contains(a.getName().getIdentifier())) {
                relation = a.getName().getIdentifier();
            }
        }
        boolean embedded = annotation(anns, "Embedded").isPresent() || annotation(anns, "EmbeddedId").isPresent();
        String elementType = elementType(type);
        boolean collection = elementType != null;
        String typeName = collection ? elementType : stripGenerics(type.asString());
        if (!embedded && relation == null && parts.containsKey(qualify(typeName, unit, parts.keySet()))) {
            // @Embedded を付けなくても、@Embeddable のクラスの型のフィールドは埋め込みになる
            embedded = true;
        }
        if (embedded) {
            return new Field(name, null, qualify(typeName, unit, parts.keySet()), false, true, null, null);
        }
        if (relation != null) {
            String mappedBy = annotation(anns, relation).flatMap(a -> JavaMapperReader.member(a, "mappedBy"))
                    .map(e -> evaluator.eval(e, ctx)).filter(s -> !s.isBlank()).orElse(null);
            String target = annotation(anns, relation).flatMap(a -> JavaMapperReader.member(a, "targetEntity"))
                    .map(e -> e.toString().replaceFirst("\\.class$", "")).orElse(typeName);
            String joinTable = annotation(anns, "JoinTable").flatMap(a -> JavaMapperReader.member(a, "name"))
                    .map(e -> unquote(evaluator.eval(e, ctx))).orElse(null);
            String column = null;
            if (mappedBy == null && !relation.endsWith("ToMany")) {
                column = annotation(anns, "JoinColumn").flatMap(a -> JavaMapperReader.member(a, "name"))
                        .map(e -> unquote(evaluator.eval(e, ctx))).filter(s -> !s.isBlank())
                        .orElse(physical(name) + "_id");
            }
            String targetClass = qualifyEntity(target, unit);
            return new Field(name, column, targetClass, relation.endsWith("ToMany"), false, mappedBy, joinTable);
        }
        String column = annotation(anns, "Column").flatMap(a -> JavaMapperReader.member(a, "name"))
                .map(e -> unquote(evaluator.eval(e, ctx))).filter(s -> !s.isBlank()).orElse(physical(name));
        // @ElementCollection などの要素のコレクションは、ほかのテーブルに入る
        return new Field(name, collection ? null : column, null, collection, false, null, null);
    }

    /**
     * 多対多の関連の結合のテーブル。
     *
     * @param table        テーブルの名前
     * @param owningColumn 関連を持つ側（mappedBy を書かない側）のエンティティを指す列
     * @param otherColumn  関連先のエンティティを指す列
     * @param named        @JoinTable でテーブルの名前を書いたか
     */
    public record JoinTable(String table, String owningColumn, String otherColumn, boolean named) {
    }

    /**
     * 多対多の関連 f の結合のテーブル。名前を書いていなければ、JPA の既定の名前で作る
     *
     * @param owning 関連 f を持つエンティティ
     * @param other  関連先のエンティティ
     */
    public JoinTable joinTable(Entity owning, Field f, Entity other) {
        String table = f.joinTable() != null ? f.joinTable() : physical(owning.table() + "_" + other.table());
        return new JoinTable(table, physical(owning.entityName()) + "_" + idColumn(owning),
                physical(f.name()) + "_" + idColumn(other), f.joinTable() != null);
    }

    /** 主キーの列。主キーが分からないときと、@EmbeddedId のときは id にする */
    public static String idColumn(Entity e) {
        if (e == null || e.idField() == null) {
            return "id";
        }
        Field id = e.idField();
        return id.column() != null ? id.column() : "id";
    }

    /** 主キーの列のすべて。@EmbeddedId では埋め込みのクラスの列を並べる */
    public List<String> idColumns(Entity e) {
        Field id = e.idField();
        if (id != null && id.embedded()) {
            List<String> out = columns(embeddedFields(id));
            if (!out.isEmpty()) {
                return out;
            }
        }
        return List.of(idColumn(e));
    }

    /** エンティティの行の列（埋め込みのクラスの列と、ManyToOne などの外部キーの列を含む） */
    public List<String> columns(Entity e) {
        Map<String, Field> fields = new LinkedHashMap<>(e.fields());
        fields.remove(ID_KEY);
        return columns(fields);
    }

    private List<String> columns(Map<String, Field> fields) {
        List<String> out = new ArrayList<>();
        for (Field f : fields.values()) {
            if (f.embedded()) {
                for (String c : columns(embeddedFields(f))) {
                    if (!out.contains(c)) {
                        out.add(c);
                    }
                }
            } else if (f.column() != null && !out.contains(f.column())) {
                out.add(f.column());
            }
        }
        return out;
    }

    /** @Table でテーブルの名前を書いていないエンティティで、テーブルの名前を作ったことを知らせる注意。書いていれば null */
    public String tableNote(Entity e) {
        return e.tableNamed() ? null : "エンティティ " + e.entityName() + " は @Table でテーブルの名前を書いていないので、"
                + namingLabel() + "テーブルの名前を " + e.table() + " としました。";
    }

    /** 埋め込みのクラスのフィールド（その中の列）。クラスが見つからなければ空 */
    public Map<String, Field> embeddedFields(Field f) {
        JavaSources.TypeLocation loc = f.target() == null ? null : parts.get(f.target());
        if (loc == null) {
            return Map.of();
        }
        Map<String, Field> out = new LinkedHashMap<>();
        collectFields(loc, out, new java.util.HashSet<>());
        out.remove(ID_KEY);
        return out;
    }

    /** 関連先のエンティティの名前をパッケージ付きにする。まだエンティティを読み終えていないので、ファイルの場所で決める */
    private String qualifyEntity(String simple, CompilationUnit unit) {
        String name = stripGenerics(simple);
        if (name.contains(".")) {
            return name;
        }
        Imports imports = Imports.of(unit);
        String single = imports.single(name);
        if (single != null) {
            return single;
        }
        if (sources.hasTypeFile(imports.pkg(), name)) {
            return imports.samePackage(name);
        }
        for (String star : imports.stars()) {
            if (sources.hasTypeFile(star, name)) {
                return star + "." + name;
            }
        }
        return imports.samePackage(name);
    }

    private static String qualify(String simple, CompilationUnit unit, Set<String> known) {
        if (known.contains(simple)) {
            return simple;
        }
        String full = Imports.of(unit).resolve(simple.replaceFirst("^.*\\.", ""), known::contains);
        if (full != null) {
            return full;
        }
        for (String k : known) {
            if (k.endsWith("." + simple)) {
                return k;
            }
        }
        return simple;
    }

    /** List&lt;Order&gt; などのコレクションの要素の型。コレクションでなければ null */
    private static String elementType(Type type) {
        if (type instanceof ClassOrInterfaceType c && COLLECTIONS.contains(c.getNameAsString())
                && c.getTypeArguments().isPresent() && c.getTypeArguments().get().size() == 1) {
            return stripGenerics(c.getTypeArguments().get().get(0).asString());
        }
        if (type instanceof ClassOrInterfaceType c && c.getNameAsString().equals("Map")
                && c.getTypeArguments().isPresent() && c.getTypeArguments().get().size() == 2) {
            return stripGenerics(c.getTypeArguments().get().get(1).asString());
        }
        return null;
    }

    private static String stripGenerics(String type) {
        int lt = type.indexOf('<');
        return (lt < 0 ? type : type.substring(0, lt)).trim();
    }

    private static Optional<AnnotationExpr> annotation(List<AnnotationExpr> anns, String name) {
        for (AnnotationExpr a : anns) {
            if (a.getName().getIdentifier().equals(name)) {
                return Optional.of(a);
            }
        }
        return Optional.empty();
    }

    /** Hibernate の引用符（`name` と \"name\"）を外す */
    private static String unquote(String name) {
        String s = name.trim();
        if (s.length() >= 2 && (s.startsWith("`") && s.endsWith("`") || s.startsWith("\"") && s.endsWith("\""))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    /** 名前を書いていないテーブルと列の名前を、命名規則で作る */
    public String physical(String logical) {
        return snakeCase ? snakeCase(logical) : logical;
    }

    /**
     * Spring Boot の既定の命名規則（CamelCaseToUnderscoresNamingStrategy）と同じく、前後が小文字か数字の大文字の前に _ を入れ、
     * 小文字にする。「.」も _ にする
     */
    static String snakeCase(String name) {
        StringBuilder b = new StringBuilder(name.replace('.', '_'));
        for (int i = 1; i < b.length() - 1; i++) {
            char before = b.charAt(i - 1);
            char after = b.charAt(i + 1);
            if ((Character.isLowerCase(before) || Character.isDigit(before)) && Character.isUpperCase(b.charAt(i))
                    && (Character.isLowerCase(after) || Character.isDigit(after))) {
                b.insert(i++, '_');
            }
        }
        return b.toString().toLowerCase(Locale.ROOT);
    }
}
