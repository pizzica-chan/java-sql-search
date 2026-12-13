package sample.member.dao;

import java.util.List;
import java.util.Map;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.stereotype.Repository;
import sample.member.domain.Member;

/** mapper のインターフェースを使わず、SqlSession に文の id を文字列で渡す DAO。文の id の渡し方を変えてある */
@Repository
public class MemberDao {

    private static final String NS = "sample.member.mapper.MemberMapper.";
    private static final String UPDATE_STATUS = NS + "updateStatus";

    private final SqlSessionTemplate sqlSession;

    public MemberDao(SqlSessionTemplate sqlSession) {
        this.sqlSession = sqlSession;
    }

    /** 文字列のリテラル */
    public Member findById(long id) {
        return sqlSession.selectOne("sample.member.mapper.MemberMapper.findById", id);
    }

    /** 定数と文字列のリテラルを + でつなぐ */
    public List<Map<String, Object>> countBy() {
        return sqlSession.selectList(NS + "countBy", Map.of("groupColumn", "status"));
    }

    /** 定数 */
    public int changeStatus(List<Long> ids, String status) {
        return sqlSession.update(UPDATE_STATUS, Map.of("ids", ids, "status", status));
    }

    /** 1 回だけ値を入れるローカル変数 */
    public int suspend(List<Long> ids) {
        String statement = NS + "updateStatus";
        return sqlSession.update(statement, Map.of("ids", ids, "status", "SUSPENDED"));
    }
}
