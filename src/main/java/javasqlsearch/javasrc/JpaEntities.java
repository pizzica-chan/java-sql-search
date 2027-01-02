package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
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
import javasqlsearch.sql.SqlShape;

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
     * @param joinTable  @JoinTable に書いた結合のテーブルの名前。無ければ null
     * @param joinColumn @JoinTable の joinColumns に書いた、関連を持つ側のエンティティを指す列。無ければ null
     * @param inverseJoinColumn @JoinTable の inverseJoinColumns に書いた、関連先のエンティティを指す列。無ければ null
     * @param targetColumn mappedBy を書かない @OneToMany に @JoinColumn を書いたときの、関連先のテーブルの外部キーの列。
     *                     結合のテーブルを使わず、関連先のテーブルのこの列で結ぶ。無ければ null
     */
    public record Field(String name, String column, String target, boolean collection, boolean embedded,
                        String mappedBy, String joinTable, String joinColumn, String inverseJoinColumn,
                        String targetColumn) {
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
     * @param relational Spring Data JDBC か R2DBC のエンティティか（JPA のエンティティではない）
     * @param children   Spring Data JDBC の集約の中のエンティティ。別のテーブルに入るので、fields には入れない
     */
    public record Entity(String className, String entityName, String table, boolean tableNamed,
                         Map<String, Field> fields, Path file, boolean relational, List<Child> children) {
        /** 主キーのフィールド。無ければ null */
        public Field idField() {
            return fields.get(ID_KEY);
        }

        public Field field(String name) {
            return ID_KEY.equals(name) ? null : fields.get(name);
        }
    }

    /**
     * Spring Data JDBC の集約の中のエンティティ（ほかのエンティティのクラスの型のフィールドと、そのコレクション）。
     * 子のテーブルに入り、親のエンティティの主キーを back の列に入れる
     *
     * @param field      フィールドの名前
     * @param target     子のエンティティのクラスの完全な名前
     * @param backColumn 子のテーブルで、親のエンティティの主キーを入れる列
     * @param keyColumn  List と Map で、順番かキーを入れる列。Set と、1 つのエンティティのフィールドでは null
     */
    public record Child(String field, String target, String backColumn, String keyColumn) {
    }

    /** fields の中で主キーを指すための名前（Java のフィールドの名前には使えない文字を含める） */
    private static final String ID_KEY = "#id";

    private final JavaSources sources;
    private final ExprEvaluator evaluator;
    private final boolean snakeCase;
    private final Map<String, Entity> byClass = new LinkedHashMap<>();
    private final Map<String, Entity> byName = new HashMap<>();
    /** 同じエンティティ名のエンティティ（いくつものアプリを 1 つのフォルダに置いたとき） */
    private final Map<String, List<Entity>> sameName = new HashMap<>();
    /** エンティティのクラスを書いたファイル */
    private final Map<String, Path> files = new HashMap<>();
    /** 埋め込みのクラスと共通の親クラス（完全な名前から、そのクラス） */
    private final Map<String, JavaSources.TypeLocation> parts = new HashMap<>();
    /** Spring Data JDBC と R2DBC のエンティティ（完全な名前から）。JPA のエンティティとは分けて持つ */
    private final Map<String, Entity> relational = new HashMap<>();
    /** Spring Data JDBC の複合の主キーのクラス（@Id を付けたエンティティのクラスの型のフィールド）の列 */
    private final Map<String, List<String>> compositeIds = new HashMap<>();
    /**
     * @ElementCollection のフィールドと、値を入れる列の名前（基本の型のとき。@Embeddable の型なら null）。
     * フィールドの joinTable と joinColumn には、@CollectionTable に書いた名前を入れる
     */
    private final Map<Field, String> elementCollections = new HashMap<>();
    /**
     * エンティティの主なテーブルとは別のテーブルに入るフィールドと、そのテーブル。JOINED の継承で親のエンティティに
     * 書いたフィールドは親のテーブル、@Column(table = ...) で @SecondaryTable のテーブルを書いたフィールドはそのテーブル
     */
    private final Map<Field, String> fieldTables = new java.util.IdentityHashMap<>();
    /** フィールドを書いたクラス（JOINED の継承で、どのエンティティのテーブルに入るかを決めるのに使う） */
    private final Map<Field, TypeDeclaration<?>> declaredIn = new java.util.IdentityHashMap<>();
    /** 埋め込みのフィールドに @AttributeOverride で書いた、埋め込みのクラスのフィールド（a.b の形も）の列の名前 */
    private final Map<Field, Map<String, String>> embeddedOverrides = new java.util.IdentityHashMap<>();
    /** @Id を付けたフィールド（@IdClass の複合の主キーでは 2 つ以上になる） */
    private final Set<Field> idFields = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** @Column か @JoinColumn に insertable = false、updatable = false を書いたフィールド */
    private final Set<Field> notInserted = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final Set<Field> notUpdated = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** Hibernate の @NaturalId のフィールド */
    private final Set<Field> naturalIds = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** Hibernate Envers の @Audited と @NotAudited を付けたフィールド */
    private final Set<Field> audited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final Set<Field> notAudited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** @AuditJoinTable に書いた、結合のテーブルの履歴のテーブルの名前 */
    private final Map<Field, String> auditJoinTables = new java.util.IdentityHashMap<>();
    /** @Version のフィールド */
    private final Set<Field> versionFields = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** エンティティを読むときにすぐに読む関連（ManyToOne と OneToOne の既定か、EAGER と書いたもの） */
    private final Set<Field> eagerFields = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** Hibernate の @Formula の SQL を値にするフィールド。列は無い */
    private final Map<Field, String> formulas = new java.util.IdentityHashMap<>();
    /** @ColumnTransformer を書いたフィールドの、列を読み書きする式 */
    private final Map<Field, List<Transform>> transforms = new java.util.IdentityHashMap<>();
    /** @ElementCollection の値のテーブルを、エンティティと同じに扱うためのもの */
    private final Map<String, Entity> elementEntities = new HashMap<>();
    private final Map<String, Field> elementRelations = new HashMap<>();
    /** 親のエンティティ（完全な名前）から、継承した子のエンティティ（孫を含む。継承の方式を問わない） */
    private final Map<String, Set<String>> allChildren = new HashMap<>();
    /** 継承の JOINED の子のエンティティ（完全な名前）から、親のエンティティのテーブル */
    private final Map<String, Set<String>> joinedParents = new HashMap<>();
    /** 継承の JOINED と TABLE_PER_CLASS の親のエンティティ（完全な名前）から、子のエンティティ（孫を含む） */
    private final Map<String, Set<String>> joinedChildren = new HashMap<>();
    private final Map<String, Set<String>> unionChildren = new HashMap<>();
    /** 継承の SINGLE_TABLE のエンティティ（完全な名前）から、行がどのエンティティのものかを見分ける列と値 */
    private final Map<String, Discriminator> discriminators = new HashMap<>();
    /** 継承の JOINED の親に @DiscriminatorColumn を書いたエンティティ（完全な名前）から、その列。値は使わない */
    private final Map<String, Discriminator> joinedDiscriminators = new HashMap<>();
    /** @SQLRestriction か @Where に書いた、いつも付く条件（完全な名前から。継承の親に書いたものを含む） */
    private final Map<String, String> restrictions = new HashMap<>();
    /** @TenantId のフィールド。Hibernate は、エンティティを読む SQL にこの列の条件を付ける */
    private final Set<Field> tenantFields = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** 主キーの値を作るのに使う @TableGenerator の名前か、名前を書かない TABLE のときの空文字（エンティティの完全な名前から） */
    private final Map<String, String> idGenerators = new HashMap<>();
    /** GenerationType.TABLE を書いたエンティティの完全な名前 */
    private final Set<String> idsFromTables = new java.util.HashSet<>();
    /** @TableGenerator に書いた、主キーの値を作るテーブル（name に書いた名前から） */
    private final Map<String, IdTable> idTables = new HashMap<>();
    /** @SQLInsert、@SQLUpdate、@SQLSelect、@Loader に書いた SQL（完全な名前から。中の Map はアノテーションの名前から） */
    private final Map<String, Map<String, String>> customSqls = new HashMap<>();
    /** エンティティのクラスとアノテーションの名前ごとの、同じテーブルに 2 つ以上書いたので Hibernate が実行しない SQL */
    private final Map<String, List<String>> spareSqls = new HashMap<>();
    /** @SQLDelete に書いた、1 件ずつの削除で DELETE の代わりに実行する SQL（完全な名前から） */
    /** @SoftDelete のエンティティ（完全な名前）から、削除したかを入れる列と、削除していない行の値 */
    private final Map<String, Discriminator> softDeletes = new HashMap<>();
    /** 読まないアノテーション（@Filter など）を書いたエンティティ（完全な名前）から、注意 */
    private final Map<String, String> customNotes = new HashMap<>();
    /** 関連の外部キーの列（@JoinColumn、@JoinColumns）と、その参照先の列 */
    private final Map<Field, List<JoinPair>> foreignKeys = new java.util.IdentityHashMap<>();
    /** 外部キーの列の名前を書いていない関連に、@JoinColumn で書いたこと（referencedColumnName だけなど。名前は null） */
    private final Map<Field, List<JoinPair>> partialKeys = new java.util.IdentityHashMap<>();
    /** 外部キーの列の名前を書いていない関連。列の名前は、関連先の主キーの列の名前から作る */
    private final Set<Field> unnamedKeys = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** @JoinTable（@CollectionTable）の joinColumns と inverseJoinColumns に書いた列 */
    private final Map<Field, List<JoinPair>> linkOwners = new java.util.IdentityHashMap<>();
    private final Map<Field, List<JoinPair>> linkOthers = new java.util.IdentityHashMap<>();
    /** 自分の主キーを外部キーにする関連（@PrimaryKeyJoinColumn）と、@MapsId の関連（値は、@MapsId に書いた名前か空） */
    private final Set<Field> primaryKeyJoins = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final Map<Field, String> mapsIds = new java.util.IdentityHashMap<>();
    /** 関連と、その結合のテーブルに書いた、いつも付く条件（@SQLRestriction、@SQLJoinTableRestriction など） */
    private final Map<Field, String> fieldRestrictions = new java.util.IdentityHashMap<>();
    private final Map<Field, String> linkRestrictions = new java.util.IdentityHashMap<>();
    /** 結合のテーブルか要素のコレクションのテーブルの行を、削除したことにする列（コレクションに書いた @SoftDelete）と、削除していない行の値 */
    private final Map<Field, Discriminator> linkSoftDeletes = new java.util.IdentityHashMap<>();
    /** 継承の JOINED の子のエンティティ（完全な名前）に @PrimaryKeyJoinColumn で書いた、子のテーブルの主キーの列と、参照先の親の列 */
    private final Map<String, List<JoinPair>> childKeys = new HashMap<>();
    /** 継承の TABLE_PER_CLASS の、自分のテーブルの無い（abstract の）親のエンティティ */
    private final Set<String> abstractUnions = new java.util.HashSet<>();
    /** 子のエンティティ（完全な名前）から、親のエンティティ（近いものから順に） */
    private final Map<String, List<String>> parentEntities = new HashMap<>();
    /** 「エンティティの完全な名前|@SecondaryTable のテーブル」から、そのテーブルの主キーの列 */
    private final Map<String, String> secondaryKeys = new HashMap<>();
    /** すべてのエンティティを読み終えて、外部キーの列の名前を決められるか */
    private boolean allRead;
    /** Map のキーか List の順番を入れる列 */
    private final Map<Field, String> keyColumns = new java.util.IdentityHashMap<>();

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
            // @jakarta.persistence.Entity のようにパッケージから書いた注釈もあるので、@ を付けずに探す
            if (!text.contains("persistence") || !(text.contains("Entity") || text.contains("Embeddable")
                    || text.contains("MappedSuperclass"))) {
                continue;
            }
            Optional<CompilationUnit> unit;
            try {
                unit = sources.parse(file);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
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
            sameName.computeIfAbsent(e.entityName(), k -> new ArrayList<>()).add(e);
            files.put(e.className(), loc.file());
            locations.put(e.className(), loc);
        }
        allRead = true;
        // 主キーの列の名前は、関連の外部キーの列の名前で決まることもある（@MapsId など）ので、2 回に分けて決める
        for (int round = 0; round < 2; round++) {
            for (Entity e : byClass.values()) {
                childKey(e);
                resolveKeys(e.fields(), e);
            }
        }
    }

    /**
     * 結合の条件の、1 組の列。
     *
     * @param column     外部キーの列
     * @param referenced 参照先の列。referencedColumnName を書いていなければ null（主キーの列にする）
     */
    public record JoinPair(String column, String referenced) {
    }

    /** 継承の JOINED の子のテーブルの主キーの列を、@PrimaryKeyJoinColumn に書いた名前にする。書いていなければ親と同じ名前 */
    private void childKey(Entity e) {
        List<JoinPair> keys = childKeys.get(e.className());
        for (String parent : joinedParents.containsKey(e.className())
                ? parentEntities.getOrDefault(e.className(), List.of()) : List.<String>of()) {
            keys = keys != null ? keys : childKeys.get(parent);
        }
        Field id = e.idField();
        List<String> ids = keys == null || id == null ? List.of() : idColumns(e);
        if (ids.size() == 1 && id.column() != null) {
            rename(e.fields(), id, keys.get(0).column());
        } else if (ids.size() > 1) {
            // 参照先の列を書いていなければ、主キーの列の順に当てる
            Map<String, String> renamed = new LinkedHashMap<>();
            for (int i = 0; i < Math.min(keys.size(), ids.size()); i++) {
                renamed.put(keys.get(i).referenced() != null ? keys.get(i).referenced() : ids.get(i), keys.get(i).column());
            }
            if (id.embedded()) {
                Map<String, String> inner = new LinkedHashMap<>(embeddedOverrides.getOrDefault(id, Map.of()));
                embeddedFields(id).forEach((name, f) -> {
                    if (renamed.containsKey(f.column())) {
                        inner.put(name, renamed.get(f.column()));
                    }
                });
                embeddedOverrides.put(id, inner);
            } else {
                for (Field f : List.copyOf(e.fields().values())) {
                    if (idFields.contains(f) && renamed.containsKey(f.column())) {
                        rename(e.fields(), f, renamed.get(f.column()));
                    }
                }
            }
        }
    }

    /** 名前を書いていない外部キーの列と、関連の外部キーを主キーにする @MapsId の列の名前を決める */
    private void resolveKeys(Map<String, Field> fields, Entity owner) {
        for (Field f : List.copyOf(fields.values())) {
            if (f.targetColumn() != null && owner != null && unnamedKeys.contains(f)) {
                // 片方向の OneToMany の、関連先のテーブルの外部キー。「フィールド名_持ち主の主キーの列」にする
                List<JoinPair> keys = named(partialKeys.get(f), physical(f.name()), owner);
                Field changed = new Field(f.name(), f.column(), f.target(), f.collection(), f.embedded(), f.mappedBy(),
                        f.joinTable(), f.joinColumn(), f.inverseJoinColumn(), keys.get(0).column());
                foreignKeys.put(replace(fields, f, changed), keys);
                continue;
            }
            Entity target = f.collection() || f.column() == null || f.target() == null ? null : byClass(f.target());
            if (target == null) {
                continue;
            }
            Field now = f;
            if (primaryKeyJoins.contains(f) && owner != null) {
                now = rename(fields, f, idColumn(owner));
            } else if (unnamedKeys.contains(f)) {
                List<JoinPair> keys = named(partialKeys.get(f), physical(f.name()), target);
                now = rename(fields, f, keys.get(0).column());
                foreignKeys.put(now, keys);
            }
            Field id = owner == null ? null : owner.idField();
            String mapped = mapsIds.get(f);
            if (mapped != null && id != null && mapped.isEmpty() && id.column() != null && id != now) {
                rename(fields, id, now.column());
            } else if (mapped != null && id != null && !mapped.isEmpty() && id.embedded()) {
                Map<String, String> inner = new LinkedHashMap<>(embeddedOverrides.getOrDefault(id, Map.of()));
                inner.put(mapped, now.column());
                embeddedOverrides.put(id, inner);
            }
        }
    }

    /** 外部キーの列の組。名前を書いていない列は「name_参照先の列」に、参照先を書いていない列は referenced の主キーの列にする */
    private List<JoinPair> named(List<JoinPair> written, String name, Entity referenced) {
        List<String> ids = idColumns(referenced);
        if (written == null || written.isEmpty()) {
            return ids.stream().map(c -> new JoinPair(name + "_" + c, c)).toList();
        }
        List<JoinPair> out = new ArrayList<>();
        for (JoinPair p : written) {
            String to = p.referenced() != null ? p.referenced() : ids.get(Math.min(out.size(), ids.size() - 1));
            out.add(new JoinPair(p.column() != null ? p.column() : name + "_" + to, to));
        }
        return out;
    }

    /** フィールドの列の名前を変える。変えたあとのフィールドを返す */
    private Field rename(Map<String, Field> fields, Field f, String column) {
        if (column.equals(f.column())) {
            return f;
        }
        Field changed = new Field(f.name(), column, f.target(), f.collection(), f.embedded(), f.mappedBy(),
                f.joinTable(), f.joinColumn(), f.inverseJoinColumn(), f.targetColumn());
        return replace(fields, f, changed);
    }

    /** フィールド f を changed に替え、f について覚えたことを changed に写す */
    private Field replace(Map<String, Field> fields, Field f, Field changed) {
        for (Set<Field> marks : List.of(idFields, notInserted, notUpdated, versionFields, eagerFields, unnamedKeys,
                primaryKeyJoins, naturalIds, audited, notAudited, tenantFields)) {
            if (marks.contains(f)) {
                marks.add(changed);
            }
        }
        if (mapsIds.containsKey(f)) {
            mapsIds.put(changed, mapsIds.get(f));
        }
        if (transforms.containsKey(f)) {
            transforms.put(changed, transforms.get(f));
        }
        for (Map<Field, List<JoinPair>> pairs : List.of(partialKeys, linkOwners, linkOthers)) {
            if (pairs.containsKey(f)) {
                pairs.put(changed, pairs.get(f));
            }
        }
        for (Map<Field, String> texts : List.of(keyColumns, fieldRestrictions, linkRestrictions, auditJoinTables)) {
            if (texts.containsKey(f)) {
                texts.put(changed, texts.get(f));
            }
        }
        if (declaredIn.containsKey(f)) {
            declaredIn.put(changed, declaredIn.get(f));
        }
        if (fieldTables.containsKey(f)) {
            fieldTables.put(changed, fieldTables.get(f));
        }
        fields.replaceAll((k, v) -> v == f ? changed : v);
        return changed;
    }

    /** 書いた列の組。参照先を書いていない列は referenced の主キーの列にし、列を 1 つも書いていなければ first を 1 つめの列にする */
    private List<JoinPair> pairs(List<JoinPair> written, String first, Entity referenced) {
        List<String> ids = referenced == null ? List.of("id") : idColumns(referenced);
        if (written == null || written.isEmpty()) {
            return List.of(new JoinPair(first, ids.get(0)));
        }
        List<JoinPair> out = new ArrayList<>();
        for (JoinPair p : written) {
            out.add(p.referenced() != null ? p : new JoinPair(p.column(), ids.get(Math.min(out.size(), ids.size() - 1))));
        }
        return out;
    }

    /** 関連の外部キーの列と参照先の列。複合の外部キーなら 2 つ以上。referenced は、外部キーが指すエンティティ */
    public List<JoinPair> foreignKey(Field f, Entity referenced) {
        return pairs(foreignKeys.get(f), f.column() != null ? f.column() : f.targetColumn(), referenced);
    }

    /** 列の組を「外部キーのある表.列 = 参照先の表.列」にして AND でつなぐ */
    public static String on(String alias, String referencedAlias, List<JoinPair> pairs) {
        return String.join(" AND ", pairs.stream()
                .map(p -> alias + "." + p.column() + " = " + referencedAlias + "." + p.referenced()).toList());
    }

    /** 関連のフィールドに書いた @SQLRestriction（@Where）の条件に、関連先のテーブルの別名を付けたもの。無ければ null */
    public String restriction(Field f, Entity target, String alias) {
        String sql = fieldRestrictions.get(f);
        String written = sql == null ? null : "(" + (target == null ? sql : qualify(sql, target, table -> alias)) + ")";
        // 要素のコレクションの値のテーブルを結合するとき（elementRelation）の @SoftDelete
        return f.targetColumn() == null ? written : and(written, notDeleted(f, alias));
    }

    private static String and(String a, String b) {
        return a == null ? b : b == null ? a : a + " AND " + b;
    }

    /** コレクションの @SoftDelete の、削除していない行だけにする条件。無いか、別名を付けないときは null */
    private String notDeleted(Field f, String alias) {
        Discriminator soft = linkSoftDeletes.get(f);
        return soft == null || alias == null ? null : alias + "." + soft.column() + " = " + soft.value();
    }

    /**
     * 結合のテーブルに付く @SQLJoinTableRestriction（@WhereJoinTable）の条件と、コレクションの @SoftDelete の条件。alias が
     * null なら、別名を付けず、@SoftDelete の条件を入れない。無ければ null
     */
    public String linkRestriction(Field f, String alias) {
        String sql = linkRestrictions.get(f);
        String written = sql == null ? null : "(" + (alias == null ? sql : SQL_WORD.matcher(sql).replaceAll(m ->
                java.util.regex.Matcher.quoteReplacement(m.group().startsWith("'")
                        || SQL_KEYWORDS.contains(m.group().toUpperCase(Locale.ROOT)) ? m.group()
                        : alias + "." + m.group()))) + ")";
        return and(written, notDeleted(f, alias));
    }

    private static final Set<String> SQL_KEYWORDS = Set.of("AND", "OR", "NOT", "IS", "NULL", "IN", "LIKE", "BETWEEN",
            "TRUE", "FALSE", "EXISTS", "CASE", "WHEN", "THEN", "ELSE", "END");

    /** エンティティ e の行を table で見分ける主キーの列。JOINED の継承の親子と @SecondaryTable では、テーブルごとに違うことがある */
    public String idColumnIn(Entity e, String table) {
        if (table == null || table.equals(e.table())) {
            return idColumn(e);
        }
        List<Entity> family = new ArrayList<>(List.of(e));
        parentEntities.getOrDefault(e.className(), List.of()).stream().map(byClass::get)
                .filter(java.util.Objects::nonNull).forEach(family::add);
        family.addAll(descendants(e));
        for (Entity x : family) {
            String key = secondaryKeys.get(x.className() + "|" + table);
            if (key != null || table.equals(x.table())) {
                return key != null ? key : idColumn(x);
            }
        }
        return idColumn(e);
    }

    /** エンティティ e の行を table で見分ける主キーの列のすべて */
    public List<String> idColumnsIn(Entity e, String table) {
        List<String> ids = idColumns(e);
        if (ids.size() == 1) {
            return List.of(idColumnIn(e, table));
        }
        for (Entity x : java.util.stream.Stream.concat(parentEntities.getOrDefault(e.className(), List.of()).stream()
                .map(byClass::get).filter(java.util.Objects::nonNull), descendants(e).stream()).toList()) {
            if (table != null && !table.equals(e.table()) && table.equals(x.table()) && idColumns(x).size() == ids.size()) {
                return idColumns(x);
            }
        }
        return ids;
    }

    /** 継承の TABLE_PER_CLASS の、自分のテーブルの無い（abstract の）親のエンティティか */
    public boolean abstractUnion(Entity e) {
        return abstractUnions.contains(e.className()) && !unionEntities(e).isEmpty();
    }

    /** 名前を書いていないテーブルと列の名前の作り方の説明 */
    public String namingLabel() {
        return snakeCase ? "Spring Boot の既定の命名規則で、userName を user_name のようにして" : "クラスとフィールドの名前のままで";
    }

    /** エンティティが 1 つも無いか */
    public boolean isEmpty() {
        return byClass.isEmpty();
    }

    /** エンティティの名前 */
    public Set<String> names() {
        return java.util.Collections.unmodifiableSet(byName.keySet());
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

    /**
     * JPQL のエンティティ名で探す。同じ名前のエンティティがいくつもあれば、preferred（リポジトリのエンティティ）を、
     * それが無ければ、クエリを書いたファイル near といちばん近いフォルダのものを選ぶ
     */
    public Entity byName(String name, Entity preferred, Path near) {
        List<Entity> list = sameName.get(name);
        if (list == null || list.size() < 2) {
            return byName(name);
        }
        if (preferred != null && list.contains(preferred)) {
            return preferred;
        }
        Entity best = list.get(0);
        int bestScore = -1;
        for (Entity e : list) {
            int score = near == null ? 0 : commonPrefix(files.get(e.className()), near);
            if (score > bestScore) {
                best = e;
                bestScore = score;
            }
        }
        return best;
    }

    /** 2 つのファイルの、先頭から同じフォルダの数 */
    private static int commonPrefix(Path a, Path b) {
        if (a == null || b == null) {
            return 0;
        }
        Path x = a.toAbsolutePath().normalize();
        Path y = b.toAbsolutePath().normalize();
        int n = 0;
        while (n < x.getNameCount() && n < y.getNameCount() && x.getName(n).equals(y.getName(n))) {
            n++;
        }
        return n;
    }

    /** クラスの完全な名前で探す。Spring Data JDBC と R2DBC のエンティティも含める */
    public Entity byClass(String className) {
        if (className == null) {
            return null;
        }
        Entity e = byClass.get(className);
        return e != null ? e : relational.get(className);
    }

    /**
     * ソースに書いた型の名前（単純名か完全な名前）を、その場所の import から JPA のエンティティを探す。
     * 型がソースにあって JPA のエンティティでないときと、名指しの import がソースに無い型を指すときは、
     * 同じ単純名のほかのエンティティにしない（MongoDB のドキュメントのクラスを、同じ名前の JPA のエンティティにしない）
     */
    public Entity resolve(String typeName, CompilationUnit unit) {
        if (typeName == null) {
            return null;
        }
        String name = stripGenerics(typeName);
        Entity direct = byClass.get(name);
        if (direct != null) {
            return direct;
        }
        String simple = name.replaceFirst("^.*\\.", "");
        String full = Imports.of(unit).resolve(simple, byClass::containsKey);
        if (full != null) {
            return byClass.get(full);
        }
        if (sourceType(name, unit).isPresent() || Imports.of(unit).single(simple) != null) {
            return null;
        }
        // Spring Data JDBC と R2DBC のエンティティは、名前だけでは JPA のリポジトリのクラスにしない
        Entity e = byName(simple);
        return e == null || e.relational() ? null : e;
    }

    /**
     * ソースに書いた型の名前を、その場所の import とパッケージから、読み込んだソースのクラスにする。
     * ほかのパッケージの同じ単純名のクラスにはしない
     */
    public Optional<JavaSources.TypeLocation> sourceType(String typeName, CompilationUnit unit) {
        String name = stripGenerics(typeName);
        if (name.contains(".")) {
            return evaluator.resolveType(name, new ExprEvaluator.Ctx(unit, null, null));
        }
        for (TypeDeclaration<?> t : unit.findAll(TypeDeclaration.class)) {
            if (t.getNameAsString().equals(name)) {
                return sources.locate(unit, t);
            }
        }
        String full = Imports.of(unit).resolve(name, n -> sources.hasTypeFile(packageOf(n), name));
        if (full == null) {
            return Optional.empty();
        }
        String pkg = packageOf(full);
        return sources.findType(name, pkg).filter(loc -> loc.unit().getPackageDeclaration()
                .map(p -> p.getNameAsString()).orElse("").equals(pkg));
    }

    /** エンティティのクラスを書いた場所 */
    private final Map<String, JavaSources.TypeLocation> locations = new LinkedHashMap<>();

    /** エンティティと、そのクラスを書いた場所 */
    Map<Entity, JavaSources.TypeLocation> entityLocations() {
        Map<Entity, JavaSources.TypeLocation> out = new java.util.IdentityHashMap<>();
        locations.forEach((name, loc) -> out.put(byClass.get(name), loc));
        return out;
    }

    /** 読み込んだソースの型の完全な名前から、それを実装するか継承したエンティティ。初めて使うときに作る */
    private Map<String, List<Entity>> subtypes;

    /**
     * ソースに書いた型の名前（インターフェースか、エンティティでない親クラス）を実装するか継承したエンティティ。
     * Order と OrderImpl のように、変数をインターフェースの型で書いたコードで、渡すエンティティの候補にする
     */
    List<Entity> implementations(String typeName, CompilationUnit unit) {
        JavaSources.TypeLocation at = typeName == null ? null : sourceType(typeName, unit).orElse(null);
        if (at == null) {
            return List.of();
        }
        if (subtypes == null) {
            subtypes = new HashMap<>();
            locations.forEach((name, loc) -> addSupertypes(byClass.get(name), loc, new java.util.HashSet<>()));
        }
        return subtypes.getOrDefault(JavaMapperReader.namespace(at.unit(), at.type()), List.of());
    }

    private void addSupertypes(Entity e, JavaSources.TypeLocation loc, Set<String> seen) {
        if (!(loc.type() instanceof ClassOrInterfaceDeclaration c)) {
            return;
        }
        List<ClassOrInterfaceType> supers = new ArrayList<>(c.getExtendedTypes());
        supers.addAll(c.getImplementedTypes());
        for (ClassOrInterfaceType t : supers) {
            sourceType(t.getNameWithScope(), loc.unit()).ifPresent(up -> {
                String name = JavaMapperReader.namespace(up.unit(), up.type());
                if (seen.add(name)) {
                    subtypes.computeIfAbsent(name, k -> new ArrayList<>()).add(e);
                    addSupertypes(e, up, seen);
                }
            });
        }
    }

    private static String packageOf(String full) {
        int dot = full.lastIndexOf('.');
        return dot < 0 ? "" : full.substring(0, dot);
    }

    /** Spring Data JDBC と R2DBC のエンティティの、集約の中のエンティティを読む深さ */
    private static final int MAX_AGGREGATE_DEPTH = 3;

    /**
     * Spring Data JDBC か R2DBC のリポジトリが扱うクラスを、Spring Data Relational の規則でエンティティとして読む。
     * テーブルは @Table、無ければクラスの名前を userName から user_name のようにした名前、列は @Column、無ければ
     * フィールドの名前を同じようにした名前にする。ほかのエンティティのクラスの型のフィールドとそのコレクションは、
     * 集約の中のエンティティ（{@link Entity#children()}）にする
     *
     * @return クラスがソースに無ければ null
     */
    public Entity relational(String typeName, CompilationUnit unit) {
        return sourceType(typeName, unit).map(loc -> relational(loc, 0)).orElse(null);
    }

    private Entity relational(JavaSources.TypeLocation loc, int depth) {
        String className = JavaMapperReader.namespace(loc.unit(), loc.type()).replace('$', '.');
        Entity known = relational.get(className);
        if (known != null) {
            return known;
        }
        TypeDeclaration<?> t = loc.type();
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(loc.unit(), t, null);
        String table = annotation(t.getAnnotations(), "Table")
                .flatMap(a -> JavaMapperReader.member(a, "value").or(() -> JavaMapperReader.member(a, "name")))
                .map(e -> unquote(evaluator.eval(e, ctx))).filter(n -> !n.isBlank()).orElse(null);
        String schema = annotation(t.getAnnotations(), "Table").flatMap(a -> JavaMapperReader.member(a, "schema"))
                .map(e -> unquote(evaluator.eval(e, ctx))).filter(n -> !n.isBlank()).orElse(null);
        boolean named = table != null;
        if (table == null) {
            table = snakeCase(t.getNameAsString());
        }
        if (schema != null) {
            table = schema + "." + table;
        }
        Map<String, Field> fields = new LinkedHashMap<>();
        List<Child> children = new ArrayList<>();
        List<JavaSources.TypeLocation> childTypes = new ArrayList<>();
        collectRelational(loc, table, fields, children, childTypes, new java.util.HashSet<>());
        Entity e = new Entity(className, t.getNameAsString(), table, named, fields, loc.file(), true,
                List.copyOf(children));
        relational.put(className, e);
        // メソッドの名前から作るクエリ（JPQL にしてから SQL にする）で、エンティティの名前から引けるようにする
        byName.putIfAbsent(e.entityName(), e);
        sameName.computeIfAbsent(e.entityName(), k -> new ArrayList<>()).add(e);
        files.put(className, loc.file());
        if (depth + 1 < MAX_AGGREGATE_DEPTH) {
            for (JavaSources.TypeLocation child : childTypes) {
                relational(child, depth + 1);
            }
        }
        return e;
    }

    /** Spring Data Relational のエンティティのフィールドを、親クラスのものから順に集める */
    private void collectRelational(JavaSources.TypeLocation loc, String table, Map<String, Field> out,
                                   List<Child> children, List<JavaSources.TypeLocation> childTypes,
                                   Set<TypeDeclaration<?>> seen) {
        if (!seen.add(loc.type())) {
            return;
        }
        parent(loc).ifPresent(p -> collectRelational(p, table, out, children, childTypes, seen));
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(loc.unit(), loc.type(), null);
        if (loc.type() instanceof com.github.javaparser.ast.body.RecordDeclaration r) {
            for (com.github.javaparser.ast.body.Parameter p : r.getParameters()) {
                if (annotation(p.getAnnotations(), "Transient").isPresent()) {
                    continue;
                }
                relationalProperty(p.getNameAsString(), p.getType(), p.getAnnotations(), loc, ctx, table, out, children,
                        childTypes);
            }
        }
        for (FieldDeclaration fd : loc.type().getFields()) {
            if (fd.isStatic() || fd.isTransient() || annotation(fd.getAnnotations(), "Transient").isPresent()) {
                continue;
            }
            for (VariableDeclarator v : fd.getVariables()) {
                relationalProperty(v.getNameAsString(), v.getType(), fd.getAnnotations(), loc, ctx, table, out,
                        children, childTypes);
            }
        }
        // getter に @Column を書いたプロパティ（@AccessType(PROPERTY) で、フィールドを @Transient にして変換するとき）
        for (MethodDeclaration m : loc.type().getMethods()) {
            String name = propertyName(m);
            if (name != null && !out.containsKey(name) && annotation(m.getAnnotations(), "Column").isPresent()) {
                relationalProperty(name, m.getType(), m.getAnnotations(), loc, ctx, table, out, children, childTypes);
            }
        }
        // Immutables や AutoValue のように、インターフェースか抽象クラスの抽象メソッドでプロパティを書いたエンティティ
        // （String getModel(); や String model();）。実装のクラスは注釈処理で作るので、ソースに無い
        boolean abstractType = loc.type() instanceof ClassOrInterfaceDeclaration c
                && (c.isInterface() || c.isAbstract() && generatedValue(c));
        for (MethodDeclaration m : loc.type().getMethods()) {
            if (!abstractType || m.getBody().isPresent() || m.isStatic() || m.isDefault()
                    || !m.getParameters().isEmpty() || m.getType().isVoidType()
                    || annotation(m.getAnnotations(), "Transient").isPresent()) {
                continue;
            }
            String name = propertyName(m) != null ? propertyName(m) : m.getNameAsString();
            if (!out.containsKey(name)) {
                relationalProperty(name, m.getType(), m.getAnnotations(), loc, ctx, table, out, children, childTypes);
            }
        }
    }

    private void relationalProperty(String name, Type type, List<AnnotationExpr> anns, JavaSources.TypeLocation loc,
                                    ExprEvaluator.Ctx ctx, String table, Map<String, Field> out, List<Child> children,
                                    List<JavaSources.TypeLocation> childTypes) {
        String column = annotation(anns, "Column")
                .flatMap(a -> JavaMapperReader.member(a, "value").or(() -> JavaMapperReader.member(a, "name")))
                .map(e -> unquote(evaluator.eval(e, ctx))).filter(n -> !n.isBlank()).orElse(null);
        Optional<AnnotationExpr> embedded = anns.stream().filter(a -> a.getNameAsString().startsWith("Embedded"))
                .findFirst();
        boolean id = annotation(anns, "Id").isPresent();
        Optional<JavaSources.TypeLocation> idClass = id && type instanceof ClassOrInterfaceType
                ? sourceType(type.asString(), loc.unit()).filter(JpaEntities::entityClass) : Optional.empty();
        if (embedded.isPresent() || idClass.isPresent()) {
            // 埋め込みのクラスの列を、prefix を付けてこのテーブルの列にする。エンティティのクラスの型の @Id は複合の主キーで、
            // その列を埋め込む
            String prefix = embedded.flatMap(a -> JavaMapperReader.member(a, "prefix"))
                    .map(e -> evaluator.eval(e, ctx)).orElse("");
            Optional<JavaSources.TypeLocation> inner = idClass.isPresent() ? idClass
                    : sourceType(type.asString(), loc.unit());
            if (inner.isPresent()) {
                Map<String, Field> innerFields = new LinkedHashMap<>();
                collectRelational(inner.get(), table, innerFields, new ArrayList<>(), new ArrayList<>(),
                        new java.util.HashSet<>());
                List<String> columns = new ArrayList<>();
                for (Map.Entry<String, Field> f : innerFields.entrySet()) {
                    if (!f.getKey().equals(ID_KEY) && f.getValue().column() != null) {
                        out.putIfAbsent(f.getKey(), new Field(f.getKey(), prefix + f.getValue().column(), null, false,
                                false, null, null, null, null, null));
                        // メソッドの名前から作るクエリ（findByDimWidth）は、外側のフィールドの名前を付けて書く
                        String path = name + Character.toUpperCase(f.getKey().charAt(0)) + f.getKey().substring(1);
                        out.putIfAbsent(path, new Field(path, prefix + f.getValue().column(), null, false, false, null,
                                null, null, null, null));
                        columns.add(prefix + f.getValue().column());
                    }
                }
                if (idClass.isPresent()) {
                    String className = JavaMapperReader.namespace(inner.get().unit(), inner.get().type())
                            .replace('$', '.');
                    compositeIds.put(className, List.copyOf(columns));
                    out.put(ID_KEY, new Field(name, null, className, false, true, null, null, null, null, null));
                }
            }
            return;
        }
        String element = elementType(type);
        boolean keyed = type instanceof ClassOrInterfaceType c && (c.getNameAsString().equals("Map")
                || c.getNameAsString().endsWith("List"));
        String target = element != null ? element : type instanceof ClassOrInterfaceType c
                && !c.getNameAsString().equals("AggregateReference") ? stripGenerics(c.asString()) : null;
        Optional<JavaSources.TypeLocation> entity = target == null ? Optional.empty()
                : sourceType(target, loc.unit()).filter(JpaEntities::entityClass);
        if (entity.isPresent()) {
            Optional<AnnotationExpr> mapped = annotation(anns, "MappedCollection");
            String back = mapped.flatMap(a -> JavaMapperReader.member(a, "idColumn"))
                    .map(e -> unquote(evaluator.eval(e, ctx))).filter(n -> !n.isBlank())
                    .orElse(column != null ? column : table);
            String key = !keyed ? null : mapped.flatMap(a -> JavaMapperReader.member(a, "keyColumn"))
                    .map(e -> unquote(evaluator.eval(e, ctx))).filter(n -> !n.isBlank()).orElse(table + "_key");
            String childClass = JavaMapperReader.namespace(entity.get().unit(), entity.get().type()).replace('$', '.');
            children.add(new Child(name, childClass, back, key));
            childTypes.add(entity.get());
            return;
        }
        Field f = new Field(name, column != null ? column : snakeCase(name), null, false, false, null, null, null,
                null, null);
        out.put(name, f);
        boolean readOnly = annotation(anns, "ReadOnlyProperty").isPresent();
        if (readOnly) {
            notInserted.add(f);
        }
        if (readOnly || annotation(anns, "InsertOnlyProperty").isPresent()) {
            notUpdated.add(f);
        }
        if (annotation(anns, "Version").isPresent()) {
            versionFields.add(f);
        }
        if (id) {
            out.put(ID_KEY, f);
        }
    }

    /** 集約の中のエンティティになるクラスか（enum とインターフェースは列の値にする） */
    private static boolean entityClass(JavaSources.TypeLocation loc) {
        return loc.type() instanceof com.github.javaparser.ast.body.RecordDeclaration
                || loc.type() instanceof ClassOrInterfaceDeclaration c && (!c.isInterface() || generatedValue(c));
    }

    /** 注釈処理で実装のクラスを作る値の型（Immutables の @Value.Immutable、AutoValue の @AutoValue）か */
    private static boolean generatedValue(ClassOrInterfaceDeclaration c) {
        return c.getAnnotations().stream().map(a -> a.getName().getIdentifier())
                .anyMatch(a -> a.equals("Immutable") || a.equals("AutoValue"));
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
        // @Subselect はテーブルの代わりに SQL の結果を読むエンティティ
        String select = text(t.getAnnotations(), "Subselect", "value", ctx);
        if (select != null) {
            table = "(" + select.strip().replaceAll("\\s*;$", "") + ")";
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
        joinedTables(loc, className, fields);
        hibernateSettings(loc, className, entityName, table, ctx);
        return new Entity(className, entityName, table, named, fields, loc.file(), false, List.of());
    }

    /**
     * 列と、その値。
     *
     * @param table  列のあるテーブル
     * @param column 列の名前
     * @param value  SQL に書く値
     * @param parent 継承のいちばん上のエンティティか
     */
    public record Discriminator(String table, String column, String value, boolean parent) {
    }

    /** 継承の SINGLE_TABLE で子を見分ける列と、Hibernate が SQL に足す条件（@SQLRestriction、@SoftDelete など）を読む */
    private void hibernateSettings(JavaSources.TypeLocation loc, String className, String entityName, String table,
                                   ExprEvaluator.Ctx ctx) {
        List<JavaSources.TypeLocation> chain = new ArrayList<>();
        Set<TypeDeclaration<?>> seen = new java.util.HashSet<>();
        for (JavaSources.TypeLocation cur = loc; cur != null && seen.add(cur.type()) && chain.size() < 10;
                cur = parent(cur).orElse(null)) {
            if (annotation(cur.type().getAnnotations(), "Entity").isPresent()) {
                chain.add(cur);
            }
        }
        JavaSources.TypeLocation root = chain.isEmpty() ? loc : chain.get(chain.size() - 1);
        List<AnnotationExpr> top = root.type().getAnnotations();
        List<AnnotationExpr> own = loc.type().getAnnotations();
        boolean joined = strategy(chain, "JOINED");
        Optional<AnnotationExpr> column = annotation(top, "DiscriminatorColumn");
        if (!strategy(chain, "TABLE_PER_CLASS") && annotation(top, "DiscriminatorFormula").isEmpty()
                && (column.isPresent() || !joined)) {
            String value = text(own, "DiscriminatorValue", "value", ctx);
            String quote = column.isPresent() && column.get().toString().contains("INTEGER") ? "" : "'";
            Discriminator d = new Discriminator(joined && root != loc ? read(root).table() : table,
                    Optional.ofNullable(text(top, "DiscriminatorColumn", "name", ctx)).orElse(physical("DTYPE")),
                    quote + (value != null ? value : entityName) + quote, root == loc);
            (joined ? joinedDiscriminators : discriminators).put(className, d);
        }
        List<AnnotationExpr> keyAnnotations = new ArrayList<>(own.stream()
                .filter(a -> a.getName().getIdentifier().equals("PrimaryKeyJoinColumn")).toList());
        annotation(own, "PrimaryKeyJoinColumns").ifPresent(a -> keyAnnotations.addAll(annotations(a, "value")));
        List<JoinPair> keys = keyAnnotations.stream().map(a -> new JoinPair(
                text(List.of(a), "PrimaryKeyJoinColumn", "name", ctx),
                text(List.of(a), "PrimaryKeyJoinColumn", "referencedColumnName", ctx))).filter(p -> p.column() != null)
                .toList();
        if (!keys.isEmpty() && joined) {
            childKeys.put(className, keys);
        }
        if (strategy(chain, "TABLE_PER_CLASS") && loc.type() instanceof ClassOrInterfaceDeclaration type
                && type.isAbstract()) {
            abstractUnions.add(className);
        }
        parentEntities.put(className, chain.stream().filter(c -> c != loc)
                .map(c -> JavaMapperReader.namespace(c.unit(), c.type()).replace('$', '.')).toList());
        List<AnnotationExpr> secondary = new ArrayList<>(own.stream()
                .filter(a -> a.getName().getIdentifier().equals("SecondaryTable")).toList());
        annotation(own, "SecondaryTables").ifPresent(a -> secondary.addAll(annotations(a, "value")));
        for (AnnotationExpr a : secondary) {
            String name = text(List.of(a), "SecondaryTable", "name", ctx);
            for (AnnotationExpr c : annotations(a, "pkJoinColumns")) {
                String pk = text(List.of(c), "PrimaryKeyJoinColumn", "name", ctx);
                if (pk != null) {
                    secondaryKeys.putIfAbsent(className + "|" + name, pk);
                }
            }
        }
        // Hibernate は、@MappedSuperclass に書いた条件を使わない
        for (JavaSources.TypeLocation c : chain) {
            List<AnnotationExpr> anns = c.type().getAnnotations();
            String restriction = Optional.ofNullable(text(anns, "SQLRestriction", "value", ctx))
                    .orElse(text(anns, "Where", "clause", ctx));
            if (restriction != null) {
                restrictions.putIfAbsent(className, restriction);
            }
            // JOINED の継承では、いちばん上の親のテーブルに列がある
            annotation(anns, "SoftDelete").ifPresent(a -> softDeletes.putIfAbsent(className,
                    softDelete(a, anns, joined && c != loc ? read(c).table() : table, ctx)));
        }
        idGenerator(chain, loc, className, ctx);
        List<AnnotationExpr> unreadSqls = new ArrayList<>();
        Map<String, String> custom = customSqls(own, ctx, unreadSqls, className, table);
        if (!custom.isEmpty()) {
            customSqls.put(className, custom);
            custom.values().forEach(sources.ledger()::sql);
        }
        List<AnnotationExpr> written = new ArrayList<>(own.stream()
                .filter(a -> !a.getName().getIdentifier().matches("SQL(?:Insert|Update|Delete|Select)s?")
                        && !(a.getName().getIdentifier().equals("Loader") && custom.containsKey("Loader"))).toList());
        written.addAll(unreadSqls);
        loc.type().getFields().forEach(f -> written.addAll(f.getAnnotations()));
        loc.type().getMethods().forEach(m -> written.addAll(m.getAnnotations()));
        List<String> unread = List.of("Filter", "Filters", "FilterJoinTable", "SQLInsert", "SQLInserts", "SQLUpdate",
                        "SQLUpdates", "SQLDelete", "SQLDeletes", "SQLSelect", "Loader", "SQLDeleteAll", "JoinFormula", "JoinColumnOrFormula",
                        "JoinColumnsOrFormulas", "AssociationOverride", "AssociationOverrides", "Any", "ManyToAny").stream()
                .filter(n -> annotation(written, n).isPresent()).map(n -> "@" + n).toList();
        if (!unread.isEmpty()) {
            customNotes.put(className, "エンティティ " + entityName + " に書いた " + String.join("、", unread)
                    + " は読んでいません。その条件と列は入っていないか、違う名前になっています。");
        }
    }

    /**
     * 主キーの値を作るテーブル（@GeneratedValue(strategy = GenerationType.TABLE) と @TableGenerator）。
     *
     * @param table  テーブルの名前
     * @param key    どの主キーの値かを入れる列
     * @param value  次の値を入れる列
     * @param named  @TableGenerator にテーブルの名前を書いたか
     */
    public record IdTable(String table, String key, String value, boolean named) {
    }

    /** 主キーの値を作る方法を、@Id を書いたフィールドか getter から読む。@TableGenerator は、どのクラスに書いたものも使える */
    private void idGenerator(List<JavaSources.TypeLocation> chain, JavaSources.TypeLocation loc, String className,
                             ExprEvaluator.Ctx ctx) {
        Set<TypeDeclaration<?>> seen = new java.util.HashSet<>();
        for (JavaSources.TypeLocation cur = loc; cur != null && seen.add(cur.type()) && seen.size() < 10;
                cur = parent(cur).orElse(null)) {
            ExprEvaluator.Ctx in = new ExprEvaluator.Ctx(cur.unit(), cur.type(), null);
            List<List<AnnotationExpr>> members = new ArrayList<>(List.of(cur.type().getAnnotations()));
            cur.type().getFields().forEach(f -> members.add(f.getAnnotations()));
            cur.type().getMethods().forEach(m -> members.add(m.getAnnotations()));
            for (List<AnnotationExpr> anns : members) {
                List<AnnotationExpr> tables = new ArrayList<>(anns.stream()
                        .filter(a -> a.getName().getIdentifier().equals("TableGenerator")).toList());
                annotation(anns, "TableGenerators").ifPresent(a -> tables.addAll(annotations(a, "value")));
                for (AnnotationExpr a : tables) {
                    String table = text(List.of(a), "TableGenerator", "table", in);
                    String schema = text(List.of(a), "TableGenerator", "schema", in);
                    IdTable made = new IdTable((schema == null || table == null ? "" : schema + ".")
                            + (table != null ? table : physical("hibernate_sequences")),
                            Optional.ofNullable(text(List.of(a), "TableGenerator", "pkColumnName", in))
                                    .orElse(physical("sequence_name")),
                            Optional.ofNullable(text(List.of(a), "TableGenerator", "valueColumnName", in))
                                    .orElse(physical("next_val")), table != null);
                    String name = Optional.ofNullable(text(List.of(a), "TableGenerator", "name", in)).orElse("");
                    idTables.putIfAbsent(name, made);
                    // Jakarta Persistence 3.2 では、同じ所に書いた @TableGenerator に名前を付けなくてよい
                    if (annotation(anns, "GeneratedValue").isPresent() && name.isEmpty()) {
                        idTables.put("|" + className, made);
                        idGenerators.putIfAbsent(className, "|" + className);
                    }
                }
                annotation(anns, "GeneratedValue").filter(a -> hasId(anns)).ifPresent(a -> {
                    String generator = text(anns, "GeneratedValue", "generator", in);
                    if (generator != null || a.toString().contains("TABLE")) {
                        idGenerators.putIfAbsent(className, generator == null ? "" : generator);
                    }
                    if (a.toString().contains("TABLE")) {
                        idsFromTables.add(className);
                    }
                });
            }
        }
    }

    /** エンティティの主キーの値を作るテーブル。テーブルを使わなければ null */
    public IdTable idTable(Entity e) {
        String generator = idGenerators.get(e.className());
        IdTable written = generator == null ? null : idTables.get(generator);
        // @TableGenerator の無い名前を書いても、Hibernate は既定のテーブルを使う
        return written == null && idsFromTables.contains(e.className())
                ? new IdTable(physical("hibernate_sequences"), physical("sequence_name"), physical("next_val"), false) : written;
    }

    /**
     * @SQLInsert などに書いた SQL を、アノテーションの名前とテーブルの名前から引く。table を書いていなければ、エンティティの
     * 主なテーブルのためのもので、テーブルの名前を空にする
     *
     * @param unread SQL を読めないアノテーションを足す所
     * @param main   エンティティの主なテーブル
     */
    private Map<String, String> customSqls(List<AnnotationExpr> own, ExprEvaluator.Ctx ctx, List<AnnotationExpr> unread,
                                           String className, String main) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String name : List.of("SQLInsert", "SQLUpdate", "SQLDelete", "SQLSelect")) {
            List<AnnotationExpr> all = new ArrayList<>(own.stream().filter(a -> a.getName().getIdentifier().equals(name)).toList());
            annotation(own, name + "s").ifPresent(a -> all.addAll(annotations(a, "value")));
            for (AnnotationExpr a : all) {
                String sql = text(List.of(a), name, "sql", ctx);
                String table = text(List.of(a), name, "table", ctx);
                if (sql == null) {
                    unread.add(a);
                } else {
                    String key = name + " " + (table == null ? "" : physical(table).toLowerCase(Locale.ROOT));
                    if (out.putIfAbsent(key, sql) != null) {
                        spareSqls.computeIfAbsent(className + " " + name, k -> new ArrayList<>()).add(sql);
                    }
                }
            }
            // Hibernate は、主なテーブルの名前を table に書いたものを先に使う
            String named = main == null ? null : out.get(name + " " + simpleName(main));
            if (named != null && out.containsKey(name + " ")) {
                spareSqls.computeIfAbsent(className + " " + name, k -> new ArrayList<>()).add(out.put(name + " ", named));
            }
        }
        String loader = text(own, "Loader", "namedQuery", ctx);
        List<AnnotationExpr> queries = new ArrayList<>(own.stream()
                .filter(a -> a.getName().getIdentifier().equals("NamedNativeQuery")).toList());
        annotation(own, "NamedNativeQueries").ifPresent(a -> queries.addAll(annotations(a, "value")));
        for (AnnotationExpr a : queries) {
            String sql = text(List.of(a), "NamedNativeQuery", "query", ctx);
            if (loader != null && sql != null && loader.equals(text(List.of(a), "NamedNativeQuery", "name", ctx))) {
                out.put("Loader", sql);
            }
        }
        return out;
    }

    /**
     * Hibernate がテーブル table に作る SQL の代わりに実行する、エンティティに書いた SQL。書いていなければ null
     *
     * @param kind INSERT（@SQLInsert）、UPDATE（@SQLUpdate）、DELETE（@SQLDelete）、SELECT（主キーで読む SQL の代わりの
     *             @SQLSelect と @Loader）
     */
    public String customSql(Entity e, String kind, String table) {
        Map<String, String> found = customSqls.getOrDefault(e.className(), Map.of());
        String name = "SQL" + kind.charAt(0) + kind.substring(1).toLowerCase(Locale.ROOT) + " ";
        String main = table.equals(e.table()) ? found.get(name) : null;
        String simple = simpleName(table);
        if (main == null && found.containsKey(name + simple)) {
            return found.get(name + simple);
        }
        if (main == null && joinedParents.getOrDefault(e.className(), Set.of()).contains(table)) {
            // 継承の JOINED の親のテーブルは、親のエンティティに書いた SQL を使う
            return byClass.values().stream().filter(p -> p != e && p.table().equals(table) && descendants(p).contains(e))
                    .map(p -> customSqls.getOrDefault(p.className(), Map.of()).get(name)).filter(java.util.Objects::nonNull)
                    .findFirst().orElse(null);
        }
        return main == null && kind.equals("SELECT") ? found.get("Loader") : main;
    }

    private static String simpleName(String table) {
        return table.substring(table.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    /**
     * エンティティか親に書いてあるのに、Hibernate が実行しない @SQLInsert などの SQL があることを知らせる注意。同じテーブルの 2 つめと、
     * 継承の SINGLE_TABLE と TABLE_PER_CLASS の親に書いたもの（どちらも Hibernate 6.6 を動かして確かめた）
     *
     * @param kinds INSERT、UPDATE、DELETE のうち、文で実行するもの
     */
    public List<String> unusedSqls(Entity e, String... kinds) {
        List<String> out = new ArrayList<>();
        Map<String, List<String>> parents = new LinkedHashMap<>();
        for (String kind : kinds) {
            String name = "SQL" + kind.charAt(0) + kind.substring(1).toLowerCase(Locale.ROOT);
            List<String> spare = spareSqls.getOrDefault(e.className() + " " + name, List.of());
            if (!spare.isEmpty()) {
                List<String> tables = spare.stream().flatMap(s -> SqlShape.tables(s).stream()).distinct().toList();
                out.add("同じテーブルに 2 つ以上書いた @" + name + " のうち、Hibernate が実行するのは 1 つだけです。実行しない SQL"
                        + (tables.isEmpty() ? "" : " のテーブル " + String.join("、", tables)) + " は入っていません。");
            }
            if (customSql(e, kind, e.table()) == null) {
                byClass.values().stream().filter(p -> p != e && descendants(p).contains(e)
                                && !joinedParents.getOrDefault(e.className(), Set.of()).contains(p.table())
                                && customSql(p, kind, p.table()) != null)
                        .forEach(p -> parents.computeIfAbsent(p.entityName(), k -> new ArrayList<>()).add("@" + name));
            }
        }
        parents.forEach((parent, names) -> out.add("親の " + parent + " に書いた " + String.join(" と ", names)
                + " は、Hibernate が子の " + e.entityName() + " には使わないので、Hibernate が作る SQL を出しています。"));
        return out;
    }

    /** @SoftDelete に書いた（書いていなければ既定の）列と、削除していない行の値 */
    private Discriminator softDelete(AnnotationExpr a, List<AnnotationExpr> anns, String table, ExprEvaluator.Ctx ctx) {
        boolean active = a.toString().contains("ACTIVE");
        String name = text(anns, "SoftDelete", "columnName", ctx);
        return new Discriminator(table, name != null ? name : active ? "active" : "deleted", active ? "true" : "false",
                true);
    }

    /** コレクション f の行を、削除したことにする列と、削除していない行の値。@SoftDelete を書いていなければ null */
    public Discriminator linkSoftDelete(Field f) {
        return linkSoftDeletes.get(f);
    }

    /** アノテーションの member に書いたアノテーション。1 つでも配列でもよい */
    private static List<AnnotationExpr> annotations(AnnotationExpr a, String member) {
        com.github.javaparser.ast.expr.Expression value = JavaMapperReader.member(a, member).orElse(null);
        List<com.github.javaparser.ast.expr.Expression> list = new ArrayList<>();
        if (value instanceof ArrayInitializerExpr arr) {
            list.addAll(arr.getValues());
        } else if (value != null) {
            list.add(value);
        }
        return list.stream().filter(e -> e instanceof AnnotationExpr).map(e -> (AnnotationExpr) e).toList();
    }

    /** @JoinColumn の並びの、列の名前と参照先の列。名前を書いていなければ、列の名前は null */
    private List<JoinPair> joinPairs(List<AnnotationExpr> columns, ExprEvaluator.Ctx ctx) {
        List<JoinPair> out = new ArrayList<>();
        for (AnnotationExpr c : columns) {
            out.add(new JoinPair(text(List.of(c), "JoinColumn", "name", ctx), text(List.of(c), "JoinColumn", "referencedColumnName", ctx)));
        }
        return out;
    }

    /** アノテーションに書いた文字列。書いていないか空なら null */
    private String text(List<AnnotationExpr> anns, String annotation, String member, ExprEvaluator.Ctx ctx) {
        return annotation(anns, annotation).flatMap(a -> JavaMapperReader.member(a, member))
                .map(e -> unquote(evaluator.eval(e, ctx))).filter(s -> !s.isBlank()).orElse(null);
    }

    /** 継承の SINGLE_TABLE で、行がどのエンティティのものかを見分ける列と、このエンティティの値。継承が無ければ null */
    public Discriminator discriminator(Entity e) {
        Discriminator d = discriminators.get(e.className());
        return d == null || d.parent() && descendants(e).isEmpty() ? null : d;
    }

    /** エンティティの行を作るときに、フィールドの無い列にも値を入れる列（見分ける列と、@SoftDelete の列） */
    public List<Discriminator> extraColumns(Entity e) {
        List<Discriminator> out = new ArrayList<>();
        for (Discriminator d : new Discriminator[] {discriminator(e), joinedDiscriminators.get(e.className()),
                softDeletes.get(e.className())}) {
            if (d != null) {
                out.add(d);
            }
        }
        return out;
    }

    /** 継承の子を見分ける列。JOINED の継承では、親に @DiscriminatorColumn を書いたときだけある。無ければ null */
    public Discriminator kind(Entity e) {
        Discriminator d = discriminator(e);
        return d != null ? d : joinedDiscriminators.get(e.className());
    }

    /** @SoftDelete のエンティティの、削除したことを書く列（table は、その列のあるテーブル）と値。@SoftDelete でなければ null */
    public Discriminator softDelete(Entity e) {
        Discriminator d = softDeletes.get(e.className());
        return d == null ? null : new Discriminator(d.table(), d.column(), d.value().equals("true") ? "false" : "true",
                true);
    }

    /** 1 件ずつの削除で、DELETE の代わりに実行する UPDATE（@SQLDelete か @SoftDelete）。無ければ null */
    public String deleteSql(Entity e) {
        Discriminator soft = softDelete(e);
        String written = customSql(e, "DELETE", e.table());
        return written != null ? written : soft == null ? null
                : "UPDATE " + soft.table() + " SET " + soft.column() + " = " + soft.value() + " WHERE "
                        + String.join(" AND ", (idColumns(e).size() == 1 ? List.of(idColumnIn(e, soft.table()))
                                : idColumns(e)).stream().map(c -> c + " = ?").toList());
    }

    /**
     * Hibernate がエンティティのテーブルにいつも付ける条件。継承の SINGLE_TABLE の子を見分ける列、@SQLRestriction（@Where）、
     * @SoftDelete、@TenantId の条件を AND でつなぐ。無ければ null
     *
     * @param alias テーブルの別名を返す。引数は、主なテーブルとは別のテーブル（主なテーブルなら null）。別名を付けない
     *              ときは null を返す
     */
    public String condition(Entity e, java.util.function.UnaryOperator<String> alias) {
        List<String> out = new ArrayList<>();
        String main = alias.apply(null);
        String prefix = main == null ? "" : main + ".";
        Discriminator d = discriminator(e);
        if (d != null && !d.parent()) {
            List<String> values = new ArrayList<>(List.of(d.value()));
            descendants(e).stream().map(this::discriminator).filter(java.util.Objects::nonNull)
                    .map(Discriminator::value).forEach(values::add);
            out.add(prefix + d.column() + (values.size() == 1 ? " = " + values.get(0)
                    : " IN (" + String.join(", ", values) + ")"));
        }
        e.fields().values().stream().filter(tenantFields::contains).distinct().filter(f -> f.column() != null).forEach(f -> {
            String table = tableOf(f);
            out.add((main == null || table == null || table.equals(e.table()) ? prefix : alias.apply(table) + ".")
                    + f.column() + " = ?");
        });
        String restriction = restrictions.get(e.className());
        if (restriction != null) {
            out.add(main == null ? "(" + restriction + ")" : "(" + qualify(restriction, e, alias) + ")");
        }
        Discriminator soft = softDeletes.get(e.className());
        if (soft != null) {
            String at = main == null || soft.table().equals(e.table()) ? prefix : alias.apply(soft.table()) + ".";
            out.add(at + soft.column() + " = " + soft.value());
        }
        return out.isEmpty() ? null : String.join(" AND ", out);
    }

    private static final java.util.regex.Pattern SQL_WORD = java.util.regex.Pattern.compile(
            "'(?:[^']|'')*'|(?<![\\w.])[A-Za-z_]\\w*(?![\\w.]|\\s*\\()");

    /** SQL の条件に書いたエンティティの列に、テーブルの別名を付ける */
    private String qualify(String sql, Entity e, java.util.function.UnaryOperator<String> alias) {
        Set<String> columns = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        columns.addAll(columns(e));
        Map<String, List<String>> others = otherTables(e);
        return SQL_WORD.matcher(sql).replaceAll(m -> {
            String word = m.group();
            String table = columns.contains(word) ? null : others.entrySet().stream().filter(o -> o.getValue().stream()
                    .anyMatch(word::equalsIgnoreCase)).map(Map.Entry::getKey).findFirst().orElse("");
            return java.util.regex.Matcher.quoteReplacement(word.startsWith("'") || "".equals(table) ? word
                    : alias.apply(table) + "." + word);
        });
    }

    /** 楽観ロックの列（@Version）が table にあれば、その列。無ければ null */
    public String versionColumn(Entity e, String table) {
        return e.fields().values().stream().filter(versionFields::contains)
                .filter(f -> table.equals(tableOf(f) != null ? tableOf(f) : e.table()))
                .map(Field::column).findFirst().orElse(null);
    }

    /** @Subselect のエンティティか。テーブルが無いので、読むことしかできない */
    public boolean subselect(Entity e) {
        return e.table().startsWith("(");
    }

    /** @NaturalId のフィールドの列。無ければ空 */
    public List<String> naturalIdColumns(Entity e) {
        return e.fields().entrySet().stream().filter(f -> !f.getKey().equals(ID_KEY) && naturalIds.contains(f.getValue()))
                .flatMap(f -> columns(Map.of(f.getKey(), f.getValue())).stream()).toList();
    }

    /**
     * Hibernate Envers がエンティティを書き込むたびに行を足す履歴のテーブル。
     *
     * @param tables   履歴のテーブルから、履歴に残す列（主キーを除く）。JOINED の継承の親のテーブルなども入れる
     * @param revision 変更の番号と時刻を入れるテーブル（REVINFO か、@RevisionEntity のエンティティのテーブル）
     * @param idColumn revision の主キーの列
     * @param rev      履歴のテーブルの、変更の番号の列
     * @param type     履歴のテーブルの、変更の種類の列
     */
    public record Audit(Map<String, List<String>> tables, String revision, String idColumn, String rev, String type) {
    }

    private static boolean envers(CompilationUnit unit, AnnotationExpr a) {
        String name = "org.hibernate.envers.Audited";
        return a.getNameAsString().equals(name) || Imports.of(unit).resolve("Audited", name::equals) != null;
    }

    /** クラスに Envers の @Audited を付けているか */
    private static boolean auditedType(TypeDeclaration<?> t) {
        return t != null && annotation(t.getAnnotations(), "Audited")
                .filter(a -> envers(t.findCompilationUnit().orElse(null), a)).isPresent();
    }

    /** フィールドの値を、Envers の履歴に残すか */
    private boolean audited(Field f) {
        return !notAudited.contains(f) && (audited.contains(f) || auditedType(declaredIn.get(f)));
    }

    /** エンティティの履歴のテーブル。Envers の @Audited を付けていなければ null */
    public Audit audit(Entity e) {
        boolean any = e.fields().values().stream().anyMatch(this::audited);
        JavaSources.TypeLocation loc = locations.get(e.className());
        if (loc == null || !any && !auditedType(loc.type())) {
            return null;
        }
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(loc.unit(), loc.type(), null);
        String table = text(loc.type().getAnnotations(), "AuditTable", "value", ctx);
        String schema = text(loc.type().getAnnotations(), "AuditTable", "schema", ctx);
        Map<String, List<String>> tables = new LinkedHashMap<>();
        tables.put(table == null ? auditTable(e.table()) : schema == null ? table : schema + "." + table, new ArrayList<>());
        List<String> main = tables.values().iterator().next();
        e.fields().forEach((name, f) -> {
            if (!name.equals(ID_KEY) && !idFields.contains(f) && audited(f)) {
                List<String> cols = tableOf(f) == null ? main
                        : tables.computeIfAbsent(auditTable(tableOf(f)), k -> new ArrayList<>());
                columns(Map.of(name, f)).stream().filter(c -> !cols.contains(c)).forEach(cols::add);
            }
        });
        Entity revision = byClass.values().stream().filter(x -> annotation(locations.get(x.className()).type().getAnnotations(),
                "RevisionEntity").isPresent()).findFirst().orElse(null);
        return new Audit(tables, revision == null ? physical("REVINFO") : revision.table(),
                revision == null ? physical("REV") : idColumn(revision), physical(envers("revision_field_name", "REV")),
                physical(envers("revision_type_field_name", "REVTYPE")));
    }

    /** テーブルの履歴のテーブルの名前。Spring Boot では、Envers の名前も命名の規則を通るので小文字になる */
    private String auditTable(String table) {
        int dot = table.lastIndexOf('.') + 1;
        return table.substring(0, dot) + physical(envers("audit_table_prefix", "") + table.substring(dot)
                + envers("audit_table_suffix", "_AUD"));
    }

    /** コレクション f の結合のテーブル table の、履歴のテーブル。履歴に残さなければ null */
    public String auditLink(Field f, String table) {
        return !audited(f) ? null : auditJoinTables.containsKey(f) ? auditJoinTables.get(f) : auditTable(table);
    }

    /** 設定ファイルに書いた Envers の設定（org.hibernate.envers.audit_table_suffix など）。無ければ value */
    private String envers(String name, String value) {
        for (String key : List.of("org.hibernate.envers." + name, "spring.jpa.properties.org.hibernate.envers." + name)) {
            List<String> found = sources.settings("${" + key + "}");
            if (!found.isEmpty() && !found.get(0).contains("${")) {
                return found.get(0);
            }
        }
        return value;
    }

    /** 読まないアノテーション（@Filter、@SQLInsert など）があることを知らせる注意。無ければ null */
    public String customNote(Entity e) {
        return customNotes.get(e.className());
    }

    /** Map のキーか List の順番を入れる列（@MapKeyColumn、@OrderColumn）。分からなければ null */
    public String keyColumn(Field f) {
        return f == null ? null : keyColumns.get(f);
    }

    /**
     * 継承の JOINED では、親のエンティティ（とその上の @MappedSuperclass）に書いたフィールドは、親のテーブルに入る。
     * 主キーは子のテーブルにもあるので、子のテーブルのままにする
     */
    private void joinedTables(JavaSources.TypeLocation loc, String className, Map<String, Field> fields) {
        List<JavaSources.TypeLocation> chain = new ArrayList<>();
        Set<TypeDeclaration<?>> seen = new java.util.HashSet<>();
        for (JavaSources.TypeLocation cur = loc; cur != null && seen.add(cur.type()) && chain.size() < 10;
                cur = parent(cur).orElse(null)) {
            chain.add(cur);
        }
        for (JavaSources.TypeLocation p : chain.subList(1, chain.size())) {
            if (annotation(p.type().getAnnotations(), "Entity").isPresent()) {
                allChildren.computeIfAbsent(JavaMapperReader.namespace(p.unit(), p.type()).replace('$', '.'),
                        k -> new java.util.LinkedHashSet<>()).add(className);
            }
        }
        boolean joined = strategy(chain, "JOINED");
        if (joined || strategy(chain, "TABLE_PER_CLASS")) {
            for (JavaSources.TypeLocation p : chain.subList(1, chain.size())) {
                if (annotation(p.type().getAnnotations(), "Entity").isPresent()) {
                    (joined ? joinedChildren : unionChildren).computeIfAbsent(JavaMapperReader.namespace(p.unit(),
                            p.type()).replace('$', '.'), k -> new java.util.LinkedHashSet<>()).add(className);
                    if (joined) {
                        joinedParents.computeIfAbsent(className, k -> new java.util.LinkedHashSet<>())
                                .add(read(p).table());
                    }
                }
            }
        }
        if (!joined) {
            return;
        }
        Field id = fields.get(ID_KEY);
        for (Field f : fields.values()) {
            TypeDeclaration<?> owner = declaredIn.get(f);
            if (f == id || owner == null || owner == loc.type() || fieldTables.containsKey(f)) {
                continue;
            }
            // フィールドを書いたクラスから子の側へたどって、いちばん近いエンティティのテーブルに入る
            int at = -1;
            for (int i = 0; i < chain.size(); i++) {
                if (chain.get(i).type() == owner) {
                    at = i;
                }
            }
            for (int i = at; i > 0; i--) {
                if (annotation(chain.get(i).type().getAnnotations(), "Entity").isPresent()) {
                    fieldTables.put(f, read(chain.get(i)).table());
                    break;
                }
            }
        }
    }

    /** 継承の連なりのエンティティのどれかに、その継承の方式を書いているか */
    private static boolean strategy(List<JavaSources.TypeLocation> chain, String name) {
        return chain.stream().anyMatch(c -> annotation(c.type().getAnnotations(), "Entity").isPresent()
                && annotation(c.type().getAnnotations(), "Inheritance").map(a -> a.toString().contains(name))
                        .orElse(false));
    }

    /**
     * 継承の JOINED の子のエンティティのテーブル。親のエンティティを読むと、子のテーブルも外部結合で読み、削除すると
     * 子のテーブルの行も消える。子が無ければ空
     */
    public List<String> childTables(Entity e) {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (String name : joinedChildren.getOrDefault(e.className(), Set.of())) {
            Entity child = byClass.get(name);
            if (child != null) {
                out.add(child.table());
                out.addAll(otherTables(child).keySet());
            }
        }
        out.remove(e.table());
        out.removeAll(otherTables(e).keySet());
        return List.copyOf(out);
    }

    /**
     * 親のエンティティに無いフィールド name を持つ、子のエンティティ（a.rate の a が親のエンティティのとき）。同じテーブルの同じ列に
     * なるもの（フィールドを受け継いだ孫など）は 1 つだけ返す。無ければ空
     */
    public List<Entity> childrenWithField(Entity e, String name) {
        Map<String, Entity> out = new LinkedHashMap<>();
        for (String child : allChildren.getOrDefault(e.className(), Set.of())) {
            Entity c = byClass.get(child);
            Field f = c == null ? null : c.field(name);
            if (f != null) {
                out.putIfAbsent((tableOf(f) != null ? tableOf(f) : c.table()) + "." + f.column(), c);
            }
        }
        return List.copyOf(out.values());
    }

    /** エンティティの行を作るときに、いつも行を作るほかのテーブル（継承の JOINED の親のテーブル） */
    public Set<String> parentTables(Entity e) {
        return joinedParents.getOrDefault(e.className(), Set.of());
    }

    /** 副問い合わせを書いた @Formula のフィールドがあることを知らせる注意。無ければ null */
    public String formulaNote(Entity e) {
        List<String> names = e.fields().values().stream()
                .filter(f -> formulas.getOrDefault(f, "").toLowerCase(Locale.ROOT).contains("select"))
                .map(Field::name).distinct().toList();
        return names.isEmpty() ? null : "エンティティ " + e.entityName() + " の @Formula のフィールド（"
                + String.join("、", names) + "）は、読むときに副問い合わせを実行します。そのテーブルと列は入っていません。";
    }

    /** 継承の TABLE_PER_CLASS の子のエンティティ。親のエンティティを読むか更新すると、子のテーブルでも同じことをする */
    public List<Entity> unionEntities(Entity e) {
        // abstract の子（親と子の間のクラス）には、自分のテーブルが無い
        return unionChildren.getOrDefault(e.className(), Set.of()).stream().filter(x -> !abstractUnions.contains(x))
                .map(byClass::get).filter(java.util.Objects::nonNull).toList();
    }

    /** 子のエンティティ（孫を含む） */
    public List<Entity> descendants(Entity e) {
        return allChildren.getOrDefault(e.className(), Set.of()).stream().map(byClass::get)
                .filter(java.util.Objects::nonNull).toList();
    }

    /**
     * エンティティを読むと、一緒に読む関連（すぐに読む EAGER の関連）があることを知らせる注意。無ければ null
     *
     * @param sql できあがった SQL。ここで使っているテーブルの関連は注意に出さない
     */
    public String eagerNote(Entity e, String sql) {
        List<String> names = new ArrayList<>();
        eagerTables(e, e.fields(), "", sql, names, new java.util.HashSet<>(Set.of(e.className())));
        return names.isEmpty() ? null : eagerNoteStart(e) + String.join("、", names)
                + " もすぐに読みます。そのテーブルは入っていません。";
    }

    /** {@link #eagerNote} の注意の始まり */
    static String eagerNoteStart(Entity e) {
        return "エンティティ " + e.entityName() + " を読むと、関連 ";
    }

    /** すぐに読む関連と要素のコレクションの「名前（テーブル）」。埋め込みのクラスの中と、関連先がすぐに読む関連も入れる */
    private void eagerTables(Entity e, Map<String, Field> fields, String prefix, String sql, List<String> names,
                             Set<String> seen) {
        fields.forEach((name, f) -> {
            if (name.equals(ID_KEY)) {
                return;
            }
            if (f.embedded()) {
                eagerTables(e, embeddedFields(f), prefix + name + ".", sql, names, seen);
                return;
            }
            if (!eagerFields.contains(f)) {
                return;
            }
            Entity target = f.relation() ? byClass(f.target()) : null;
            CollectionSource rows = collection(e, f);
            Set<String> tables = new java.util.LinkedHashSet<>();
            if (rows != null) {
                tables.add(rows.table());
            }
            if (target != null) {
                tables.add(target.table());
            }
            tables.removeIf(t -> java.util.regex.Pattern.compile("(?i)\\b(?:FROM|JOIN|INTO|UPDATE)\\s+"
                    + java.util.regex.Pattern.quote(t) + "(?![\\w.])").matcher(sql).find());
            if (!tables.isEmpty()) {
                names.add(prefix + name + "（" + String.join("、", tables) + "）");
            }
            // 同じエンティティへの別の関連（main と sub）の先も、それぞれ出す。同じエンティティに戻る関連はたどらない
            if (target != null && names.size() < 30 && !seen.contains(target.className())) {
                Set<String> path = new java.util.HashSet<>(seen);
                path.add(target.className());
                eagerTables(target, target.fields(), prefix + name + ".", sql, names, path);
            }
        });
    }

    /**
     * エンティティの行をまとめて削除するときに、一緒に行を削除するテーブル（結合のテーブルと @ElementCollection のテーブル）と、
     * その DELETE。相手の側に @JoinTable を書いた多対多の関連と、子のエンティティの関連も入れる
     */
    public Map<String, String> collectionTables(Entity e) {
        Map<String, String> out = new LinkedHashMap<>();
        List<Entity> all = new ArrayList<>(List.of(e));
        all.addAll(descendants(e));
        for (Entity x : all) {
            x.fields().forEach((name, f) -> {
                CollectionSource c = name.equals(ID_KEY) ? null : collection(x, f);
                if (c != null && c.link() != null) {
                    String restriction = linkRestriction(c.link(), null);
                    out.putIfAbsent(c.table(), "DELETE FROM " + c.table() + " WHERE " + (c.owner().size() == 1
                            ? c.owner().get(0).column() + " IN (?)" : String.join(" AND ", c.owner().stream()
                                    .map(p -> p.column() + " = ?").toList()))
                            + (restriction == null ? "" : " AND " + restriction));
                }
            });
        }
        return out;
    }

    /**
     * コレクションの行のあるテーブル。
     *
     * @param table       結合のテーブル、要素のコレクションのテーブルか、関連先のエンティティのテーブル
     * @param owner       コレクションを持つエンティティを指す列と、その参照先の列
     * @param valueColumn 要素の値か、関連先のエンティティの主キーの列
     * @param link        結合のテーブルか要素のコレクションのテーブルのときの、それを書いたフィールド。関連先のエンティティの
     *                    テーブルなら null
     * @param target      関連先のエンティティのテーブルのときの、そのエンティティ。それ以外は null
     */
    public record CollectionSource(String table, List<JoinPair> owner, String valueColumn, Field link,
                                   Entity target) {
    }

    /** エンティティ e のコレクションのフィールド f の行のあるテーブル。コレクションでないか、分からなければ null */
    public CollectionSource collection(Entity e, Field f) {
        if (!f.collection()) {
            return null;
        }
        JoinTable elements = elementCollectionTable(e, f).orElse(null);
        if (elements != null) {
            return new CollectionSource(elements.table(), elements.owners(),
                    elements.otherColumn() != null ? elements.otherColumn() : elements.owningColumn(), f, null);
        }
        Entity target = f.relation() ? byClass(f.target()) : null;
        if (target == null) {
            return null;
        }
        if (f.targetColumn() != null) {
            return new CollectionSource(target.table(), foreignKey(f, e), idColumn(target), null, target);
        }
        if (f.mappedBy() == null) {
            JoinTable t = joinTable(e, f, target);
            return new CollectionSource(t.table(), t.owners(), t.otherColumn(), f, null);
        }
        Field back = target.field(f.mappedBy());
        if (back == null) {
            return null;
        }
        if (back.column() != null) {
            return new CollectionSource(tableOf(back) != null ? tableOf(back) : target.table(),
                    foreignKey(back, e), idColumn(target), null, target);
        }
        if (!back.collection()) {
            return null;
        }
        JoinTable t = joinTable(target, back, e);
        return new CollectionSource(t.table(), t.others(), t.owningColumn(), back, null);
    }

    /** フィールドが入る、エンティティの主なテーブルとは別のテーブル。主なテーブルに入るなら null */
    public String tableOf(Field f) {
        return fieldTables.get(f);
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
            // 方式を書かない @Inheritance は、既定の SINGLE_TABLE
            if (inh.isPresent() && (inh.get().toString().contains("JOINED")
                    || inh.get().toString().contains("TABLE_PER_CLASS"))) {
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
        collectFields(loc, out, seen, propertyAccess(loc));
    }

    /**
     * Spring Data JPA の AbstractPersistable と AbstractAuditable を継承したクラスの、親クラスの場所。ライブラリのソースは
     * 読まないので、同じフィールドを持つクラスをここで作る。ほかのクラスを継承していれば空
     */
    private Optional<JavaSources.TypeLocation> libraryParent(JavaSources.TypeLocation loc) {
        if (!(loc.type() instanceof ClassOrInterfaceDeclaration c) || c.getExtendedTypes().isEmpty()) {
            return Optional.empty();
        }
        ClassOrInterfaceType up = c.getExtendedTypes(0);
        String name = up.getNameAsString();
        if (!name.equals("AbstractPersistable") && !name.equals("AbstractAuditable")) {
            return Optional.empty();
        }
        List<Type> args = up.getTypeArguments().map(a -> (List<Type>) a).orElse(List.of());
        boolean auditable = name.equals("AbstractAuditable") && args.size() == 2;
        String user = auditable ? qualifyEntity(args.get(0).asString(), loc.unit()) : "";
        String id = args.isEmpty() ? "Object" : args.get(args.size() - 1).asString();
        CompilationUnit unit = com.github.javaparser.StaticJavaParser.parse("@MappedSuperclass class " + name
                + " { @Id @GeneratedValue private " + id + " id; "
                + (auditable ? "@ManyToOne private " + user + " createdBy; private java.util.Date createdDate; @ManyToOne private "
                        + user + " lastModifiedBy; private java.util.Date lastModifiedDate; " : "") + "}");
        return Optional.of(new JavaSources.TypeLocation(loc.file(), unit, unit.getType(0)));
    }

    /**
     * @param propertyAccess getter に書いたアノテーションで列を決めるか（JPA の AccessType.PROPERTY）。
     *                       クラスに @Access を書いたときは、そのクラスだけ @Access に従う
     */
    private void collectFields(JavaSources.TypeLocation loc, Map<String, Field> out, Set<TypeDeclaration<?>> seen,
                               boolean propertyAccess) {
        if (!seen.add(loc.type())) {
            return;
        }
        // クラスに書いた @Access はそのクラスだけに効く。親クラスは、@Id を書いた所で決まる既定に従う
        parent(loc).ifPresent(p -> collectFields(p, out, seen,
                declaredAccess(loc.type()) == null ? propertyAccess : defaultAccess(loc).orElse(propertyAccess)));
        if (parent(loc).isEmpty()) {
            libraryParent(loc).ifPresent(p -> collectFields(p, out, seen, false));
        }
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(loc.unit(), loc.type(), null);
        // クラスに書いた @AttributeOverride は、親クラスから受け継いだフィールドの列の名前を変える
        override(out, overrides(loc.type().getAnnotations(), ctx));
        if (loc.type() instanceof com.github.javaparser.ast.body.RecordDeclaration record) {
            // レコードで書いた @Embeddable
            for (com.github.javaparser.ast.body.Parameter p : record.getParameters()) {
                if (annotation(p.getAnnotations(), "Transient").isEmpty()) {
                    Field f = field(p.getAnnotations(), p.getNameAsString(), p.getType(), loc.unit(), ctx);
                    declaredIn.put(f, loc.type());
                    put(out, f, p.getAnnotations(), p.getType(), ctx);
                }
            }
        }
        Boolean declared = declaredAccess(loc.type());
        if (declared != null ? declared : propertyAccess) {
            for (MethodDeclaration m : loc.type().getMethods()) {
                String name = propertyName(m);
                if (name == null || annotation(m.getAnnotations(), "Transient").isPresent()) {
                    continue;
                }
                add(out, loc, m.getAnnotations(), name, m.getType(), ctx);
            }
            for (FieldDeclaration fd : loc.type().getFields()) {
                boolean access = accessOf(fd.getAnnotations()) == Boolean.FALSE;
                for (VariableDeclarator v : fd.isStatic() ? List.<VariableDeclarator>of() : fd.getVariables()) {
                    String getter = (v.getTypeAsString().equals("boolean") ? "is" : "get")
                            + Character.toUpperCase(v.getNameAsString().charAt(0)) + v.getNameAsString().substring(1);
                    if (access) {
                        add(out, loc, fd.getAnnotations(), v.getNameAsString(), v.getType(), ctx);
                    } else if (!out.containsKey(v.getNameAsString()) && loc.type().getMethodsByName(getter).isEmpty()
                            && lombokGetter(loc.type(), fd)) {
                        // Lombok の作る getter。フィールドに書いたアノテーションは getter に付かないので、
                        // onMethod に書いたものだけを読む
                        add(out, loc, onMethod(fd), v.getNameAsString(), v.getType(), ctx);
                    }
                }
            }
            return;
        }
        for (FieldDeclaration fd : loc.type().getFields()) {
            if (fd.isStatic() || fd.isTransient() || annotation(fd.getAnnotations(), "Transient").isPresent()) {
                continue;
            }
            for (VariableDeclarator v : fd.getVariables()) {
                add(out, loc, fd.getAnnotations(), v.getNameAsString(), v.getType(), ctx);
            }
        }
        for (MethodDeclaration m : loc.type().getMethods()) {
            // getter に @Access(AccessType.PROPERTY) を書いたプロパティだけは、getter のアノテーションで列を決める
            if (propertyName(m) != null && accessOf(m.getAnnotations()) == Boolean.TRUE) {
                add(out, loc, m.getAnnotations(), propertyName(m), m.getType(), ctx);
            }
        }
    }

    private void add(Map<String, Field> out, JavaSources.TypeLocation loc, List<AnnotationExpr> anns, String name, Type type,
                     ExprEvaluator.Ctx ctx) {
        Field f = field(anns, name, type, loc.unit(), ctx);
        declaredIn.put(f, loc.type());
        put(out, f, anns, type, ctx);
    }

    /** クラスかフィールドに Lombok の @Getter、@Data、@Value を付けて、getter を作らせているか */
    private static boolean lombokGetter(TypeDeclaration<?> type, FieldDeclaration fd) {
        return java.util.stream.Stream.concat(type.getAnnotations().stream(), fd.getAnnotations().stream())
                .anyMatch(a -> List.of("Getter", "Data", "Value").contains(a.getName().getIdentifier())
                        && !a.toString().contains("AccessLevel.NONE"));
    }

    /** @Getter(onMethod_ = {@Id, @Column(name = "a")}) のように、Lombok の作る getter に付けるアノテーション */
    private static List<AnnotationExpr> onMethod(FieldDeclaration fd) {
        return annotation(fd.getAnnotations(), "Getter").map(g -> g.findAll(AnnotationExpr.class, a -> a != g
                && !a.getNameAsString().startsWith("_"))).orElse(List.of());
    }

    /** @AttributeOverride と @AttributeOverrides に書いた、フィールドの名前と列の名前 */
    private Map<String, String> overrides(List<AnnotationExpr> anns, ExprEvaluator.Ctx ctx) {
        List<AnnotationExpr> list = new ArrayList<>();
        annotation(anns, "AttributeOverrides").flatMap(a -> JavaMapperReader.member(a, "value")).ifPresent(v -> {
            if (v instanceof ArrayInitializerExpr arr) {
                arr.getValues().stream().filter(x -> x instanceof AnnotationExpr).forEach(x -> list.add((AnnotationExpr) x));
            } else if (v instanceof AnnotationExpr one) {
                list.add(one);
            }
        });
        anns.stream().filter(a -> a.getName().getIdentifier().equals("AttributeOverride")).forEach(list::add);
        Map<String, String> out = new LinkedHashMap<>();
        for (AnnotationExpr a : list) {
            String name = JavaMapperReader.member(a, "name").map(e -> evaluator.eval(e, ctx)).orElse("");
            JavaMapperReader.member(a, "column").filter(c -> c instanceof AnnotationExpr)
                    .flatMap(c -> JavaMapperReader.member((AnnotationExpr) c, "name"))
                    .map(e -> unquote(evaluator.eval(e, ctx))).filter(c -> !c.isBlank() && !name.isBlank())
                    .ifPresent(c -> out.put(name, c));
        }
        return out;
    }

    /** フィールドの列の名前を、@AttributeOverride に書いたものに変える。a.b は、埋め込みのフィールド a の中の b を変える */
    private void override(Map<String, Field> fields, Map<String, String> columns) {
        columns.forEach((path, column) -> {
            int dot = path.indexOf('.');
            Field f = fields.get(dot < 0 ? path : path.substring(0, dot));
            if (f == null) {
                return;
            }
            if (dot >= 0) {
                if (f.embedded()) {
                    Map<String, String> inner = new LinkedHashMap<>(embeddedOverrides.getOrDefault(f, Map.of()));
                    inner.put(path.substring(dot + 1), column);
                    embeddedOverrides.put(f, inner);
                }
                return;
            }
            if (f.column() == null) {
                return;
            }
            rename(fields, f, column);
        });
    }

    private void put(Map<String, Field> out, Field f, List<AnnotationExpr> anns, Type type,
                     ExprEvaluator.Ctx ctx) {
        out.put(f.name(), f);
        if (annotation(anns, "Id").isPresent()) {
            idFields.add(f);
        }
        if (annotation(anns, "Version").isPresent()) {
            versionFields.add(f);
        }
        annotation(anns, "NaturalId").ifPresent(a -> {
            naturalIds.add(f);
            if (!a.toString().replace(" ", "").contains("mutable=true")) {
                notUpdated.add(f);
            }
        });
        if (annotation(anns, "TenantId").isPresent()) {
            tenantFields.add(f);
            notUpdated.add(f);
        }
        generated(f, anns);
        List<AnnotationExpr> expressions = new ArrayList<>();
        annotation(anns, "ColumnTransformers").ifPresent(a -> expressions.addAll(a.findAll(AnnotationExpr.class,
                x -> x.getName().getIdentifier().equals("ColumnTransformer"))));
        anns.stream().filter(a -> a.getName().getIdentifier().equals("ColumnTransformer")).forEach(expressions::add);
        for (AnnotationExpr a : expressions) {
            transforms.computeIfAbsent(f, k -> new ArrayList<>()).add(new Transform(expression(a, "forColumn", ctx),
                    expression(a, "read", ctx), expression(a, "write", ctx)));
        }
        if (annotation(anns, "Audited").filter(a -> envers(ctx.unit(), a)).isPresent()) {
            audited.add(f);
        }
        if (annotation(anns, "NotAudited").isPresent()) {
            notAudited.add(f);
        }
        String auditJoin = text(anns, "AuditJoinTable", "name", ctx);
        if (auditJoin != null) {
            auditJoinTables.put(f, auditJoin);
        }
        for (String relation : RELATIONS) {
            annotation(anns, relation).ifPresent(a -> {
                // 相手の側に外部キーのある OneToOne は、LAZY と書いても、Hibernate は行があるかを調べるためにすぐに読む
                boolean lazy = a.toString().contains("LAZY") && !(relation.equals("OneToOne") && f.mappedBy() != null);
                if (relation.endsWith("ToOne") ? !lazy : a.toString().contains("EAGER")) {
                    eagerFields.add(f);
                }
            });
        }
        if (annotation(anns, "ElementCollection").filter(a -> a.toString().contains("EAGER")).isPresent()
                || annotation(anns, "OneToOne").isPresent() && annotation(anns, "PrimaryKeyJoinColumn").isPresent()) {
            // 主キーで結ぶ OneToOne は、LAZY と書いても、Hibernate は行があるかを調べるためにすぐに読む
            eagerFields.add(f);
        }
        boolean map = type instanceof ClassOrInterfaceType c && c.getNameAsString().equals("Map");
        String key = null;
        if (annotation(anns, "OrderColumn").isPresent()) {
            key = Optional.ofNullable(text(anns, "OrderColumn", "name", ctx)).orElse(physical(f.name() + "_ORDER"));
        } else if (map && f.collection() && annotation(anns, "MapKey").isEmpty()) {
            key = Optional.ofNullable(text(anns, "MapKeyColumn", "name", ctx)).orElse(physical(f.name() + "_KEY"));
        }
        if (key != null) {
            keyColumns.put(f, key);
        }
        if (f.collection()) {
            String restriction = Optional.ofNullable(text(anns, "SQLRestriction", "value", ctx))
                    .orElse(text(anns, "Where", "clause", ctx));
            if (restriction != null) {
                fieldRestrictions.put(f, restriction);
            }
            String link = Optional.ofNullable(text(anns, "SQLJoinTableRestriction", "value", ctx))
                    .orElse(text(anns, "WhereJoinTable", "clause", ctx));
            if (link != null) {
                linkRestrictions.put(f, link);
            }
            annotation(anns, "SoftDelete").ifPresent(a -> linkSoftDeletes.put(f, softDelete(a, anns, null, ctx)));
        }
        for (String name : List.of("Column", "JoinColumn")) {
            annotation(anns, name).ifPresent(a -> {
                if (JavaMapperReader.member(a, "insertable").map(e -> e.toString().equals("false")).orElse(false)) {
                    notInserted.add(f);
                }
                if (JavaMapperReader.member(a, "updatable").map(e -> e.toString().equals("false")).orElse(false)) {
                    notUpdated.add(f);
                }
            });
        }
        if (annotation(anns, "Id").isPresent() || annotation(anns, "EmbeddedId").isPresent()) {
            out.put(ID_KEY, f);
        }
    }

    /**
     * データベースか Hibernate が値を作る列のうち、INSERT か UPDATE で書かないもの。Hibernate の EntityMetamodel と同じく、
     * データベースに作らせて値を渡さない列は、作る時（event）に関係なくどちらにも入れない。式（sql）か現在時刻で作る列は、
     * 作る時の文にだけ入れる。Hibernate のメモリーで作る列（@CreationTimestamp の既定）は、UPDATE でも今の値を書く
     */
    private void generated(Field f, List<AnnotationExpr> anns) {
        for (String name : List.of("GeneratedColumn", "Generated", "CreationTimestamp", "CurrentTimestamp")) {
            String a = annotation(anns, name).map(x -> x.toString().replaceAll("\\s+", "")).orElse(null);
            if (a == null || a.contains("writable=true") || a.contains("GenerationTime.NEVER")) {
                continue;
            }
            boolean inSql = switch (name) {
                case "Generated" -> a.contains("sql=\"") && !a.contains("sql=\"\"");
                case "CreationTimestamp" -> a.contains("SourceType.DB") || a.contains("source=DB");
                case "CurrentTimestamp" -> !a.contains("SourceType.VM") && !a.contains("source=VM");
                default -> false;
            };
            if (!inSql && name.endsWith("Timestamp")) {
                continue;
            }
            boolean update = a.contains("UPDATE") || a.contains("ALWAYS");
            boolean insert = a.contains("INSERT") || a.contains("ALWAYS") || !update;
            if (name.equals("CurrentTimestamp") && !a.contains("event=")) {
                update = true;
            }
            if (!inSql || !insert) {
                notInserted.add(f);
            }
            if (!inSql || !update) {
                notUpdated.add(f);
            }
        }
    }

    /** アノテーションの引数に書いた文字列。書いていなければ空文字 */
    private String expression(AnnotationExpr a, String member, ExprEvaluator.Ctx ctx) {
        return JavaMapperReader.member(a, member).map(e -> evaluator.eval(e, ctx)).orElse("").strip();
    }

    /** @ColumnTransformer に書いた、列（1 つだけなら空）と、読むときと書くときの式（書いていなければ空） */
    private record Transform(String column, String read, String write) {
    }

    /** INSERT と UPDATE で列に書く値。@ColumnTransformer の式が無ければ「?」 */
    public String writeValue(Entity e, String column) {
        for (Field f : e.fields().values()) {
            for (Transform t : transforms.getOrDefault(f, List.of())) {
                if (!t.write().isEmpty() && (t.column().isEmpty() ? column.equals(f.column()) : column.equalsIgnoreCase(t.column()))) {
                    return t.write();
                }
            }
        }
        return "?";
    }

    /** @ColumnTransformer の式で読み書きする列があることを知らせる注意。無ければ null */
    public String transformNote(Entity e) {
        List<String> out = new ArrayList<>();
        boolean others = false;
        for (Field f : new java.util.LinkedHashSet<>(e.fields().values())) {
            for (Transform t : transforms.getOrDefault(f, List.of())) {
                String column = t.column().isEmpty() ? f.column() : t.column();
                out.add(column + "（" + String.join("、", java.util.stream.Stream.of(t.read().isEmpty() ? "" : "読む式 " + t.read(),
                        t.write().isEmpty() ? "" : "書く式 " + t.write()).filter(x -> !x.isEmpty()).toList()) + "）");
                // 列の名前のほかに、関数の名前でもキーワードでもない語があれば、ほかの列かテーブルを使っている
                others |= SQL_WORD.matcher(t.read() + " " + t.write()).results().map(java.util.regex.MatchResult::group)
                        .anyMatch(w -> !w.startsWith("'") && !w.equalsIgnoreCase(column)
                                && !SQL_KEYWORDS.contains(w.toUpperCase(Locale.ROOT)));
            }
        }
        return out.isEmpty() ? null : "エンティティ " + e.entityName() + " は、@ColumnTransformer に書いた式で列を読み書きします: "
                + String.join("、", out) + "。" + (others ? "式の中のほかの列とテーブルは入っていません。" : "");
    }

    /** 列の対応を書くアノテーション。埋め込みのクラスで、getter とフィールドのどちらに書いたかを見るのに使う */
    private static final Set<String> MAPPING_MARKS = Set.of("Column", "Basic", "Lob", "Enumerated", "Temporal",
            "Embedded", "JoinColumn", "ManyToOne", "OneToOne", "OneToMany", "ManyToMany", "ElementCollection");

    /**
     * getter のアノテーションで列を決めるか。JPA の規則と同じく、@Id か @EmbeddedId を getter に書いたら getter、
     * フィールドに書いたらフィールドにする。親クラスのものも見る。@Id の無い埋め込みのクラスでは、列の対応を
     * getter にだけ書いていれば getter にする
     */
    private boolean propertyAccess(JavaSources.TypeLocation loc) {
        Boolean declared = declaredAccess(loc.type());
        return declared != null ? declared : defaultAccess(loc).orElse(false);
    }

    /** クラスに @Access を書いていないときの {@link #propertyAccess}。列の対応をどこにも書いていなければ空 */
    private Optional<Boolean> defaultAccess(JavaSources.TypeLocation loc) {
        boolean fieldMapping = false;
        boolean getterMapping = false;
        Set<TypeDeclaration<?>> seen = new java.util.HashSet<>();
        for (JavaSources.TypeLocation cur = loc; cur != null && seen.add(cur.type()); cur = parent(cur).orElse(null)) {
            for (FieldDeclaration fd : cur.type().getFields()) {
                if (hasId(fd.getAnnotations())) {
                    return Optional.of(false);
                }
                if (hasId(onMethod(fd))) {
                    return Optional.of(true);
                }
                fieldMapping |= fd.getAnnotations().stream()
                        .anyMatch(a -> MAPPING_MARKS.contains(a.getName().getIdentifier()));
            }
            for (MethodDeclaration m : cur.type().getMethods()) {
                if (propertyName(m) == null) {
                    continue;
                }
                if (hasId(m.getAnnotations())) {
                    return Optional.of(true);
                }
                getterMapping |= m.getAnnotations().stream()
                        .anyMatch(a -> MAPPING_MARKS.contains(a.getName().getIdentifier()));
            }
        }
        return getterMapping || fieldMapping ? Optional.of(getterMapping && !fieldMapping) : Optional.empty();
    }

    private static boolean hasId(List<AnnotationExpr> anns) {
        return annotation(anns, "Id").isPresent() || annotation(anns, "EmbeddedId").isPresent();
    }

    /** クラスに書いた @Access。PROPERTY なら true、FIELD なら false、書いていなければ null */
    private static Boolean declaredAccess(TypeDeclaration<?> t) {
        return accessOf(t.getAnnotations());
    }

    private static Boolean accessOf(List<AnnotationExpr> anns) {
        return annotation(anns, "Access").map(a -> a.toString().contains("PROPERTY") ? Boolean.TRUE
                : a.toString().contains("FIELD") ? Boolean.FALSE : null).orElse(null);
    }

    /** getter（getName() と isActive()）のプロパティの名前。getter でなければ null */
    private static String propertyName(MethodDeclaration m) {
        if (m.isStatic() || !m.getParameters().isEmpty() || m.getType().isVoidType()) {
            return null;
        }
        String n = m.getNameAsString();
        String rest = n.startsWith("get") ? n.substring(3)
                : n.startsWith("is") && m.getType().asString().equals("boolean") ? n.substring(2) : "";
        if (rest.isEmpty() || !Character.isUpperCase(rest.charAt(0))) {
            return null;
        }
        // java.beans.Introspector.decapitalize と同じく、URL のように先頭の 2 文字が大文字ならそのままにする
        if (rest.length() > 1 && Character.isUpperCase(rest.charAt(1))) {
            return rest;
        }
        return Character.toLowerCase(rest.charAt(0)) + rest.substring(1);
    }

    private Field field(List<AnnotationExpr> anns, String name, Type type, CompilationUnit unit,
                        ExprEvaluator.Ctx ctx) {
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
        if (!embedded && relation == null && annotation(anns, "ElementCollection").isEmpty()
                && parts.containsKey(qualify(typeName, unit, parts.keySet()))) {
            // @Embedded を付けなくても、@Embeddable のクラスの型のフィールドは埋め込みになる
            embedded = true;
        }
        if (embedded) {
            Field f = new Field(name, null, qualify(typeName, unit, parts.keySet()), false, true, null, null, null,
                    null, null);
            Map<String, String> overrides = overrides(anns, ctx);
            if (!overrides.isEmpty()) {
                embeddedOverrides.put(f, overrides);
            }
            return f;
        }
        Optional<AnnotationExpr> formula = annotation(anns, "Formula");
        if (formula.isPresent()) {
            Field f = new Field(name, null, null, false, false, null, null, null, null, null);
            formulas.put(f, JavaMapperReader.member(formula.get(), "value").map(e -> evaluator.eval(e, ctx)).orElse(""));
            return f;
        }
        if (relation == null && collection && annotation(anns, "ElementCollection").isPresent()) {
            // 要素のコレクションは、@CollectionTable のテーブル（書かなければ「エンティティ名_フィールド名」）に入る
            Optional<AnnotationExpr> table = annotation(anns, "CollectionTable");
            String tableName = table.flatMap(a -> JavaMapperReader.member(a, "name"))
                    .map(e -> unquote(evaluator.eval(e, ctx))).filter(s -> !s.isBlank()).orElse(null);
            String joinColumn = table.map(a -> joinColumnName(a, "joinColumns", ctx)).orElse(null);
            String target = qualify(typeName, unit, parts.keySet());
            Field f = new Field(name, null, target, true, false, null, tableName, joinColumn, null, null);
            String valueColumn = parts.containsKey(target) ? null
                    : annotation(anns, "Column").flatMap(a -> JavaMapperReader.member(a, "name"))
                            .map(e -> unquote(evaluator.eval(e, ctx))).filter(s -> !s.isBlank()).orElse(physical(name));
            elementCollections.put(f, valueColumn);
            linkOwners.put(f, table.map(a -> joinPairs(annotations(a, "joinColumns"), ctx)).orElse(List.of()));
            return f;
        }
        if (relation != null) {
            String mappedBy = annotation(anns, relation).flatMap(a -> JavaMapperReader.member(a, "mappedBy"))
                    .map(e -> evaluator.eval(e, ctx)).filter(s -> !s.isBlank()).orElse(null);
            String target = annotation(anns, relation).flatMap(a -> JavaMapperReader.member(a, "targetEntity"))
                    .map(e -> e.toString().replaceFirst("\\.class$", "")).orElse(typeName);
            Optional<AnnotationExpr> joinTableAnn = annotation(anns, "JoinTable");
            String joinTable = joinTableAnn.flatMap(a -> JavaMapperReader.member(a, "name"))
                    .map(e -> unquote(evaluator.eval(e, ctx))).filter(s -> !s.isBlank()).orElse(null);
            String joinColumn = joinTableAnn.map(a -> joinColumnName(a, "joinColumns", ctx)).orElse(null);
            String inverseJoinColumn = joinTableAnn.map(a -> joinColumnName(a, "inverseJoinColumns", ctx)).orElse(null);
            List<AnnotationExpr> joinColumns = new ArrayList<>(anns.stream()
                    .filter(a -> a.getName().getIdentifier().equals("JoinColumn")).toList());
            annotation(anns, "JoinColumns").ifPresent(a -> joinColumns.addAll(annotations(a, "value")));
            List<JoinPair> writtenKeys = joinPairs(joinColumns, ctx);
            // 名前を書いていない列があれば、参照先の列の名前が決まってから、すべての列の名前を決める（resolveKeys）
            List<JoinPair> keys = writtenKeys.stream().anyMatch(k -> k.column() == null) ? List.of() : writtenKeys;
            String joinColumnName = keys.isEmpty() ? null : keys.get(0).column();
            String column = null;
            String targetColumn = null;
            if (mappedBy == null && !relation.endsWith("ToMany")) {
                column = joinColumnName != null ? joinColumnName : physical(name) + "_id";
            } else if (mappedBy == null && relation.equals("OneToMany") && joinTableAnn.isEmpty()
                    && !joinColumns.isEmpty()) {
                // 片方向の OneToMany に @JoinColumn を書くと、関連先のテーブルの外部キーの列で結ぶ
                targetColumn = joinColumnName != null ? joinColumnName : physical(name) + "_id";
            }
            String targetClass = qualifyEntity(target, unit);
            Field f = new Field(name, column, targetClass, relation.endsWith("ToMany"), false, mappedBy, joinTable,
                    joinColumn, inverseJoinColumn, targetColumn);
            foreignKeys.put(f, keys);
            linkOwners.put(f, joinTableAnn.map(a -> joinPairs(annotations(a, "joinColumns"), ctx)).orElse(List.of()));
            linkOthers.put(f, joinTableAnn.map(a -> joinPairs(annotations(a, "inverseJoinColumns"), ctx))
                    .orElse(List.of()));
            if ((column != null || targetColumn != null) && joinColumnName == null) {
                partialKeys.put(f, writtenKeys);
                (annotation(anns, "PrimaryKeyJoinColumn").isPresent() ? primaryKeyJoins : unnamedKeys).add(f);
            }
            annotation(anns, "MapsId").ifPresent(a -> mapsIds.put(f, Optional.ofNullable(
                    text(anns, "MapsId", "value", ctx)).orElse("")));
            return f;
        }
        String column = annotation(anns, "Column").flatMap(a -> JavaMapperReader.member(a, "name"))
                .map(e -> unquote(evaluator.eval(e, ctx))).filter(s -> !s.isBlank()).orElse(physical(name));
        // @ElementCollection などの要素のコレクションは、ほかのテーブルに入る
        Field f = new Field(name, collection ? null : column, null, collection, false, null, null, null, null, null);
        // @Column(table = "user_detail") は、@SecondaryTable に書いたほかのテーブルの列
        annotation(anns, "Column").flatMap(a -> JavaMapperReader.member(a, "table"))
                .map(e -> unquote(evaluator.eval(e, ctx))).filter(s -> !s.isBlank())
                .ifPresent(secondary -> fieldTables.put(f, secondary));
        return f;
    }

    /** @JoinTable の joinColumns か inverseJoinColumns に書いた、1 つめの @JoinColumn の name。無ければ null */
    private String joinColumnName(AnnotationExpr joinTable, String member, ExprEvaluator.Ctx ctx) {
        return JavaMapperReader.member(joinTable, member).map(e -> e instanceof ArrayInitializerExpr arr
                        ? arr.getValues().stream().findFirst().orElse(null) : e)
                .filter(e -> e instanceof AnnotationExpr).map(e -> (AnnotationExpr) e)
                .flatMap(a -> JavaMapperReader.member(a, "name")).map(e -> unquote(evaluator.eval(e, ctx)))
                .filter(n -> !n.isBlank()).orElse(null);
    }

    /**
     * 多対多の関連の結合のテーブル。
     *
     * @param table        テーブルの名前
     * @param owningColumn 関連を持つ側（mappedBy を書かない側）のエンティティを指す列
     * @param otherColumn  関連先のエンティティを指す列
     * @param named        @JoinTable でテーブルの名前を書いたか
     * @param columnsNamed @JoinTable の joinColumns と inverseJoinColumns で、両方の列の名前を書いたか
     * @param owners       owningColumn を含む、関連を持つ側を指すすべての列（複合の主キーでは 2 つ以上）と、その参照先
     * @param others       otherColumn を含む、関連先を指すすべての列と、その参照先
     */
    public record JoinTable(String table, String owningColumn, String otherColumn, boolean named,
                            boolean columnsNamed, List<JoinPair> owners, List<JoinPair> others) {

        /** 名前を推定したところを「注意」に書く文。すべて書いてあれば空 */
        public String guessNote() {
            return named && columnsNamed ? "" : named ? "結合の列の名前は JPA の既定の名前から推定しています。"
                    : columnsNamed ? "テーブルの名前は JPA の既定の名前から推定しています。"
                    : "テーブルの名前と結合の列の名前は、JPA の既定の名前から推定しています。";
        }
    }

    /**
     * 多対多の関連 f の結合のテーブル。名前を書いていなければ、JPA の既定の名前で作る
     *
     * @param owning 関連 f を持つエンティティ
     * @param other  関連先のエンティティ
     */
    public JoinTable joinTable(Entity owning, Field f, Entity other) {
        // Spring Boot の既定（SpringImplicitNamingStrategy）はテーブルとフィールドの名前、JPA の既定は 2 つのテーブルの名前
        String table = f.joinTable() != null ? f.joinTable()
                : physical(owning.table() + "_" + (snakeCase ? f.name() : other.table()));
        // 関連を持つ側を指す列は、関連先にこの関連を mappedBy で書いたフィールドがあればその名前、無ければエンティティ名から作る
        String back = other.fields().entrySet().stream()
                .filter(x -> !x.getKey().equals(ID_KEY) && f.name().equals(x.getValue().mappedBy()))
                .map(Map.Entry::getKey).findFirst().orElse(owning.entityName());
        List<JoinPair> owners = linkPairs(linkOwners.get(f), physical(back), owning);
        List<JoinPair> others = linkPairs(linkOthers.get(f), physical(f.name()), other);
        return new JoinTable(table, owners.get(0).column(), others.get(0).column(), f.joinTable() != null,
                f.joinColumn() != null && f.inverseJoinColumn() != null, owners, others);
    }

    /** 結合のテーブルの列の組。列の名前を書いていなければ「名前_主キーの列」にする */
    private List<JoinPair> linkPairs(List<JoinPair> written, String name, Entity referenced) {
        return named(written, name, referenced);
    }

    /**
     * @ElementCollection のフィールドの値を入れるテーブル。otherColumn は値の列（@Embeddable の型なら null）。
     * @ElementCollection でなければ空
     */
    public Optional<JoinTable> elementCollectionTable(Entity owning, Field f) {
        if (!elementCollections.containsKey(f)) {
            return Optional.empty();
        }
        // JPA と Spring Boot の既定は、テーブルが「エンティティ名_フィールド名」、持ち主を指す列が「エンティティ名_主キーの列」
        String table = f.joinTable() != null ? f.joinTable() : physical(owning.entityName() + "_" + f.name());
        List<JoinPair> owners = linkPairs(linkOwners.get(f), physical(owning.entityName()), owning);
        return Optional.of(new JoinTable(table, owners.get(0).column(), elementCollections.get(f), f.joinTable() != null,
                f.joinColumn() != null, owners, List.of()));
    }

    /**
     * @ElementCollection の値のテーブルを、エンティティと同じに JPQL で結合するためのもの。値の列（@Embeddable なら
     * その列）をフィールドにし、基本の型の値の列は、値そのものを表す主キーにする。@ElementCollection でなければ null
     */
    public Entity elementEntity(Entity owning, Field f) {
        JoinTable t = elementCollectionTable(owning, f).orElse(null);
        if (t == null) {
            return null;
        }
        return elementEntities.computeIfAbsent(owning.className() + "#" + f.name(), k -> {
            Map<String, Field> fields = new LinkedHashMap<>();
            if (t.otherColumn() != null) {
                fields.put(ID_KEY, new Field(f.name(), t.otherColumn(), null, false, false, null, null, null, null, null));
            } else {
                fields.putAll(embeddedFields(new Field(f.name(), null, f.target(), false, true, null, null, null, null,
                        null)));
            }
            return new Entity(k, f.name(), t.table(), true, fields, owning.file(), false, List.of());
        });
    }

    /** @ElementCollection の値のテーブルを結合するための関連。値のテーブルの持ち主を指す列で結ぶ */
    public Field elementRelation(Entity owning, Field f) {
        return elementRelations.computeIfAbsent(owning.className() + "#" + f.name(), k -> {
            JoinTable t = elementCollectionTable(owning, f).orElse(null);
            Field relation = new Field(f.name(), null, f.target(), true, false, null, null, null, null,
                    t == null ? null : t.owningColumn());
            foreignKeys.put(relation, t == null ? List.of() : t.owners());
            if (fieldRestrictions.containsKey(f)) {
                fieldRestrictions.put(relation, fieldRestrictions.get(f));
            }
            if (linkSoftDeletes.containsKey(f)) {
                linkSoftDeletes.put(relation, linkSoftDeletes.get(f));
            }
            return relation;
        });
    }

    /** 主キーの列。複合の主キーでは 1 つめの列。主キーが分からないときは id にする */
    public String idColumn(Entity e) {
        return e == null ? "id" : idColumns(e).get(0);
    }

    /** 主キーの列のすべて。@EmbeddedId では埋め込みのクラスの列を、@IdClass では @Id を付けたフィールドの列を並べる */
    public List<String> idColumns(Entity e) {
        Field id = e.idField();
        if (id != null && e.relational() && compositeIds.containsKey(id.target())) {
            return compositeIds.get(id.target());
        }
        if (id != null && id.embedded()) {
            List<String> out = columns(embeddedFields(id));
            if (!out.isEmpty()) {
                return out;
            }
        }
        List<String> several = new ArrayList<>();
        for (Map.Entry<String, Field> f : e.fields().entrySet()) {
            if (!f.getKey().equals(ID_KEY) && idFields.contains(f.getValue()) && f.getValue().column() != null
                    && !several.contains(f.getValue().column())) {
                several.add(f.getValue().column());
            }
        }
        if (several.size() > 1) {
            return several;
        }
        return List.of(id != null && id.column() != null ? id.column() : "id");
    }

    /**
     * save の INSERT か UPDATE で書かない列。@Column か @JoinColumn に insertable = false か updatable = false を書いた
     * フィールドだけが使う列
     */
    public Set<String> readOnlyColumns(Entity e, boolean insert) {
        Set<Field> marks = insert ? notInserted : notUpdated;
        Set<String> out = new java.util.HashSet<>();
        Set<String> written = new java.util.HashSet<>();
        readOnly(e.fields(), marks, out, written);
        out.removeAll(written);
        return out;
    }

    /** 書かない列を out に、書く列を written に入れる。埋め込みのクラスは、その中のフィールドで決める */
    private void readOnly(Map<String, Field> fields, Set<Field> marks, Set<String> out, Set<String> written) {
        for (Field f : fields.values()) {
            if (f.embedded()) {
                readOnly(embeddedFields(f), marks, out, written);
            } else {
                (marks.contains(f) ? out : written).addAll(columns(Map.of(f.name(), f)));
            }
        }
    }

    /**
     * エンティティの主なテーブルの行の列（埋め込みのクラスの列と、ManyToOne などの外部キーの列を含む）。継承の JOINED
     * の親のテーブルと @SecondaryTable のテーブルの列は {@link #otherTables} で返す
     */
    public List<String> columns(Entity e) {
        Map<String, Field> fields = new LinkedHashMap<>(e.fields());
        fields.remove(ID_KEY);
        fields.values().removeIf(f -> fieldTables.containsKey(f));
        return columns(fields);
    }

    /**
     * 継承の JOINED の親のテーブルと @SecondaryTable のテーブルの列。テーブルごとに、主キーの列を除いて返す。
     * 親に主キーのほかの列が無ければ、列は空になる
     */
    public Map<String, List<String>> otherTables(Entity e) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<String, Field> f : e.fields().entrySet()) {
            String table = f.getKey().equals(ID_KEY) ? null : fieldTables.get(f.getValue());
            if (table != null) {
                List<String> cols = out.computeIfAbsent(table, k -> new ArrayList<>());
                for (String c : columns(Map.of(f.getKey(), f.getValue()))) {
                    if (!cols.contains(c)) {
                        cols.add(c);
                    }
                }
            }
        }
        for (String table : joinedParents.getOrDefault(e.className(), Set.of())) {
            if (!table.equals(e.table())) {
                out.computeIfAbsent(table, k -> new ArrayList<>());
            }
        }
        return out;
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
            } else if (f.column() != null) {
                List<JoinPair> keys = foreignKeys.getOrDefault(f, List.of());
                for (String c : keys.isEmpty() ? List.of(f.column()) : keys.stream().map(JoinPair::column).toList()) {
                    if (!out.contains(c)) {
                        out.add(c);
                    }
                }
            }
        }
        return out;
    }

    /** @Table でテーブルの名前を書いていないエンティティで、テーブルの名前を作ったことを知らせる注意。書いていれば null */
    public String tableNote(Entity e) {
        return e.tableNamed() ? null : "エンティティ " + e.entityName() + " は @Table でテーブルの名前を書いていないので、"
                + (e.relational() ? "Spring Data JDBC と R2DBC の既定の命名規則で、userName を user_name のようにして"
                : namingLabel()) + "テーブルの名前を " + e.table() + " としました。";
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
        if (allRead) {
            resolveKeys(out, null);
        }
        override(out, embeddedOverrides.getOrDefault(f, Map.of()));
        return out;
    }

    /** 関連先のエンティティの名前をパッケージ付きにする。まだエンティティを読み終えていないので、ファイルの場所で決める */
    private String qualifyEntity(String simple, CompilationUnit unit) {
        String name = stripGenerics(simple);
        String outer = Imports.outerType(name);
        if (outer != null) {
            // Outer.Inner は、Outer をパッケージ付きにする
            return qualifyEntity(outer, unit) + name.substring(outer.length());
        }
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
