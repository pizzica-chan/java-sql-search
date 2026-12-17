package sample.library.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 著者。JPA のエンティティ */
@Entity
@Table(name = "authors")
public class Author {

    @Id
    @Column(name = "author_id")
    private Long id;

    @Column(name = "author_name")
    private String name;

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }
}
