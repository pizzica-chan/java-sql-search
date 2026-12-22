package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** エンティティの列の対応を変えるアノテーションと、要素のコレクション、複合の主キーを、実行する SQL と同じに読むことを確かめる */
class JpaMappingVariantsTest {

    @TempDir
    Path dir;

    private void write(String name, String text) throws Exception {
        Path p = dir.resolve("d/" + name + ".java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, "package d; import jakarta.persistence.*; import java.util.*;\n" + text,
                StandardCharsets.UTF_8);
    }

    private static SqlStatement statement(LoadResult r, String id) {
        return r.statements().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    private static void contains(LoadResult r, String id, String sql) {
        assertTrue(statement(r, id).plainSql().replaceAll("\\s+", " ").contains(sql), statement(r, id).plainSql());
    }

    @Test
    void attributeOverrides() throws Exception {
        write("Base", "@MappedSuperclass public class Base { @Id protected Long id; protected String note; }");
        write("Addr", "@Embeddable public record Addr(String city, @Column(name = \"zip_code\") String zip) { }");
        write("Shop", """
                @Entity @Table(name = "shops")
                @AttributeOverrides({@AttributeOverride(name = "id", column = @Column(name = "shop_id")),
                    @AttributeOverride(name = "note", column = @Column(name = "shop_note"))})
                public class Shop extends Base {
                    @Embedded @AttributeOverride(name = "city", column = @Column(name = "bill_city")) private Addr bill;
                    @Embedded private Addr ship;
                }
                """);
        write("R", """
                public interface R extends org.springframework.data.jpa.repository.JpaRepository<Shop, Long> {
                    List<Shop> findByBillCityAndShipCityAndNote(String a, String b, String c);
                }
                """);
        write("S", "class S { R r; void f() { r.save(null); r.findById(1L); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        contains(r, "findByBillCityAndShipCityAndNote",
                "WHERE x.bill_city = ?1 AND x.city = ?2 AND x.shop_note = ?3");
        contains(r, "findById", "WHERE x.shop_id = ?");
        contains(r, "save", "INSERT INTO shops (shop_id, shop_note, bill_city, zip_code, city)");
    }

    @Test
    void elementCollectionsAreJoined() throws Exception {
        write("Dim", "@Embeddable public class Dim { private int width; }");
        write("Item", """
                @Entity @Table(name = "items") public class Item { @Id private Long id; private String name;
                    @ElementCollection @CollectionTable(name = "item_tags", joinColumns = @JoinColumn(name = "item_no"))
                    @Column(name = "tag") private Set<String> tags;
                    @ElementCollection @CollectionTable(name = "item_dims", joinColumns = @JoinColumn(name = "item_no"))
                    private List<Dim> dims;
                    @ManyToMany @JoinTable(name = "item_rel", joinColumns = @JoinColumn(name = "a"),
                        inverseJoinColumns = @JoinColumn(name = "b")) private List<Item> related; }
                """);
        write("R", """
                public interface R extends org.springframework.data.jpa.repository.JpaRepository<Item, Long> {
                    @org.springframework.data.jpa.repository.Query("select i from Item i join i.tags t join i.dims d where t = ?1 and d.width > 1")
                    List<Item> joined(String t);
                    List<Item> findByTagsIn(List<String> t);
                    List<Item> findByDimsWidth(int w);
                    void deleteByName(String n);
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("items(R), item_tags(R), item_dims(R)", statement(r, "joined").tables());
        contains(r, "joined", "join item_tags t ON t.item_no = i.id join item_dims d ON d.item_no = i.id "
                + "where t.tag = ?1 and d.width > 1");
        contains(r, "findByTagsIn", "LEFT JOIN item_tags x_tags ON x_tags.item_no = x.id WHERE x_tags.tag IN (?1)");
        contains(r, "findByDimsWidth", "WHERE x_dims.width = ?1");
        // 1 件ずつ削除するときは、要素のコレクションと結合のテーブルの行も消える
        assertEquals("items(D), item_tags(D), item_dims(D), item_rel(D)", statement(r, "deleteByName").tables());
    }

    @Test
    void compositeIdsAndReadOnlyColumns() throws Exception {
        write("Line", """
                @Entity @Table(name = "lines") @IdClass(LineId.class) public class Line { @Id private Long orderNo;
                    @Id private int seq; private String memo; @Column(updatable = false) private String createdBy;
                    @Column(name = "dept", insertable = false, updatable = false) private Long deptNo;
                    @org.hibernate.annotations.Formula("(select count(*) from hist h)") private int histories;
                    @Column(name = "viewed", insertable = false, updatable = false) private Long viewed;
                    @ManyToOne @JoinColumn(name = "dept") private Line parent; }
                """);
        write("R", "public interface R extends org.springframework.data.repository.CrudRepository<Line, LineId> { }");
        write("S", "class S { R r; void f() { r.save(null); r.findById(null); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        contains(r, "findById", "WHERE x.orderNo = ? AND x.seq = ?");
        contains(r, "save", "INSERT INTO lines (orderNo, seq, memo, createdBy, dept) VALUES");
        contains(r, "save", "UPDATE lines SET memo = ?, dept = ? WHERE orderNo = ? AND seq = ?");
        assertTrue(statement(r, "findById").notes().stream().anyMatch(n -> n.contains("histories")),
                statement(r, "findById").notes()::toString);
    }

    @Test
    void treatAndEnumConstants() throws Exception {
        write("Pay", "@Entity @Table(name = \"pays\") @Inheritance(strategy = InheritanceType.JOINED) "
                + "public class Pay { @Id private Long id; private String state; }");
        write("Card", "@Entity @Table(name = \"cards\") public class Card extends Pay { private String brand; }");
        write("R", """
                public interface R extends org.springframework.data.jpa.repository.JpaRepository<Pay, Long> {
                    @org.springframework.data.jpa.repository.Query("select p.id from Pay p where treat(p as Card).brand = ?1 and p.state = d.State.OPEN")
                    List<Long> cards(String b);
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("pays(R), cards(R)", statement(r, "cards").tables());
        String columns = statement(r, "cards").analysis().columnsLabel();
        assertTrue(columns.contains("cards.brand(WHERE)"), columns);
        assertFalse(columns.contains("OPEN"), columns);
    }

    @Test
    void springDataJdbcEmbeddedPrefix() throws Exception {
        Files.createDirectories(dir.resolve("d"));
        Files.writeString(dir.resolve("d/Bk.java"), """
                package d;
                import org.springframework.data.annotation.*;
                import org.springframework.data.relational.core.mapping.*;
                @Table("bk") public record Bk(@Id Long id, @Embedded.Nullable(prefix = "d_") Dim dim, @Transient int t) { }
                """);
        Files.writeString(dir.resolve("d/Dim.java"), "package d; public record Dim(int width) { }");
        Files.writeString(dir.resolve("d/R.java"), """
                package d;
                public interface R extends org.springframework.data.repository.CrudRepository<Bk, Long> {
                    @org.springframework.data.jdbc.repository.query.Query("select 1 from bk") int one();
                    java.util.List<Bk> findByDimWidth(int w);
                }
                """);
        write("S", "class S { R r; void f() { r.save(null); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        contains(r, "findByDimWidth", "WHERE x.d_width = ?1");
        contains(r, "save", "INSERT INTO bk (id, d_width) VALUES");
    }

    @Test
    void treatChoosesTheWrittenChild() throws Exception {
        // 同じ名前のフィールドを持つ子が 2 つあっても、TREAT に書いた子の列にする
        write("Acct", "@Entity @Table(name = \"acct\") @Inheritance(strategy = InheritanceType.JOINED) "
                + "public class Acct { @Id private Long id; private String owner; }");
        write("Card", "@Entity @Table(name = \"card_acct\") public class Card extends Acct { "
                + "@Column(name = \"card_brand\") private String brand; }");
        write("Checking", "@Entity @Table(name = \"chk_acct\") @SecondaryTable(name = \"chk_x\") public class Checking "
                + "extends Acct { @Column(name = \"chk_brand\") private String brand; "
                + "@Column(table = \"chk_x\") private String memo; }");
        write("Own", "@Entity @Table(name = \"own\") public class Own { @Id private Long id; "
                + "@ManyToOne @JoinColumn(name = \"a_id\") private Acct acct; }");
        write("R", """
                import org.springframework.data.jpa.repository.*;
                public interface R extends JpaRepository<Acct, Long> {
                    @Query("select a.id from Acct a where treat(a as Checking).brand = ?1") List<Long> checking(String b);
                    @Query("select a.id from Acct a where treat(a as d.Card).brand = ?1") List<Long> card(String b);
                    @Query("select o.id from Own o join treat(o.acct as Checking) c where c.brand = ?1") List<Long> joined(String b);
                    @Query("select o.id from Own o where treat(o.acct as Checking).memo = ?1") List<Long> path(String b);
                    @Query("select a.id from Acct a where a.brand = ?1") List<Long> bare(String b);
                    @Query("insert into Checking (id, owner, brand, memo) select o.id, o.id, o.id, o.id from Own o") int insert();
                    @Query("insert into Card (id, brand) values (1, :b)") int insertCard(String b);
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("acct(R), chk_acct(R)", statement(r, "checking").tables());
        contains(r, "checking", "a_chk_acct.chk_brand = ?1");
        assertEquals("acct(R), card_acct(R)", statement(r, "card").tables());
        assertEquals("own(R), acct(R), chk_acct(R)", statement(r, "joined").tables());
        contains(r, "path", "chk_x.memo = ?1");
        // TREAT を書かず、どの子のフィールドか決まらないときは、注意に出す
        assertTrue(statement(r, "bare").notes().stream().anyMatch(n -> n.contains("Card、Checking")),
                statement(r, "bare").notes()::toString);
        // 子のエンティティの INSERT は、親と二次のテーブルにも行を作る
        assertEquals("chk_acct(C), own(R), acct(C), chk_x(C)", statement(r, "insert").tables());
        String columns = statement(r, "insert").analysis().columnsLabel();
        assertTrue(columns.contains("acct.owner(SET)") && columns.contains("chk_x.memo(SET)")
                && columns.contains("chk_acct.chk_brand(SET)") && !columns.contains("chk_acct.owner"), columns);
        assertEquals("card_acct(C), acct(C)", statement(r, "insertCard").tables());
    }

    @Test
    void childFieldsWithoutTreat() throws Exception {
        write("A", "@Entity @Table(name = \"a\") @Inheritance(strategy = InheritanceType.JOINED) "
                + "public class A { @Id private Long id; }");
        write("Card", "@Entity @Table(name = \"card\") public class Card extends A { private String brand; }");
        write("Gold", "@Entity @Table(name = \"gold\") public class Gold extends Card { private int bonus; }");
        // 方式を書かない @Inheritance は SINGLE_TABLE
        write("P", "@Entity @Table(name = \"p\") @Inheritance public class P { @Id private Long id; }");
        write("P1", "@Entity public class P1 extends P { private String tag; }");
        write("P2", "@Entity public class P2 extends P { private String tag; }");
        write("R", """
                import org.springframework.data.jpa.repository.*;
                public interface R extends JpaRepository<A, Long> {
                    @Query("select a.id from A a where a.brand = ?1") List<Long> grandchild(String b);
                    @Query("select p.id from P p where p.tag = ?1") List<Long> single(String b);
                    @Query("select a.id from A a where treat(a as Nope).brand = ?1") List<Long> unknown(String b);
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        // 孫が受け継いだフィールドは同じ列なので、どの子か決まらないとはしない
        assertEquals("a(R), card(R)", statement(r, "grandchild").tables());
        assertTrue(statement(r, "grandchild").notes().stream().noneMatch(n -> n.contains("どれにもある")),
                statement(r, "grandchild").notes()::toString);
        assertEquals("p(R)", statement(r, "single").tables());
        assertTrue(statement(r, "single").notes().stream().noneMatch(n -> n.contains("どれにもある")),
                statement(r, "single").notes()::toString);
        assertTrue(statement(r, "unknown").notes().stream().anyMatch(n -> n.contains("TREAT に書いたエンティティ Nope")),
                statement(r, "unknown").notes()::toString);
    }
}
