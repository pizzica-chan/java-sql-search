package sample.library.report;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** JdbcTemplate に SQL を渡す集計。JPA の books と MyBatis-Plus の loans を JOIN する */
@Repository
public class LoanReportDao {

    private static final String LOANS_BY_TITLE = "SELECT b.title, COUNT(*) AS loans"
            + " FROM loans l JOIN books b ON b.book_id = l.book_id"
            + " GROUP BY b.title";

    private final JdbcTemplate jdbcTemplate;

    public LoanReportDao(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<Map<String, Object>> loansByTitle() {
        return jdbcTemplate.queryForList(LOANS_BY_TITLE);
    }
}
