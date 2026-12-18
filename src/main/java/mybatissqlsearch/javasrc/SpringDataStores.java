package mybatissqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Spring Data のリポジトリがどのストアを使うか（JPA、JDBC、R2DBC か、SQL を使わない MongoDB などか）を決める。
 * リポジトリとエンティティのファイルの import、継承したインターフェースの名前、ビルドのファイル（pom.xml と
 * build.gradle）の依存の順に見る。ストアを足すときは、ここの一覧に足す
 */
public final class SpringDataStores {

    /** リポジトリが使うストア */
    public enum Store {
        JPA("Spring Data JPA"),
        JDBC("Spring Data JDBC"),
        R2DBC("Spring Data R2DBC"),
        /** SQL を使わないストア（MongoDB、Cassandra、Redis など）。文を作らない */
        OTHER("");

        private final String label;

        Store(String label) {
            this.label = label;
        }

        /** 文の注意に書く名前 */
        public String label() {
            return label;
        }

        /** エンティティを Spring Data Relational の規則（Spring Data JDBC と R2DBC）で読むか */
        public boolean relational() {
            return this == JDBC || this == R2DBC;
        }
    }

    /** SQL を使わないストアのパッケージ（org.springframework.data. の後ろ） */
    private static final List<String> OTHER_PACKAGES = List.of("mongodb", "cassandra", "neo4j", "redis", "couchbase",
            "elasticsearch", "ldap", "keyvalue", "map", "solr", "gemfire", "geode", "aerospike", "arangodb",
            "hazelcast", "jcr");
    /** SQL を使わないストアのリポジトリのインターフェース */
    private static final Set<String> OTHER_INTERFACES = Set.of("MongoRepository", "ReactiveMongoRepository",
            "CassandraRepository", "ReactiveCassandraRepository", "Neo4jRepository", "ReactiveNeo4jRepository",
            "ElasticsearchRepository", "ReactiveElasticsearchRepository", "CouchbaseRepository",
            "ReactiveCouchbaseRepository", "KeyValueRepository", "MapRepository", "LdapRepository",
            "SolrCrudRepository", "AerospikeRepository", "ArangoRepository", "HazelcastRepository");
    private static final Set<String> JPA_INTERFACES = Set.of("JpaRepository", "JpaRepositoryImplementation",
            "JpaSpecificationExecutor", "RevisionRepository", "EnversRevisionRepository");
    private static final Set<String> R2DBC_INTERFACES = Set.of("R2dbcRepository");
    /** ストアを決めないリアクティブなリポジトリのインターフェース。R2DBC か、MongoDB などのリアクティブなストアで使う */
    private static final Set<String> REACTIVE_INTERFACES = Set.of("ReactiveCrudRepository", "ReactiveSortingRepository",
            "ReactiveQueryByExampleExecutor", "ReactiveQuerydslPredicateExecutor");

    /** ビルドのファイルの依存から、ストアを決める語 */
    private static final Map<Store, Pattern> BUILD_WORDS = Map.of(
            Store.JPA, Pattern.compile("data-jpa|hibernate-core|hibernate-entitymanager|jakarta\\.persistence"
                    + "|javax\\.persistence|eclipselink"),
            Store.JDBC, Pattern.compile("data-jdbc"),
            Store.R2DBC, Pattern.compile("data-r2dbc"),
            Store.OTHER, Pattern.compile("data-(?:mongodb|cassandra|neo4j|redis|couchbase|elasticsearch|ldap|keyvalue"
                    + "|solr|geode|gemfire|aerospike)|spring-data-map"));
    private static final List<String> BUILD_FILES = List.of("pom.xml", "build.gradle", "build.gradle.kts");

    private final Path root;
    /** フォルダから、そのフォルダと上のフォルダのビルドのファイルに書いたストア */
    private final Map<Path, Set<Store>> buildStores = new HashMap<>();

