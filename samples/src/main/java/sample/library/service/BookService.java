package sample.library.service;

import java.util.List;
import org.springframework.stereotype.Service;
import sample.library.domain.Author;
import sample.library.domain.Book;
import sample.library.repository.AuthorRepository;
import sample.library.repository.BookRepository;

/** JPA のリポジトリを呼ぶサービス */
@Service
public class BookService {

    private final BookRepository bookRepository;
    private final AuthorRepository authorRepository;

    public BookService(BookRepository bookRepository, AuthorRepository authorRepository) {
        this.bookRepository = bookRepository;
        this.authorRepository = authorRepository;
    }

    public Book find(long id) {
        return bookRepository.findById(id).orElseThrow();
    }

    public List<Book> search(String word) {
        return bookRepository.findByTitleContainingOrderByPublishedYearDesc(word);
    }

    public List<Book> byAuthor(String name) {
        return bookRepository.findByAuthorName(name);
    }

    public long countSince(int year) {
        return bookRepository.countPublishedSince(year);
    }

    /** 著者を名前で探してから、本を登録する */
    public Book register(Book book, String authorName) {
        Author author = authorRepository.findByName(authorName).orElseThrow();
        book.setAuthor(author);
        return bookRepository.save(book);
    }
}
