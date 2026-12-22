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
        assertEquals("items(RD), item_tags(D), item_dims(D), item_rel(D)", statement(r, "deleteByName").tables());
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

    /** Hibernate 6.6 と Spring Data JPA 3.4 が実際に実行した SQL のテーブルと比べて、欠けていたもの */
    @Test
    void tablesThatHibernateUses() throws Exception {
        write("Tag", """
                @Entity @Table(name = "tags") public class Tag { @Id private Long id; private String label;
                    @ManyToMany(mappedBy = "tags") private Set<Acct> accts; }
                """);
        write("Acct", """
                @Entity @Table(name = "accts") @Inheritance(strategy = InheritanceType.JOINED) public class Acct {
                    @Id private Long id; private String owner;
                    @ManyToMany @JoinTable(name = "acct_tags", joinColumns = @JoinColumn(name = "acct_id"),
                        inverseJoinColumns = @JoinColumn(name = "tag_id")) private Set<Tag> tags;
                    @OneToMany(mappedBy = "acct") private List<Prof> profs;
                    @OneToOne(mappedBy = "first", fetch = FetchType.LAZY) private Prof main; }
                """);
        write("Card", """
                @Entity @Table(name = "cards") public class Card extends Acct { private String brand;
                    @ElementCollection @CollectionTable(name = "card_pins", joinColumns = @JoinColumn(name = "card_id"))
                    @Column(name = "pin") private List<String> pins; }
                """);
        write("Prof", """
                @Entity @Table(name = "profs") public class Prof { @Id private Long id;
                    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "acct_id") private Acct acct;
                    @OneToOne @JoinColumn(name = "first_id") private Acct first;
                    @ManyToOne @JoinColumn(name = "shape_id") private Shape shape; }
                """);
        write("Shape", """
                @Entity @Table(name = "shapes") @Inheritance(strategy = InheritanceType.TABLE_PER_CLASS)
                public class Shape { @Id private Long id; private String color; }
                """);
        write("Circle", "@Entity @Table(name = \"circles\") public class Circle extends Shape { private int radius; }");
        write("Line", "@Entity @Table(name = \"lines\") public class Line { @EmbeddedId private LineKey key; private int qty; }");
        write("LineKey", "@Embeddable public class LineKey { @Column(name = \"ord_no\") private Long ordNo; private int seq; }");
        write("ShapeR", """
                public interface ShapeR extends org.springframework.data.jpa.repository.JpaRepository<Shape, Long> {
                    void deleteByColor(String c); }
                """);
        write("R", """
                import org.springframework.data.jpa.repository.*;
                public interface R extends JpaRepository<Acct, Long> {
                    @Query("select a.id from Acct a where a.tags is empty") List<Long> empty();
                    @Query("select a.id from Acct a where a.profs is not empty") List<Long> notEmpty();
                    @Query("select a.id from Acct a where size(a.tags) > 1") List<Long> size();
                    @Query("select a.id from Acct a where ?1 member of a.tags") List<Long> member(Tag t);
                    @Query("select p.id from Prof p where ?1 not member p.acct.tags") List<Long> notMember(Tag t);
                    @Query("select p from Prof p join fetch p.acct") List<Prof> fetched();
                    @Query("select p.acct from Prof p") List<Acct> relation();
                    @Query("select a.id from Acct a where type(a) = Card") List<Long> type();
                    @Query("select p.id from Prof p where p.shape.color = ?1") List<Long> shapePath(String c);
                    @Query("select p from Prof p where p.shape.color = ?1") List<Prof> shapeJoin(String c);
                    @Modifying @Query("update Shape s set s.color = ?1") int paint(String c);
                    @Modifying @Query("delete from Acct a where a.owner = ?1") int del(String o);
                    @Modifying @Query("delete from Tag t where t.label = ?1") int delTag(String l);
                    @Modifying @Query("insert into Line (key.ordNo, key.seq, qty) select a.id, 1, 2 from Acct a") int lines();
                    void deleteByOwner(String o);
                    List<Acct> findByTagsIsEmpty();
                }
                """);
        write("S", "class S { R r; ShapeR s; void f() { r.findById(1L); r.deleteAllInBatch(); s.findAll(); s.deleteById(1L); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        for (SqlStatement s : r.statements()) {
            assertTrue(s.analysis().parsed() && s.analysis().error().isEmpty(), s.plainSql() + ": " + s.analysis().error());
        }
        tables(r, "empty", "accts(R), acct_tags(R)");
        contains(r, "empty", "NOT EXISTS (SELECT 1 FROM acct_tags ct1 WHERE ct1.acct_id = a.id)");
        tables(r, "notEmpty", "accts(R), profs(R)");
        contains(r, "notEmpty", "where EXISTS (SELECT 1 FROM profs ct1 WHERE ct1.acct_id = a.id)");
        tables(r, "size", "accts(R), acct_tags(R)");
        contains(r, "member", "?1 IN (SELECT ct1.tag_id FROM acct_tags ct1 WHERE ct1.acct_id = a.id)");
        tables(r, "notMember", "profs(R), accts(R), acct_tags(R)");
        contains(r, "notMember", "?1 NOT IN (SELECT ct");
        tables(r, "fetched", "profs(R), accts(R), cards(R)");
        tables(r, "relation", "profs(R), accts(R), cards(R)");
        tables(r, "type", "accts(R), cards(R)");
        contains(r, "type", "= 'Card'");
        // 関連をたどった先が TABLE_PER_CLASS の親のときも、子のテーブルを読む
        tables(r, "shapePath", "profs(R), shapes(R), circles(R)");
        tables(r, "paint", "shapes(U), circles(U)");
        tables(r, "del", "accts(D), cards(D), acct_tags(D), card_pins(D)");
        // 相手の側に @JoinTable を書いた関連の、結合のテーブルの行も削除する
        tables(r, "delTag", "tags(D), acct_tags(D)");
        contains(r, "lines", "(ord_no, seq, qty)");
        tables(r, "deleteByOwner", "accts(RD), cards(RD), acct_tags(D), card_pins(D)");
        tables(r, "findByTagsIsEmpty", "accts(R), cards(R), acct_tags(R)");
        tables(r, "deleteAllInBatch", "accts(D), cards(D), acct_tags(D), card_pins(D)");
        tables(r, "findAll", "shapes(R), circles(R)");
        tables(r, "deleteById", "shapes(RD), circles(RD)");
        tables(r, "deleteByColor", "shapes(RD), circles(RD)");
        // すぐに読む関連は、テーブルを注意に出す。相手の側に外部キーのある OneToOne は、LAZY と書いてもすぐに読む
        assertTrue(statement(r, "findById").notes().stream().anyMatch(n -> n.contains("main（profs）、main.shape（shapes） もすぐに読みます")),
                statement(r, "findById").notes()::toString);
        assertTrue(statement(r, "fetched").notes().stream().anyMatch(n -> n.contains("関連 shape（shapes） もすぐに")),
                statement(r, "fetched").notes()::toString);
        // 結合しているテーブルの関連は、注意に出さない
        assertTrue(statement(r, "shapeJoin").notes().stream().noneMatch(n -> n.contains("shape（shapes）")),
                statement(r, "shapeJoin").notes()::toString);
    }

    /** 別名の無い JPQL、FROM に書いたコレクション、相手の側に外部キーのある OneToOne、Map のキー。Hibernate の SQL と比べた */
    @Test
    void pathsFromEntitiesWithoutAlias() throws Exception {
        write("Item", """
                @Entity @Table(name = "items") public class Item { @Id private Long id; private String iname; private int price;
                    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "maker_id") private Party maker;
                    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "parent_id") private Item parent;
                    @OneToMany(mappedBy = "parent") private List<Item> kids;
                    @OneToOne(mappedBy = "item") private Memo memo;
                    @Embedded private Spot spot;
                    @ElementCollection @CollectionTable(name = "item_attrs", joinColumns = @JoinColumn(name = "i_id"))
                    @MapKeyColumn(name = "akey") @Column(name = "aval") private java.util.Map<String, String> attrs; }
                """);
        write("Spot", "@Embeddable public class Spot { @ManyToOne @JoinColumn(name = \"spot_party\") private Party at; }");
        write("Memo", """
                @Entity @Table(name = "memos") public class Memo { @Id private Long id; private String body;
                    @OneToOne @JoinColumn(name = "item_id") private Item item; }
                """);
        write("Party", """
                @Entity @Table(name = "parties") public class Party { @Id private Long id; private String pname;
                    @OneToMany(mappedBy = "maker") private List<Item> made; }
                """);
        write("R", """
                import org.springframework.data.jpa.repository.*;
                public interface R extends JpaRepository<Item, Long> {
                    @Query("from Item where price > 1 and parent.iname = 'x'") List<Item> bareParent();
                    @Query("select iname from Item where maker.pname = 'x' order by iname") List<String> bareMaker();
                    @Query("from Party where made is empty") List<Party> bareEmpty();
                    @Query("select i.id from Item i where exists (select k from i.kids k where k.price > 1 or k.price = 0)") List<Long> kids();
                    @Query("select i.id from Item i where 5 < all (select k.price from i.kids k)") List<Long> kidsAll();
                    @Query("select i.id from Item i where i.memo is null") List<Long> noMemo();
                    @Query("select i.id from Item i where i.spot.at.made is empty") List<Long> embeddedPath();
                    @Query("select p.made from Party p") List<Item> collection();
                    @Query("select i.id from Item i join i.attrs a where key(a) = 'k' and value(a) = 'v'") List<Long> keys();
                    @Query("select id from Item where price = 1") List<Long> plain();
                }
                """);
        LoadResult r = parsed();
        tables(r, "bareParent", "items(R)");
        contains(r, "bareParent", "where j1.price > 1 and j1_parent.iname = 'x'");
        tables(r, "bareMaker", "items(R), parties(R)");
        contains(r, "bareMaker", "j1_maker.pname = 'x' order by j1.iname");
        tables(r, "bareEmpty", "parties(R), items(R)");
        contains(r, "kids", "from items k where k.parent_id = i.id AND ( k.price > 1 or k.price = 0) )");
        contains(r, "kidsAll", "from items k WHERE k.parent_id = i.id )");
        tables(r, "noMemo", "items(R), memos(R)");
        tables(r, "embeddedPath", "items(R), parties(R)");
        contains(r, "embeddedPath", "NOT EXISTS (SELECT 1 FROM items ct");
        tables(r, "collection", "parties(R), items(R)");
        contains(r, "keys", "a.akey = 'k' and a.aval = 'v'");
        contains(r, "plain", "select id from items where price = 1");
    }

    /** 継承の子を見分ける列と、Hibernate がいつも付ける条件。Hibernate の SQL と比べた */
    @Test
    void conditionsThatHibernateAdds() throws Exception {
        write("Usr", """
                @Entity @Table(name = "usrs")
                @org.hibernate.annotations.SQLRestriction("is_deleted = false and coalesce(state, 'state') <> 'x'")
                @org.hibernate.annotations.SQLDelete(sql = "UPDATE usrs SET is_deleted = true WHERE id = ?")
                public class Usr { @Id private Long id; @Column(name = "usr_name") private String nm; private String state;
                    @Column(name = "is_deleted") private boolean deleted;
                    @ManyToOne @JoinColumn(name = "dep_id") private Dep dep; }
                """);
        write("Dep", """
                @Entity @Table(name = "deps") @org.hibernate.annotations.SoftDelete public class Dep { @Id private Long id;
                    private String dname; @OneToMany(mappedBy = "dep") private List<Usr> usrs; }
                """);
        write("Veh", """
                @Entity @Table(name = "vehs") @Inheritance @DiscriminatorColumn(name = "vkind")
                @org.hibernate.annotations.Where(clause = "gone = 0")
                public class Veh { @Id private Long id; private int gone; }
                """);
        write("Car", "@Entity @DiscriminatorValue(\"C\") public class Car extends Veh { private int doors; }");
        write("Van", "@Entity public class Van extends Car { private int load; }");
        write("R", """
                import org.springframework.data.jpa.repository.*;
                public interface R extends JpaRepository<Usr, Long> {
                    @Query("select u.nm from Usr u where u.nm = 'x' or u.id = 1 order by u.nm") List<String> or();
                    @Query("from Usr") List<Usr> bare();
                    @Query("select u.id from Usr u join u.dep d where d.dname = 'x'") List<Long> joined();
                    @Query("select u.id from Usr u where u.dep.dname = 'x'") List<Long> path();
                    @Query("select d.id from Dep d where d.usrs is empty") List<Long> empty();
                    @Query("select v.id from Veh v where type(v) = Car") List<Long> type();
                    @Query("select v.id from Veh v where treat(v as Car).doors = 2") List<Long> treat();
                    @Modifying @Query("update Car c set c.doors = 1") int update();
                    @Modifying @Query("delete from Usr u where u.nm = 'x'") int del();
                    @Modifying @Query("delete from Dep d where d.dname = 'x'") int softDel();
                    @Modifying @Query("delete Dep") int softAll();
                    void deleteByNm(String n);
                }
                """);
        write("CarR", "public interface CarR extends org.springframework.data.jpa.repository.JpaRepository<Car, Long> { }");
        write("DepR", "public interface DepR extends org.springframework.data.jpa.repository.JpaRepository<Dep, Long> { }");
        write("S", "class S { R r; CarR c; DepR d; void f() { r.findById(1L); r.deleteById(1L); c.save(null); c.count(); "
                + "d.deleteAllInBatch(); d.saveAll(null); } }");
        LoadResult r = parsed();
        String always = "(u.is_deleted = false and coalesce(u.state, 'state') <> 'x')";
        contains(r, "or", "where " + always + " AND ( u.usr_name = 'x' or u.id = 1 ) order by");
        contains(r, "bare", "WHERE (is_deleted = false");
        contains(r, "joined", "join deps d ON d.id = u.dep_id AND d.deleted = false where " + always + " AND d.dname = 'x'");
        contains(r, "path", "JOIN deps u_dep ON u_dep.id = u.dep_id AND u_dep.deleted = false");
        contains(r, "empty", "ct1.dep_id = d.id AND (ct1.is_deleted = false");
        contains(r, "type", "(v.gone = 0) AND v.vkind = 'C'");
        contains(r, "treat", "v.vkind IN ('C', 'Van')");
        contains(r, "update", "WHERE c.vkind IN ('C', 'Van') AND (c.gone = 0)");
        // JPQL の DELETE は、@SQLDelete があっても DELETE になる。@SoftDelete なら UPDATE になる
        tables(r, "del", "usrs(D)");
        tables(r, "softDel", "deps(U)");
        contains(r, "softDel", "UPDATE deps d SET deleted = true where d.deleted = false AND d.dname = 'x'");
        contains(r, "softAll", "UPDATE deps SET deleted = true WHERE deleted = false");
        // 1 件ずつの削除は、@SQLDelete の SQL を実行する
        tables(r, "deleteByNm", "usrs(RU)");
        tables(r, "deleteById", "usrs(RU)");
        assertEquals("UPDATE", statement(r, "deleteByNm").type());
        contains(r, "findById", "WHERE x.id = ? AND (x.is_deleted = false");
        contains(r, "count", "WHERE x.vkind IN ('C', 'Van') AND (x.gone = 0)");
        contains(r, "save", "doors, vkind) VALUES");
        contains(r, "saveAll", "dname, deleted) VALUES");
        tables(r, "deleteAllInBatch", "deps(U)");
    }

    /** 複合の外部キー、主キーでない列を参照する外部キー、主キーを共有する関連。Hibernate の SQL と比べた */
    @Test
    void foreignKeyColumns() throws Exception {
        write("OrdId", "@Embeddable public class OrdId { @Column(name = \"co\") private Long company; private int no; }");
        write("Ord", """
                @Entity @Table(name = "ords") public class Ord { @EmbeddedId private OrdId id; private String memo;
                    @OneToMany(mappedBy = "ord") @org.hibernate.annotations.SQLRestriction("l_del = 0") private List<Ln> lns;
                    @ManyToMany @JoinTable(name = "ord_labs", joinColumns = {
                        @JoinColumn(name = "o_co", referencedColumnName = "co"), @JoinColumn(name = "o_no", referencedColumnName = "no")},
                        inverseJoinColumns = @JoinColumn(name = "lab_id"))
                    @org.hibernate.annotations.SQLJoinTableRestriction("j_del = 0") private Set<Lab> labs; }
                """);
        write("Lab", "@Entity @Table(name = \"labs\") public class Lab { @Id private Long id; private String code; }");
        write("Ln", """
                @Entity @Table(name = "lns") public class Ln { @Id private Long id; private int qty;
                    @Column(name = "l_del") private int del;
                    @ManyToOne @JoinColumns({@JoinColumn(name = "ord_co", referencedColumnName = "co"),
                        @JoinColumn(name = "ord_no", referencedColumnName = "no")}) private Ord ord;
                    @ManyToOne private Pers clerk; }
                """);
        write("Pers", """
                @Entity @Table(name = "perss") public class Pers { @Id @Column(name = "pers_no") private Long id;
                    private String badge; private String pnm; }
                """);
        write("Pass", """
                @Entity @Table(name = "passes") public class Pass { @Id private Long id; private String pno;
                    @MapsId @OneToOne @JoinColumn(name = "pers_id") private Pers pers; }
                """);
        write("Desk", """
                @Entity @Table(name = "desks") public class Desk { @Id private Long id;
                    @ManyToOne @JoinColumn(name = "badge_ref", referencedColumnName = "badge") private Pers who; }
                """);
        write("SeatId", "@Embeddable public class SeatId { private Long persId; private int no; }");
        write("Seat", """
                @Entity @Table(name = "seats") public class Seat { @EmbeddedId private SeatId id;
                    @MapsId("persId") @ManyToOne @JoinColumn(name = "p_no") private Pers pers; }
                """);
        write("R", """
                import org.springframework.data.jpa.repository.*;
                public interface R extends JpaRepository<Ln, Long> {
                    @Query("select l.id from Ln l where l.ord.memo = 'x'") List<Long> memo();
                    @Query("select l.id from Ln l where l.ord.id.no = 1") List<Long> part();
                    @Query("select l.id from Ln l where l.ord is null") List<Long> none();
                    @Query("select l.id from Ln l where l.clerk.id = 1") List<Long> clerk();
                    @Query("select o.memo from Ord o where o.lns is empty") List<String> empty();
                    @Query("select o.memo from Ord o join o.labs b where b.code = 'x'") List<String> labs();
                    @Query("select s from Pass s where s.id = 1") List<Pass> pass();
                    @Query("select d.id from Desk d where d.who.badge = 'x'") List<Long> badge();
                    @Query("select d.id from Desk d where d.who.id = 1") List<Long> whoId();
                    @Query("select s.id.persId from Seat s where s.pers.pnm = 'x'") List<Long> seat();
                }
                """);
        write("OrdR", "public interface OrdR extends org.springframework.data.jpa.repository.JpaRepository<Ord, OrdId> { }");
        write("S", "class S { R r; OrdR o; void f() { r.save(null); o.deleteById(null); } }");
        LoadResult r = parsed();
        contains(r, "memo", "JOIN ords l_ord ON l_ord.co = l.ord_co AND l_ord.no = l.ord_no where l_ord.memo = 'x'");
        contains(r, "part", "from lns l where l.ord_no = 1");
        assertTrue(statement(r, "none").analysis().columnsLabel().contains("lns.ord_no(WHERE)"),
                statement(r, "none").plainSql());
        // 外部キーの列の名前を書いていなければ「フィールド_関連先の主キーの列」
        contains(r, "clerk", "l.clerk_pers_no = 1");
        contains(r, "empty", "ct1.ord_co = o.co AND ct1.ord_no = o.no AND (ct1.l_del = 0)");
        contains(r, "labs", "jt1.o_co = o.co AND jt1.o_no = o.no AND (jt1.j_del = 0)");
        contains(r, "pass", "where s.pers_id = 1");
        contains(r, "badge", "from desks d where d.badge_ref = 'x'");
        contains(r, "whoId", "ON d_who.badge = d.badge_ref where d_who.pers_no = 1");
        contains(r, "seat", "select s.p_no from seats s");
        contains(r, "save", "(id, qty, l_del, ord_co, ord_no, clerk_pers_no)");
        contains(r, "deleteById", "DELETE FROM ord_labs WHERE o_co = ? AND o_no = ? AND (j_del = 0)");
    }

    /** Hibernate は、@Version の列を UPDATE と 1 件ずつの DELETE の条件に入れる */
    @Test
    void versionIsChecked() throws Exception {
        write("Doc", """
                @Entity @Table(name = "docs") public class Doc { @Id private Long id; private String body;
                    @Version private int ver; }
                """);
        write("R", "public interface R extends org.springframework.data.jpa.repository.JpaRepository<Doc, Long> { }");
        write("S", "class S { R r; void f() { r.save(null); r.deleteById(1L); } }");
        LoadResult r = parsed();
        contains(r, "save", "UPDATE docs SET body = ?, ver = ? WHERE id = ? AND ver = ?");
        contains(r, "deleteById", "DELETE FROM docs WHERE id = ? AND ver = ?");
    }

    /** JOINED の継承で、子のテーブルの主キーの名前が違うときと、親のテーブルにある列の条件。Hibernate の SQL と比べた */
    @Test
    void joinedChildrenWithConditions() throws Exception {
        write("Par", """
                @Entity @Table(name = "pars") @Inheritance(strategy = InheritanceType.JOINED) @DiscriminatorColumn(name = "ptype")
                @org.hibernate.annotations.SQLRestriction("p_del = 0")
                public class Par { @Id private Long id; @Column(name = "p_del") private int del; private String pn; }
                """);
        write("Kid", """
                @Entity @Table(name = "kidz") @PrimaryKeyJoinColumn(name = "kid_id") public class Kid extends Par {
                    private String kn; }
                """);
        write("Sp", """
                @Entity @Table(name = "sps") @Inheritance(strategy = InheritanceType.JOINED)
                @org.hibernate.annotations.SoftDelete public class Sp { @Id private Long id; private String sn; }
                """);
        write("Sk", "@Entity @Table(name = \"sks\") public class Sk extends Sp { private String skn; }");
        write("KidR", """
                import org.springframework.data.jpa.repository.*;
                public interface KidR extends JpaRepository<Kid, Long> {
                    @Query("select k.pn from Kid k where k.id = 1") List<String> id();
                    @Query("select p.id from Par p where type(p) = Kid") List<Long> type();
                    @Query("select k.skn from Sk k") List<String> soft();
                    @Modifying @Query("delete from Sk k where k.skn = 'x'") int softDel();
                }
                """);
        write("SkR", "public interface SkR extends org.springframework.data.jpa.repository.JpaRepository<Sk, Long> { }");
        write("S", "class S { KidR k; SkR s; void f() { k.save(null); k.existsById(1L); k.deleteAllInBatch(); s.deleteById(1L); } }");
        LoadResult r = parsed();
        contains(r, "id", "JOIN pars k_pars ON k_pars.id = k.kid_id where (k_pars.p_del = 0) AND k.kid_id = 1");
        contains(r, "type", "where (p.p_del = 0) AND p.ptype = 'Kid'");
        contains(r, "soft", "k_sps.deleted = false");
        tables(r, "softDel", "sks(R), sps(U)");
        contains(r, "softDel", "SET k_sps.deleted = true where");
        contains(r, "save", "INSERT INTO kidz (kid_id, kn)");
        contains(r, "save", "INSERT INTO pars (id, p_del, pn, ptype)");
        contains(r, "existsById", "JOIN pars x1 ON x1.id = x.kid_id WHERE x.kid_id = ? AND (x1.p_del = 0)");
        contains(r, "deleteAllInBatch", "DELETE FROM kidz WHERE kid_id IN (SELECT x.kid_id FROM kidz x JOIN pars x1");
        tables(r, "deleteById", "sks(R), sps(RU)");
        contains(r, "deleteById", "UPDATE sps SET deleted = true WHERE id = ?");
    }

    private LoadResult parsed() throws Exception {
        LoadResult r = MapperScanner.load(dir, null, true);
        for (SqlStatement s : r.statements()) {
            assertTrue(s.analysis().parsed() && s.analysis().error().isEmpty(), s.plainSql() + ": " + s.analysis().error());
        }
        return r;
    }

    private static void tables(LoadResult r, String id, String expected) {
        assertEquals(new java.util.TreeSet<>(java.util.List.of(expected.split(", "))),
                new java.util.TreeSet<>(java.util.List.of(statement(r, id).tables().split(", "))), statement(r, id).plainSql());
    }
}
