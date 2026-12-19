package sample.library.repository;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import sample.library.domain.Book;

/**
 * Spring Data JPA のリポジトリ。findById と save は JpaRepository から受け継ぐメソッドで、エンティティから SQL を推定する
 */
public interface BookRepository extends JpaRepository<Book, Long> {

    /** メソッドの名前から作るクエリ。title の LIKE の条件になる */
    List<Book> findByTitleContainingOrderByPublishedYearDesc(String word);

    /** JPQL。b.author.name のように関連をたどる式は、JPA の決まりのとおり authors を INNER JOIN でつなぐ */
    @Query("select b from Book b where b.author.name = :name")
    List<Book> findByAuthorName(@Param("name") String name);

    /** ネイティブの SQL。そのまま読む */
    @Query(value = "SELECT COUNT(*) FROM books WHERE published_year >= ?1", nativeQuery = true)
    long countPublishedSince(int year);
}
