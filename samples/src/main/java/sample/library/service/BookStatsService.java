package sample.library.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.List;
import org.springframework.stereotype.Service;

/** EntityManager に JPQL とネイティブの SQL を渡すサービス。文の namespace はこのクラスになる */
@Service
public class BookStatsService {

    private static final String COUNT_BY_AUTHOR = "select count(b) from Book b where b.author.id = :authorId";

    @PersistenceContext
    private EntityManager em;

    public long countByAuthor(long authorId) {
        return em.createQuery(COUNT_BY_AUTHOR, Long.class).setParameter("authorId", authorId).getSingleResult();
    }

    @SuppressWarnings("unchecked")
    public List<Object[]> titlesOnLoan() {
        return em.createNativeQuery("SELECT b.title, l.due_on FROM books b JOIN loans l ON l.book_id = b.book_id"
                + " WHERE l.deleted = 0").getResultList();
    }
}
