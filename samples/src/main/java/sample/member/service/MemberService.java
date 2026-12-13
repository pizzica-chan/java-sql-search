package sample.member.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import sample.member.domain.Address;
import sample.member.domain.Member;
import sample.member.domain.MemberCondition;
import sample.member.mapper.MemberMapper;

/** mapper をコンストラクタで受け取り、Entity や Map を組み立てて渡すサービス */
@Service
public class MemberService {

    private final MemberMapper memberMapper;

    public MemberService(MemberMapper memberMapper) {
        this.memberMapper = memberMapper;
    }

    /** setter で組み立てた Entity を渡す */
    @Transactional
    public long register(String name, String email, String city) {
        Member member = new Member();
        member.setName(name);
        member.setEmail(email);
        member.setStatus("ACTIVE");
        member.setAddress(new Address(city, null));
        memberMapper.insert(member);
        memberMapper.insertTags(member);
        return member.getId();
    }

    /** builder で組み立てた Entity を、変数に入れずにそのまま渡す */
    public void registerWithBuilder(String name) {
        memberMapper.insert(Member.builder()
                .name(name)
                .status("ACTIVE")
                .build());
    }

    public void changeEmail(long id, String email) {
        Member member = new Member();
        member.setId(id);
        member.setEmail(email);
        this.memberMapper.update(member);
    }

    /** 並べ替えの列を setter で入れた検索の条件の Entity */
    public List<Member> search(String name) {
        MemberCondition cond = new MemberCondition();
        cond.setName(name);
        cond.setSortColumn("name");
        return memberMapper.search(cond);
    }

    /**
     * if の中でだけ並べ替えの列を入れる Entity。${sortColumn} は、入れたときの "email" と、
     * 入れなかったときのフィールドの初期値 "id" の 2 つになる
     */
    public List<Member> searchSorted(String name, boolean byEmail) {
        MemberCondition cond = new MemberCondition();
        cond.setName(name);
        if (byEmail) {
            cond.setSortColumn("email");
        }
        return memberMapper.search(cond);
    }

    /** アノテーションの SQL の文に、setter で組み立てた Entity を渡す */
    public void changeContact(long id, String email) {
        Member member = new Member();
        member.setId(id);
        member.setEmail(email);
        member.setStatus("ACTIVE");
        memberMapper.updateContact(member);
    }

    /** HashMap に put した Map */
    public List<Member> searchByMap(String name, String city) {
        Map<String, Object> params = new HashMap<>();
        params.put("name", name);
        params.put("city", city);
        params.put("orderBy", "created_at DESC");
        return memberMapper.searchByMap(params);
    }

    /** Map.of で作った Map を、変数に入れずにそのまま渡す */
    public List<Member> searchNewest() {
        return memberMapper.searchByMap(Map.of("orderBy", "created_at DESC"));
    }
}
