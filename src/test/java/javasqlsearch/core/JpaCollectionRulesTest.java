package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 名前を書いていない外部キー、コレクションに書いた @SoftDelete と @SQLRestriction、複合の @PrimaryKeyJoinColumns、
 * abstract の親の TABLE_PER_CLASS、すぐに読むコレクション、UPDATE と DELETE で関連をたどる式。どれも Hibernate 6.6 の
 * 実行する SQL と比べた
 */
class JpaCollectionRulesTest {

    @TempDir
    Path dir;

    private void write(String name, String text) throws Exception {
        Path p = dir.resolve("d/" + name + ".java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, "package d; import jakarta.persistence.*; import java.util.*;"
                + " import org.hibernate.annotations.*; import org.springframework.data.jpa.repository.*;\n" + text,
                StandardCharsets.UTF_8);
    }

    private LoadResult load() throws Exception {
        Files.createDirectories(dir.resolve("src/main/resources"));
        Files.writeString(dir.resolve("src/main/resources/application.properties"), "spring.datasource.url=jdbc:h2:mem:x\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        for (SqlStatement s : r.statements()) {
            assertTrue(s.analysis().parsed() && s.analysis().error().isEmpty(), s.plainSql() + ": " + s.analysis().error());
        }
        return r;
    }

    private static SqlStatement statement(LoadResult r, String id) {
        return r.statements().stream().filter(s -> s.fullId().endsWith("." + id)).findFirst().orElseThrow();
    }

    private static void contains(LoadResult r, String id, String... parts) {
        String sql = statement(r, id).plainSql().replaceAll("\\s+", " ");
        for (String part : parts) {
            assertTrue(sql.contains(part), part + " / " + sql);
        }
    }

    @Test
    void foreignKeysWithoutNames() throws Exception {
        write("Dept", "@Entity @Table(name = \"depts\") public class Dept { @Id @Column(name = \"dept_code\") Long id; String uq; String dnm; }");
        write("ShopId", "@Embeddable public class ShopId { Long co; Long no; }");
        write("Shop", "@Entity @Table(name = \"shops\") @Inheritance(strategy = InheritanceType.JOINED)"
                + " public class Shop { @EmbeddedId ShopId id; String snm; }");
        write("Sub", "@Entity @Table(name = \"subs\") @PrimaryKeyJoinColumns({@PrimaryKeyJoinColumn(name = \"sub_co\","
                + " referencedColumnName = \"co\"), @PrimaryKeyJoinColumn(name = \"sub_no\", referencedColumnName = \"no\")})"
                + " public class Sub extends Shop { String extra; }");
        write("Emp", """
                @Entity @Table(name = "emps") public class Emp { @Id Long id; String enm;
                    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(referencedColumnName = "uq") Dept byUq;
                    @ManyToOne(fetch = FetchType.LAZY) @JoinColumns({@JoinColumn(name = "s_co", referencedColumnName = "co"),
                        @JoinColumn(referencedColumnName = "no")}) Shop shop; }
                """);
        write("Team", "@Entity @Table(name = \"teams\") public class Team { @Id @Column(name = \"team_code\") Long id;"
                + " @OneToMany @JoinColumn List<Mem> members; }");
        write("Mem", "@Entity @Table(name = \"mems\") public class Mem { @Id Long id; String mnm; }");
        write("EmpR", """
                public interface EmpR extends JpaRepository<Emp, Long> {
                    @Query("select e from Emp e join e.byUq d join e.shop s where d.dnm = 'x'") List<Emp> joined();
                    @Query("select t from Team t where t.members is empty") List<Team> empty();
                    @Query("select s from Sub s where s.snm = 'y'") List<Sub> child();
                    @Modifying @Query("update Emp e set e.enm = 'x' where e.byUq.dnm = 'y'") int byDept(); }
                """);
        write("TeamR", "public interface TeamR extends JpaRepository<Team, Long> { }");
        write("SubR", "public interface SubR extends JpaRepository<Sub, ShopId> { }");
        write("S", "class S { EmpR e; TeamR t; SubR s; void f() { e.save(null); t.deleteById(1L); s.deleteById(null); } }");
        LoadResult r = load();
        contains(r, "EmpR.joined", "d.uq = e.by_uq_uq", "s.co = e.s_co AND s.no = e.shop_no");
        contains(r, "EmpR.save", "by_uq_uq, s_co, shop_no");
        contains(r, "EmpR.empty", "ct1.members_team_code = t.team_code");
        contains(r, "EmpR.child", "s_shops.co = s.sub_co AND s_shops.no = s.sub_no");
        // UPDATE には結合を書けないので、関連先の値は副問い合わせで読む
        contains(r, "EmpR.byDept", "(SELECT s1.dnm FROM depts s1 WHERE s1.uq = e.by_uq_uq) = 'y'");
        contains(r, "TeamR.deleteById", "UPDATE mems SET members_team_code = NULL WHERE members_team_code = ?");
        contains(r, "SubR.deleteById", "DELETE FROM subs WHERE sub_co = ? AND sub_no = ?",
                "DELETE FROM shops WHERE co = ? AND no = ?");
    }

