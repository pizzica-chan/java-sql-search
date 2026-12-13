package sample.member.service;

import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import sample.member.domain.Address;
import sample.member.domain.Member;
import sample.member.domain.MemberCondition;
import sample.member.mapper.MemberMapper;

/** mapper をフィールドに @Autowired で受け取り、ラムダやメソッド参照から呼ぶサービス */
@Service
public class MemberQueryService {

    @Autowired
    private MemberMapper memberMapper;

    public Member find(long id) {
        return memberMapper.findById(id);
    }

    public List<Member> findAll(List<Long> ids) {
        return ids.stream().map(memberMapper::findById).toList();
    }

    public List<Member> searchIfPresent(Optional<MemberCondition> cond) {
        return cond.map(memberMapper::search).orElse(List.of());
    }

    /** Provider で SQL を組み立てる文に、住所だけを入れた Entity を渡す */
    public List<Member> searchByCity(String city) {
        MemberCondition cond = new MemberCondition();
        cond.setAddress(new Address(city, null));
        return memberMapper.searchByProvider(cond);
    }

    /** @Param を付けた引数に Entity を渡す */
    public List<Member> page(MemberCondition cond, int limit) {
        cond.setSortColumn("email");
        return memberMapper.searchPage(cond, limit);
    }
}
