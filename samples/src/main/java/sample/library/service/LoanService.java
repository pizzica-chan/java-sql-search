package sample.library.service;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Service;
import sample.library.domain.Loan;
import sample.library.mapper.LoanMapper;

/**
 * MyBatis-Plus の mapper を呼ぶサービス。ServiceImpl を継承しているので、受け継ぐ list() なども呼べる。
 * list() は LoanMapper の selectList を実行する
 */
@Service
public class LoanService extends ServiceImpl<LoanMapper, Loan> {

    private final LoanMapper loanMapper;

    public LoanService(LoanMapper loanMapper) {
        this.loanMapper = loanMapper;
    }

    public Loan find(long id) {
        return loanMapper.selectById(id);
    }

    public void lend(Loan loan) {
        loanMapper.insert(loan);
    }

    public void extend(long id, LocalDate dueOn) {
        Loan loan = loanMapper.selectById(id);
        loan.setDueOn(dueOn);
        loanMapper.updateById(loan);
    }

    /** 論理削除なので、DELETE ではなく deleted を更新する */
    public void giveBack(long id) {
        loanMapper.deleteById(id);
    }

    public List<Loan> overdue() {
        return loanMapper.findOverdue(LocalDate.now());
    }
}