    @Test
    void conditionsOfCollections() throws Exception {
        write("Role", "@Entity @Table(name = \"roles\") @SQLRestriction(\"r_off = 0\") public class Role { @Id Long id;"
                + " String rnm; @Column(name = \"r_off\") int off; }");
        write("Acct", """
                @Entity @Table(name = "accts") public class Acct { @Id Long id; String anm;
                    @ManyToMany @JoinTable(name = "acct_roles") @SoftDelete List<Role> roles;
                    @ElementCollection @CollectionTable(name = "acct_tags") @SoftDelete(columnName = "gone") List<String> tags;
                    @ManyToMany @JoinTable(name = "acct_more") @SQLRestriction("rnm <> 'z'") List<Role> more;
                    @ManyToOne(fetch = FetchType.LAZY) Role main; }
                """);
        write("Dto", "public class Dto { public Dto(Role a, String b) { } }");
        write("AcctR", """
                public interface AcctR extends JpaRepository<Acct, Long> {
                    @Query("select a from Acct a where a.roles is empty") List<Acct> noRoles();
                    @Query("select a from Acct a where a.more is not empty") List<Acct> hasMore();
                    @Query("select a from Acct a join a.tags t where t = 'x'") List<Acct> tagged();
                    @Query("select new d.Dto(a.main, a.anm) from Acct a") List<Dto> dto();
                    @Query("select a from Acct a where a.main.id = 1") List<Acct> jpqlId();
                    List<Acct> findByMainId(Long a); }
                """);
        write("S", "class S { AcctR r; void f() { r.save(null); r.deleteById(1L); r.deleteAllInBatch(); } }");
        LoadResult r = load();
        contains(r, "noRoles", "FROM acct_roles ct1 JOIN roles cj1 ON cj1.id = ct1.roles_id WHERE ct1.acct_id = a.id"
                + " AND (cj1.r_off = 0) AND ct1.deleted = false");
        contains(r, "hasMore", "(cj1.r_off = 0) AND (cj1.rnm <> 'z')");
        contains(r, "tagged", "t.gone = false");
        contains(r, "save", "INSERT INTO acct_roles (acct_id, roles_id, deleted)", "INSERT INTO acct_tags (acct_id, tags, gone)",
                "UPDATE acct_tags SET gone = true WHERE acct_id = ? AND gone = false");
        contains(r, "deleteById", "UPDATE acct_roles SET deleted = true WHERE acct_id = ? AND deleted = false",
                "DELETE FROM acct_more WHERE acct_id = ?");
        // まとめて削除するときは、行を消す
        contains(r, "deleteAllInBatch", "DELETE FROM acct_roles WHERE acct_id IN (?)");
        contains(r, "dto", "JOIN roles");
        // メソッドの名前から作るクエリは、関連先に条件があれば結合する。JPQL は外部キーの列だけを見る
        contains(r, "findByMainId", "LEFT JOIN roles");
        assertTrue(!statement(r, "jpqlId").plainSql().contains("roles"), statement(r, "jpqlId").plainSql());
    }

    @Test
    void abstractUnionParents() throws Exception {
        write("Doc", "@Entity @Table(name = \"docs\") @Inheritance(strategy = InheritanceType.TABLE_PER_CLASS)"
                + " public abstract class Doc { @Id Long id; String title; }");
        write("Memo", "@Entity @Table(name = \"memos\") public class Memo extends Doc { String body;"
                + " @ElementCollection @CollectionTable(name = \"memo_marks\") List<String> marks; }");
        write("Bill", "@Entity @Table(name = \"bills\") public class Bill extends Doc { int amount; }");
        write("Tp", "@Entity @Table(name = \"tps\") @Inheritance(strategy = InheritanceType.TABLE_PER_CLASS)"
                + " public class Tp { @Id Long id; String tn; }");
        write("Tk", "@Entity @Table(name = \"tks\") public class Tk extends Tp { String tkn; }");
        write("DocR", """
                public interface DocR extends JpaRepository<Doc, Long> {
                    @Query("select d from Doc d where d.title = 'x'") List<Doc> titled(); void deleteByTitle(String t);
                    @Modifying @Query("insert into Tp (id, tn) select t.id + 100, t.tn from Tp t") int copy(); }
                """);
        write("S", "class S { DocR r; void f() { r.save(null); r.findAll(); } }");
        LoadResult r = load();
        for (String id : new String[] {"titled", "findAll", "save", "deleteByTitle"}) {
            assertTrue(!statement(r, id).analysis().tables().containsKey("docs"), statement(r, id).plainSql());
            assertTrue(statement(r, id).analysis().tables().keySet().containsAll(java.util.List.of("memos", "bills")),
                    statement(r, id).plainSql());
        }
        contains(r, "save", "INSERT INTO memo_marks");
        // 相手は親のテーブルのままで、読む側は子のテーブルも読む
        contains(r, "copy", "insert into tps (id, tn) select t.id + 100, t.tn from tps t",
                "insert into tps (id, tn) select t.id + 100, t.tn from tks t");
    }

