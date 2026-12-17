package sample.library.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Select;
import sample.library.domain.Loan;

/**
 * MyBatis-Plus の BaseMapper を継承した mapper。selectById や insert などは BaseMapper から受け継ぐメソッドで、
 * Loan のテーブルと列から SQL を推定する。findOverdue だけはアノテーションに SQL を書いた
 */
public interface LoanMapper extends BaseMapper<Loan> {

    @Select("SELECT loan_id, book_id, member_code FROM loans WHERE due_on < #{today} AND deleted = 0")
    List<Loan> findOverdue(LocalDate today);
}
