package mybatissqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import mybatissqlsearch.core.ResolvedStatement;
import mybatissqlsearch.core.SqlResolver;
import mybatissqlsearch.core.SqlText;
import mybatissqlsearch.model.SqlStatement;

/**
 * JPA のクエリを読む。JPQL はエンティティとフィールドの名前で書くので、{@link Jpql} でテーブルと列の SQL に置き換える。
 *
 * <ul>
 *   <li>Spring Data JPA のリポジトリのメソッドの @Query（JPQL と、nativeQuery = true の SQL）。countQuery も解析に含める</li>
 *   <li>メソッドの名前から Spring Data JPA が作るクエリ（findByEmailAndStatus など）</li>
 *   <li>エンティティの @NamedQuery と @NamedNativeQuery。リポジトリに「エンティティ名.」に続く名前のメソッドがあれば、
 *       Spring Data JPA と同じく、そのメソッドの文にする</li>
 * </ul>
 *
 * <p>文の namespace はリポジトリのインターフェースの完全な名前、id はメソッドの名前にする。mapper の文と同じく、
 * リポジトリのメソッドを呼ぶコードを呼び出し元として探せる。
 */
public final class JpaQueryReader {

    /** Spring Data JPA が JPQL に置き換える前の SpEL の、エンティティの名前 */
    private static final java.util.regex.Pattern ENTITY_NAME = java.util.regex.Pattern.compile(
            "#\\{\\s*#entityName\\s*\\}");

    private final JavaSources sources;
    private final JpaEntities entities;
    private final Consumer<String> warn;
    private final ExprEvaluator evaluator;
    private int repositoryFiles;

    public JpaQueryReader(JavaSources sources, JpaEntities entities, Consumer<String> warn) {
        this.sources = sources;
        this.entities = entities;
        this.warn = warn;
        this.evaluator = new ExprEvaluator(sources);
    }

    /** 文を読めたリポジトリとエンティティのファイルの数 */
    public int fileCount() {
        return repositoryFiles;
    }

    /** 名前付きクエリ（エンティティに書いた @NamedQuery） */
    private record Named(String name, String query, boolean nativeQuery, Path file, int start, int end, String raw,
                         JpaEntities.Entity entity) {
    }

