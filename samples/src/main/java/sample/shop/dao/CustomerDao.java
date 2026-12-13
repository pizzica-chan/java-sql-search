package sample.shop.dao;

import java.util.List;
import java.util.Map;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.stereotype.Repository;
import sample.shop.domain.Customer;

/** mapper のインターフェースを使わず、SqlSession に文の id を文字列で渡す DAO */
@Repository
public class CustomerDao {

    private static final String NS = "sample.shop.mapper.CustomerMapper.";

    private final SqlSessionTemplate sqlSession;

    public CustomerDao(SqlSessionTemplate sqlSession) {
        this.sqlSession = sqlSession;
    }

    public Customer findById(long id) {
        return sqlSession.selectOne("sample.shop.mapper.CustomerMapper.findById", id);
    }

    public int updateGrade(long id, String grade) {
        return sqlSession.update(NS + "updateGrade", Map.of("id", id, "grade", grade));
    }

    public List<Customer> findByGrade(String grade) {
        return sqlSession.selectList(NS + "findByGrade", grade);
    }

    public List<Map<String, Object>> findWithOrderCount() {
        return sqlSession.selectList(NS + "findWithOrderCount");
    }

    public int deleteWithoutOrders() {
        return sqlSession.delete(NS + "deleteWithoutOrders");
    }
}
