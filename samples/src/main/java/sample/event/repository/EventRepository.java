package sample.event.repository;

import java.time.LocalDate;
import java.util.List;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import sample.event.domain.Event;

/**
 * Spring Data JDBC のリポジトリ。save、findById、deleteById は CrudRepository から受け継ぐメソッドで、集約の中の
 * チケットのテーブルも読み書きする
 */
public interface EventRepository extends CrudRepository<Event, Long> {

    /** メソッドの名前から作るクエリ。held_on の条件と ORDER BY になる */
    List<Event> findByHeldOnAfterOrderByHeldOn(LocalDate date);

    /** Spring Data JDBC の @Query は、いつもデータベースの SQL */
    @Query("SELECT e.* FROM events e WHERE NOT EXISTS (SELECT 1 FROM tickets t WHERE t.event_id = e.id)")
    List<Event> findWithoutTickets();

    @Modifying
    @Query("UPDATE events SET held_on = :heldOn WHERE id = :id")
    int reschedule(Long id, LocalDate heldOn);
}
