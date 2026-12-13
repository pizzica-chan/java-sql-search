package sample.member.dao;

import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Repository;
import sample.member.domain.Member;

/**
 * namespace を省いた文の id で呼ぶ DAO。MyBatis は、どの namespace でも id が 1 つしか無ければ、id だけで文を探す。
 * このファイルには mapper の名前が出てこない
 */
@Repository
public class MemberArchiveDao {

    private final SqlSession sqlSession;

    public MemberArchiveDao(SqlSession sqlSession) {
        this.sqlSession = sqlSession;
    }

    public List<Member> findDormant() {
        return sqlSession.selectList("findDormant");
    }

    public int purge(LocalDate before) {
        return sqlSession.delete("purgeWithdrawn", before);
    }
}