    /**
     * @param root 読み込んだフォルダ。ビルドのファイルは、ここより上を見ない
     */
    public SpringDataStores(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /**
     * リポジトリが使うストア。
     *
     * @param repoFile     リポジトリのファイル
     * @param repoUnit     リポジトリのファイルの構文木
     * @param interfaces   リポジトリが継承したインターフェースの単純名（共通のリポジトリの先も含める）
     * @param domainUnit   エンティティのクラスのファイルの構文木。ソースに無ければ null
     * @param jpaEntity    エンティティのクラスが JPA のエンティティ（@Entity）か
     */
    public Store store(Path repoFile, CompilationUnit repoUnit, Set<String> interfaces, CompilationUnit domainUnit,
                       boolean jpaEntity) {
        Store byImports = byImports(repoUnit);
        // いくつものモジュールに同じ名前のクラスがあると、ほかのストアのクラスが JPA のエンティティに見えることがある
        if (byImports == Store.OTHER) {
            return Store.OTHER;
        }
        if (jpaEntity) {
            return Store.JPA;
        }
        if (byImports == null && domainUnit != null) {
            byImports = byImports(domainUnit);
        }
        if (byImports != null) {
            return byImports;
        }
        if (interfaces.stream().anyMatch(OTHER_INTERFACES::contains)) {
            return Store.OTHER;
        }
        if (interfaces.stream().anyMatch(R2DBC_INTERFACES::contains)) {
            return Store.R2DBC;
        }
        if (interfaces.stream().anyMatch(JPA_INTERFACES::contains)) {
            return Store.JPA;
        }
        boolean reactive = interfaces.stream().anyMatch(REACTIVE_INTERFACES::contains);
        Set<Store> build = buildStores(repoFile.toAbsolutePath().normalize().getParent());
        if (build.isEmpty()) {
            return reactive ? Store.OTHER : Store.JPA;
        }
        if (reactive) {
            return build.contains(Store.R2DBC) ? Store.R2DBC : Store.OTHER;
        }
        if (build.contains(Store.JDBC) && (!build.contains(Store.JPA) || domainUnit != null)) {
            // JPA と一緒に使うときは、@Entity の無いクラスのリポジトリを JDBC にする
            return Store.JDBC;
        }
        if (build.contains(Store.JPA)) {
            return Store.JPA;
        }
        if (build.contains(Store.R2DBC)) {
            return Store.R2DBC;
        }
        return build.contains(Store.OTHER) ? Store.OTHER : Store.JPA;
    }

    /** import した Spring Data のパッケージで決まるストア。決まらなければ null */
    private static Store byImports(CompilationUnit unit) {
        Store found = null;
        Imports imports = Imports.of(unit);
        for (String name : java.util.stream.Stream.concat(imports.singles().stream(), imports.stars().stream())
                .toList()) {
            if (!name.startsWith("org.springframework.data.")) {
                if (name.startsWith("jakarta.persistence") || name.startsWith("javax.persistence")) {
                    found = found == null ? Store.JPA : found;
                }
                continue;
            }
            String rest = name.substring("org.springframework.data.".length());
            String first = rest.contains(".") ? rest.substring(0, rest.indexOf('.')) : rest;
            if (OTHER_PACKAGES.contains(first)) {
                return Store.OTHER;
            }
            if (first.equals("r2dbc")) {
                found = Store.R2DBC;
            } else if ((first.equals("jdbc") || first.equals("relational")) && found != Store.R2DBC) {
                found = Store.JDBC;
            } else if (first.equals("jpa") && found == null) {
                found = Store.JPA;
            }
        }
        return found;
    }

    /** フォルダと、読み込んだフォルダまでの上のフォルダのビルドのファイルに書いたストア */
    private Set<Store> buildStores(Path dir) {
        if (dir == null || !dir.startsWith(root)) {
            return EnumSet.noneOf(Store.class);
        }
        Set<Store> known = buildStores.get(dir);
        if (known != null) {
            return known;
        }
        Set<Store> out = EnumSet.noneOf(Store.class);
        for (String name : BUILD_FILES) {
            Path f = dir.resolve(name);
            if (!Files.isRegularFile(f)) {
                continue;
            }
            String text;
            try {
                text = Files.readString(f, java.nio.charset.StandardCharsets.ISO_8859_1);
            } catch (IOException e) {
                continue;
            }
            for (Map.Entry<Store, Pattern> w : BUILD_WORDS.entrySet()) {
                if (w.getValue().matcher(text).find()) {
                    out.add(w.getKey());
                }
            }
        }
        if (!dir.equals(root)) {
            out.addAll(buildStores(dir.getParent()));
        }
        buildStores.put(dir, out);
        return out;
    }
}
