package sample.event.domain;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

/** イベントのチケット。Event の集約の中のエンティティ */
@Table("tickets")
public record Ticket(@Column("holder") String holderName, int price) {
}
