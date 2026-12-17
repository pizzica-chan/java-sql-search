package sample.library.web;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.library.domain.Book;
import sample.library.service.BookService;
import sample.library.service.BookStatsService;

/** 本の API。JPA のリポジトリと EntityManager を呼ぶサービスを通る */
@RestController
@RequestMapping("/books")
public class BookController {

    private final BookService bookService;
    private final BookStatsService bookStatsService;

    public BookController(BookService bookService, BookStatsService bookStatsService) {
        this.bookService = bookService;
        this.bookStatsService = bookStatsService;
    }

    @GetMapping("/{id}")
    public Book get(@PathVariable long id) {
        return bookService.find(id);
    }

    @GetMapping
    public List<Book> search(@RequestParam String word) {
        return bookService.search(word);
    }

    @GetMapping("/by-author")
    public List<Book> byAuthor(@RequestParam String name) {
        return bookService.byAuthor(name);
    }

    @GetMapping("/count")
    public long countSince(@RequestParam int year) {
        return bookService.countSince(year);
    }

    @PostMapping
    public Book register(@RequestBody Book book, @RequestParam String author) {
        return bookService.register(book, author);
    }

    @GetMapping("/count-by-author")
    public long countByAuthor(@RequestParam long authorId) {
        return bookStatsService.countByAuthor(authorId);
    }

    @GetMapping("/on-loan")
    public List<Object[]> onLoan() {
        return bookStatsService.titlesOnLoan();
    }
}
