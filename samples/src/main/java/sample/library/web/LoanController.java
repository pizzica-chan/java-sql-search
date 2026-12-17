package sample.library.web;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.library.domain.Loan;
import sample.library.report.LoanReportDao;
import sample.library.service.LoanService;

/** 貸し出しの API。MyBatis-Plus の mapper を呼ぶサービスと、JdbcTemplate に SQL を渡す集計を通る */
@RestController
@RequestMapping("/loans")
public class LoanController {

    private final LoanService loanService;
    private final LoanReportDao loanReportDao;

    public LoanController(LoanService loanService, LoanReportDao loanReportDao) {
        this.loanService = loanService;
        this.loanReportDao = loanReportDao;
    }

    /** ServiceImpl から受け継ぐ list() を呼ぶ */
    @GetMapping
    public List<Loan> all() {
        return loanService.list();
    }

    @GetMapping("/{id}")
    public Loan get(@PathVariable long id) {
        return loanService.find(id);
    }

    @PostMapping
    public void lend(@RequestBody Loan loan) {
        loanService.lend(loan);
    }

    @PutMapping("/{id}/due")
    public void extend(@PathVariable long id, @RequestParam LocalDate dueOn) {
        loanService.extend(id, dueOn);
    }

    @DeleteMapping("/{id}")
    public void giveBack(@PathVariable long id) {
        loanService.giveBack(id);
    }

    /** JdbcTemplate に SQL を渡す集計を呼ぶ */
    @GetMapping("/report")
    public List<Map<String, Object>> report() {
        return loanReportDao.loansByTitle();
    }

    @GetMapping("/overdue")
    public List<Loan> overdue() {
        return loanService.overdue();
    }
}
