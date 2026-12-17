package sample.library.repository;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import sample.library.domain.Author;

/** 著者のリポジトリ。name のフィールドは author_name の列になる */
public interface AuthorRepository extends JpaRepository<Author, Long> {

    Optional<Author> findByName(String name);
}