    public List<ResolvedStatement> read(List<Path> javaFiles) {
        Map<String, Named> named = new HashMap<>();
        List<Named> namedOrder = new ArrayList<>();
        List<JavaSources.TypeLocation> repositories = new ArrayList<>();
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            boolean namedQuery = text.contains("@Named") && text.contains("persistence");
            boolean repository = text.contains("springframework.data") && text.contains("interface");
            if (!namedQuery && !repository) {
                continue;
            }
            Optional<CompilationUnit> unit;
            try {
                unit = sources.parse(file);
            } catch (RuntimeException | StackOverflowError e) {
                warn.accept(sources.relative(file) + ": Java のソースを解析できません: " + e);
                continue;
            }
            if (unit.isEmpty()) {
                continue;
            }
            String[] lines = text.split("\\r\\n|\\n|\\r", -1);
            for (TypeDeclaration<?> type : unit.get().findAll(TypeDeclaration.class)) {
                if (namedQuery) {
                    readNamed(file, lines, unit.get(), type, named, namedOrder);
                }
                if (repository && type instanceof ClassOrInterfaceDeclaration c && c.isInterface()
                        && isRepository(c, unit.get())) {
                    repositories.add(new JavaSources.TypeLocation(file, unit.get(), type));
                }
            }
        }
        List<ResolvedStatement> out = new ArrayList<>();
        java.util.Set<Path> files = new java.util.HashSet<>();
        java.util.Set<Named> used = new java.util.HashSet<>();
        for (JavaSources.TypeLocation repo : repositories) {
            int before = out.size();
            readRepository(repo, named, used, out);
            if (out.size() > before) {
                files.add(repo.file());
            }
        }
        for (Named n : namedOrder) {
            if (used.contains(n)) {
                continue;
            }
            String prefix = n.entity().entityName() + ".";
            String id = n.name().startsWith(prefix) ? n.name().substring(prefix.length()) : n.name();
            List<String> notes = new ArrayList<>();
            notes.add("エンティティに書いた名前付きクエリ " + n.name() + " です。この名前のメソッドを持つリポジトリが見つからないので、"
                    + "namespace はエンティティのクラスにしました。EntityManager の createNamedQuery による呼び出しは、"
                    + "呼び出し元に出ません。");
            out.add(statement(n.file(), n.entity().className(), id, n.query(), n.nativeQuery(), null, n.entity(),
                    n.start(), n.end(), n.raw(), notes));
            files.add(n.file());
        }
        repositoryFiles = files.size();
        return out;
    }

    /**
     * Spring Data のリポジトリか。Repository、CrudRepository、JpaRepository などを継承したインターフェースと、
     * それを継承したインターフェース（共通のリポジトリ）を継承したインターフェース
     */
    private boolean isRepository(ClassOrInterfaceDeclaration c, CompilationUnit unit) {
        for (ClassOrInterfaceType t : c.getExtendedTypes()) {
            String name = t.getNameAsString();
            if (name.endsWith("Repository") || name.endsWith("RepositoryImplementation")
                    || Imports.of(unit).single(name) != null
                    && Imports.of(unit).single(name).startsWith("org.springframework.data.")) {
                return true;
            }
        }
        for (AnnotationExpr a : c.getAnnotations()) {
            if (a.getName().getIdentifier().equals("RepositoryDefinition")) {
                return true;
            }
        }
        return false;
    }

    /** リポジトリが扱うエンティティ。継承したインターフェースの最初の型引数（JpaRepository&lt;User, Long&gt; の User） */
    private JpaEntities.Entity repositoryEntity(ClassOrInterfaceDeclaration c, CompilationUnit unit) {
        for (ClassOrInterfaceType t : c.getExtendedTypes()) {
            if (t.getTypeArguments().isPresent() && !t.getTypeArguments().get().isEmpty()) {
                JpaEntities.Entity e = entities.resolve(t.getTypeArguments().get().get(0).asString(), unit);
                if (e != null) {
                    return e;
                }
            }
        }
        for (AnnotationExpr a : c.getAnnotations()) {
            if (a.getName().getIdentifier().equals("RepositoryDefinition")) {
                Optional<Expression> domain = JavaMapperReader.member(a, "domainClass");
                if (domain.isPresent()) {
                    return entities.resolve(domain.get().toString().replaceFirst("\\.class$", ""), unit);
                }
            }
        }
        return null;
    }

    private void readRepository(JavaSources.TypeLocation repo, Map<String, Named> named, java.util.Set<Named> used,
                                List<ResolvedStatement> out) {
        ClassOrInterfaceDeclaration c = (ClassOrInterfaceDeclaration) repo.type();
        CompilationUnit unit = repo.unit();
        JpaEntities.Entity entity = repositoryEntity(c, unit);
        String namespace = JavaMapperReader.namespace(unit, c);
        String[] lines = sources.text(repo.file()).split("\\r\\n|\\n|\\r", -1);
        for (MethodDeclaration m : c.getMethods()) {
            if (m.isDefault() || m.isStatic() || m.getBody().isPresent()) {
                continue;
            }
            try {
                ResolvedStatement s = readMethod(repo.file(), lines, unit, namespace, entity, m, named, used);
                if (s != null) {
                    out.add(s);
                }
            } catch (RuntimeException | StackOverflowError e) {
                warn.accept(sources.relative(repo.file()) + ":" + JavaMapperReader.line(m, true) + ": "
                        + m.getNameAsString() + " のクエリを読み取れません: " + e);
            }
        }
    }

    private ResolvedStatement readMethod(Path file, String[] lines, CompilationUnit unit, String namespace,
                                         JpaEntities.Entity entity, MethodDeclaration m, Map<String, Named> named,
                                         java.util.Set<Named> used) {
        int start = JavaMapperReader.line(m, true);
        int end = JavaMapperReader.line(m, false);
        String raw = JavaMapperReader.extract(lines, start, end);
        String id = m.getNameAsString();
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, m.findAncestor(TypeDeclaration.class).orElse(null), null);
        Optional<AnnotationExpr> query = m.getAnnotations().stream()
                .filter(a -> a.getName().getIdentifier().equals("Query")).findFirst();
        String queryName = query.flatMap(a -> JavaMapperReader.member(a, "name")).map(e -> evaluator.eval(e, ctx))
                .orElse("");
        String value = query.flatMap(a -> JavaMapperReader.member(a, "value")).map(e -> evaluator.eval(e, ctx))
                .orElse("").trim();
        if (query.isPresent() && !value.isEmpty()) {
            boolean nativeQuery = query.flatMap(a -> JavaMapperReader.member(a, "nativeQuery"))
                    .map(e -> e instanceof BooleanLiteralExpr b && b.getValue()).orElse(false);
            List<String> notes = new ArrayList<>();
            notes.add(nativeQuery ? "Spring Data JPA の @Query（nativeQuery = true）の SQL です。"
                    : "Spring Data JPA の @Query の JPQL を、テーブルと列の名前の SQL に置き換えて解析しています。");
            String count = query.flatMap(a -> JavaMapperReader.member(a, "countQuery"))
                    .map(e -> evaluator.eval(e, ctx)).orElse("").trim();
            return statement(file, namespace, id, value, nativeQuery, count.isEmpty() ? null : count, entity, start,
                    end, raw, notes);
        }
        // @Query(name = ...) か、「エンティティ名.メソッド名」の名前付きクエリ
        String name = !queryName.isEmpty() ? queryName : entity == null ? null : entity.entityName() + "." + id;
        Named n = name == null ? null : named.get(name);
        if (n != null) {
            used.add(n);
            List<String> notes = new ArrayList<>();
            notes.add("エンティティ " + n.entity().entityName() + " に書いた名前付きクエリ " + n.name() + " を実行するメソッドです（"
                    + sources.relative(n.file()) + ":" + n.start() + "）。");
            return statement(file, namespace, id, n.query(), n.nativeQuery(), null, entity, start, end,
                    raw + "\n\n// ---- " + sources.relative(n.file()) + ":" + n.start() + " ----\n" + n.raw(), notes);
        }
        if (query.isPresent() || entity == null) {
            return null;
        }
        String jpql = DerivedQuery.toJpql(id, entity, entities);
        if (jpql == null) {
            return null;
        }
        List<String> notes = new ArrayList<>();
        notes.add("メソッドの名前から Spring Data JPA が作るクエリを、JPQL（" + jpql + "）にしてから SQL に置き換えました。"
                + "Spring Data JPA が実際に作る SQL とは、書き方が違うことがあります。");
        if (id.startsWith("delete") || id.startsWith("remove")) {
            notes.add("Spring Data JPA は、条件に合うエンティティを読んでから 1 件ずつ削除します。");
        }
        return statement(file, namespace, id, jpql, false, null, entity, start, end, raw, notes);
    }

    /** エンティティの @NamedQuery、@NamedNativeQuery と、それを並べた @NamedQueries などを読む */
    private void readNamed(Path file, String[] lines, CompilationUnit unit, TypeDeclaration<?> type,
                           Map<String, Named> named, List<Named> order) {
        JpaEntities.Entity entity = entities.byClass(JavaMapperReader.namespace(unit, type).replace('$', '.'));
        if (entity == null) {
            return;
        }
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, type, null);
        List<AnnotationExpr> list = new ArrayList<>();
        for (AnnotationExpr a : type.getAnnotations()) {
            String n = a.getName().getIdentifier();
            if (n.equals("NamedQuery") || n.equals("NamedNativeQuery")) {
                list.add(a);
            } else if (n.equals("NamedQueries") || n.equals("NamedNativeQueries")) {
                JavaMapperReader.member(a, "value").ifPresent(v -> {
                    if (v instanceof ArrayInitializerExpr arr) {
                        arr.getValues().forEach(e -> {
                            if (e instanceof AnnotationExpr inner) {
                                list.add(inner);
                            }
                        });
                    } else if (v instanceof AnnotationExpr inner) {
                        list.add(inner);
                    }
                });
            }
        }
        for (AnnotationExpr a : list) {
            String name = JavaMapperReader.member(a, "name").map(e -> evaluator.eval(e, ctx)).orElse("");
            String query = JavaMapperReader.member(a, "query").map(e -> evaluator.eval(e, ctx)).orElse("").trim();
            if (name.isEmpty() || query.isEmpty()) {
                continue;
            }
            int start = a.getBegin().map(p -> p.line).orElse(1);
            int end = a.getEnd().map(p -> p.line).orElse(start);
            Named n = new Named(name, query, a.getName().getIdentifier().equals("NamedNativeQuery"), file, start, end,
                    JavaMapperReader.extract(lines, start, end), entity);
            if (named.putIfAbsent(name, n) == null) {
                order.add(n);
            } else {
                warn.accept(sources.relative(file) + ":" + start + ": 名前付きクエリの名前が重複しています: " + name);
            }
        }
    }

    private ResolvedStatement statement(Path file, String namespace, String id, String query, boolean nativeQuery,
                                        String countQuery, JpaEntities.Entity entity, int start, int end, String raw,
                                        List<String> notes) {
        String sql = toSql(query, nativeQuery, entity, notes);
        List<String> variants = new ArrayList<>(List.of(sql));
        if (countQuery != null) {
            String count = toSql(countQuery, nativeQuery, entity, notes);
            variants.add(count);
            notes.add("ページ分けの件数を数える countQuery（" + count + "）のテーブルと列も、解析に含めています。");
        }
        String type = statementType(sql);
        return new ResolvedStatement(file, sources.relative(file), namespace, id, type, "", SqlStatement.Source.JPA,
                start, end, new SqlResolver.Resolved(sql, sql, variants), raw, notes);
    }

    private String toSql(String query, boolean nativeQuery, JpaEntities.Entity entity, List<String> notes) {
        String text = query;
        if (entity != null) {
            text = ENTITY_NAME.matcher(text).replaceAll(java.util.regex.Matcher.quoteReplacement(
                    nativeQuery ? entity.table() : entity.entityName()));
        }
        if (nativeQuery) {
            return SqlText.format(text.replaceAll("[:?]#\\{(?:[^{}]|\\{[^{}]*\\})*\\}", "?"));
        }
        Jpql.Result r = Jpql.toSql(entities, text);
        for (String note : r.notes()) {
            if (!notes.contains(note)) {
                notes.add(note);
            }
        }
        return SqlText.format(r.sql());
    }

    /** SQL の最初の語から、SELECT / INSERT / UPDATE / DELETE を決める */
    private static String statementType(String sql) {
        String first = sql.trim().replaceFirst("^\\(+", "").split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
        return switch (first) {
            case "INSERT", "MERGE", "REPLACE" -> "INSERT";
            case "UPDATE" -> "UPDATE";
            case "DELETE", "TRUNCATE" -> "DELETE";
            default -> "SELECT";
        };
    }
}
