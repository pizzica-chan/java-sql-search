package sample.library.domain;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDate;

/**
 * 貸し出し。MyBatis-Plus のエンティティ。列の名前を書かないフィールドは、dueOn なら due_on の列になる。
 * deleted は論理削除の列なので、削除するメソッドは deleted を更新する UPDATE になる
 */
@TableName("loans")
public class Loan {

    @TableId("loan_id")
    private Long id;

    private Long bookId;

    @TableField("member_code")
    private String member;

    private LocalDate dueOn;

    @TableLogic
    private Integer deleted;

    public Long getId() {
        return id;
    }

    public void setDueOn(LocalDate dueOn) {
        this.dueOn = dueOn;
    }
}
