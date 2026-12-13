package sample.member.batch;

import java.util.List;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import sample.member.domain.Member;
import sample.member.mapper.MemberMapper;

/** SqlSessionFactory から SqlSession を開き、getMapper した mapper を呼ぶ定期実行の処理 */
@Component
public class MemberImportJob {

    private final SqlSessionFactory factory;

    public MemberImportJob(SqlSessionFactory factory) {
        this.factory = factory;
    }

    @Scheduled(cron = "0 30 2 * * *")
    public void run() {
        importAll(List.of());
    }

    /** try-with-resources で開いた SqlSession の getMapper を、変数に入れずに呼ぶ */
    public void importAll(List<Member> members) {
        try (SqlSession session = factory.openSession(ExecutorType.BATCH)) {
            session.getMapper(MemberMapper.class).insertAll(members);
            session.commit();
        }
    }

    /** getMapper した mapper を var の変数に入れて呼ぶ */
    public void importOne(Member member) {
        try (SqlSession session = factory.openSession()) {
            var mapper = session.getMapper(MemberMapper.class);
            mapper.insert(member);
            session.commit();
        }
    }
}
