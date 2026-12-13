package sample.member.web;

import java.util.List;
import java.util.Optional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.member.dao.MemberArchiveDao;
import sample.member.dao.MemberDao;
import sample.member.domain.Member;
import sample.member.domain.MemberCondition;
import sample.member.service.MemberQueryService;
import sample.member.service.MemberService;

@RestController
@RequestMapping("/members")
public class MemberController {

    private final MemberService memberService;
    private final MemberQueryService queryService;
    private final MemberDao memberDao;
    private final MemberArchiveDao archiveDao;

    public MemberController(MemberService memberService, MemberQueryService queryService, MemberDao memberDao,
                            MemberArchiveDao archiveDao) {
        this.memberService = memberService;
        this.queryService = queryService;
        this.memberDao = memberDao;
        this.archiveDao = archiveDao;
    }

    @GetMapping("/{id}")
    public Member find(@PathVariable long id) {
        return queryService.find(id);
    }

    @PostMapping
    public long register(@RequestBody Member member) {
        return memberService.register(member.getName(), member.getEmail(), null);
    }

    @PutMapping("/{id}/email")
    public void changeEmail(@PathVariable long id, @RequestParam String email) {
        memberService.changeEmail(id, email);
    }

    @GetMapping
    public List<Member> search(@RequestParam(required = false) String name) {
        return memberService.search(name);
    }

    @GetMapping("/sorted")
    public List<Member> searchSorted(@RequestParam String name, @RequestParam boolean byEmail) {
        return memberService.searchSorted(name, byEmail);
    }

    @PutMapping("/{id}/contact")
    public void changeContact(@PathVariable long id, @RequestParam String email) {
        memberService.changeContact(id, email);
    }

    @GetMapping("/by-city")
    public List<Member> searchByCity(@RequestParam String city) {
        return queryService.searchByCity(city);
    }

    @GetMapping("/by-map")
    public List<Member> searchByMap(@RequestParam String name, @RequestParam String city) {
        return memberService.searchByMap(name, city);
    }

    @GetMapping("/page")
    public List<Member> page(MemberCondition cond) {
        return queryService.page(cond, 20);
    }

    @GetMapping("/stats")
    public Object stats() {
        return memberDao.countBy();
    }

    @GetMapping("/dormant")
    public List<Member> dormant() {
        return archiveDao.findDormant();
    }

    @PostMapping("/optional-search")
    public List<Member> optionalSearch(@RequestBody(required = false) MemberCondition cond) {
        return queryService.searchIfPresent(Optional.ofNullable(cond));
    }
}
