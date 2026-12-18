package sample.event.domain;

import java.time.LocalDate;
import java.util.List;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.MappedCollection;
import org.springframework.data.relational.core.mapping.Table;

/**
 * Spring Data JDBC の集約。チケットは集約の中のエンティティで、events の id を event_id の列に、リストの位置を seq の列に
 * 入れて tickets のテーブルに書き込む
 */
@Table("events")
public class Event {

    @Id
    private Long id;
    private String title;
    /** 列の名前を書かないので、held_on の列になる */
    private LocalDate heldOn;
    @MappedCollection(idColumn = "event_id", keyColumn = "seq")
    private List<Ticket> tickets;

    public Long getId() {
        return id;
    }

    public String getTitle() {
        return title;
    }

    public LocalDate getHeldOn() {
        return heldOn;
    }

    public List<Ticket> getTickets() {
        return tickets;
    }
}