    @Test
    void eagerCollectionsAreInTheNote() throws Exception {
        write("Mem", "@Entity @Table(name = \"mems\") public class Mem { @Id Long id; }");
        write("Dept", "@Entity @Table(name = \"depts\") public class Dept { @Id Long id; }");
        write("Next", "@Entity @Table(name = \"nexts\") public class Next { @Id Long id; @ManyToOne Dept far; }");
        write("Inn", "@Embeddable public class Inn { @Column(name = \"ifix\", updatable = false) String fix; String iv; @ManyToOne Dept tm; }");
        write("Eag", """
                @Entity @Table(name = "eags") public class Eag { @Id Long id; String gnm; @Embedded Inn inn;
                    @ElementCollection(fetch = FetchType.EAGER) @CollectionTable(name = "eag_pins") Set<String> pins;
                    @ManyToMany(fetch = FetchType.EAGER) @JoinTable(name = "eag_mems") Set<Mem> mems; @ManyToOne Next next; }
                """);
        write("EagR", "public interface EagR extends JpaRepository<Eag, Long> {"
                + " @Query(\"select g from Eag g where g.gnm = 'x'\") List<Eag> named(); }");
        write("S", "class S { EagR r; void f() { r.save(null); } }");
        LoadResult r = load();
        String notes = statement(r, "named").notes().toString();
        for (String part : new String[] {"pins（eag_pins）", "mems（eag_mems、mems）", "next（nexts）", "inn.tm（depts）"}) {
            assertTrue(notes.contains(part), part + " / " + notes);
        }
        // 埋め込みのクラスに書いた updatable = false の列は、INSERT だけに入れる
        contains(r, "save", "ifix", "UPDATE eags SET gnm = ?, iv = ?");
    }

    @Test
    void shortEnumConstantsAreValues() throws Exception {
        write("Usr", "@Entity @Table(name = \"usrs\") public class Usr { @Id Long id; @Enumerated Status state; }");
        write("Status", "public enum Status { OPEN }");
        write("UsrR", "public interface UsrR extends JpaRepository<Usr, Long> {"
                + " @Query(\"select u from Usr u where u.state = Status.OPEN\") List<Usr> open(); }");
        contains(load(), "open", "u.state = 'OPEN'");
        assertEquals("[usrs.*, usrs.state]", new java.util.TreeSet<>(statement(load(), "open").analysis().columns().keySet()).toString());
    }

    /** abstract の親と子の間の abstract のクラスにも、テーブルが無い。同じエンティティへの 2 つの関連の先を、それぞれ注意に出す */
    @Test
    void abstractMiddleAndTwoPaths() throws Exception {
        write("Doc", "@Entity @Table(name = \"docs\") @Inheritance(strategy = InheritanceType.TABLE_PER_CLASS) public abstract class Doc { @Id Long id; }");
        write("Mid", "@Entity @Table(name = \"mids\") public abstract class Mid extends Doc { }");
        write("Memo", "@Entity @Table(name = \"memos\") public class Memo extends Mid { @ManyToOne Pers main; @ManyToOne Pers sub; }");
        write("Pers", "@Entity @Table(name = \"perss\") public class Pers { @Id Long id; @ManyToOne Dept dep; }");
        write("Dept", "@Entity @Table(name = \"depts\") public class Dept { @Id Long id; }");
        write("DocR", "public interface DocR extends JpaRepository<Doc, Long> { @Query(\"select d from Doc d\") List<Doc> every();"
                + " @Query(\"select m from Memo m\") List<Memo> memos(); }");
        LoadResult r = load();
        assertEquals("[memos]", statement(r, "every").analysis().tables().keySet().toString());
        String notes = statement(r, "memos").notes().toString();
        assertTrue(notes.contains("main.dep（depts）") && notes.contains("sub.dep（depts）"), notes);
    }
}
