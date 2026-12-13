package sample;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** 呼び出し元と影響範囲の確認用。API から mapper の文までの経路を作る。 */
@RestController
public class UserController {

    private final StarMapper starMapper;
    private final DerivedMapper derivedMapper;

    public UserController(StarMapper starMapper, DerivedMapper derivedMapper) {
        this.starMapper = starMapper;
        this.derivedMapper = derivedMapper;
    }

    @GetMapping("/users/{id}")
    public Map<String, Object> get(@PathVariable long id) {
        return starMapper.findAll(id);
    }

    @GetMapping("/users/totals")
    public List<Map<String, Object>> totals() {
        return derivedMapper.userTotals();
    }

    @PostMapping("/users/backup")
    public int backup() {
        return starMapper.copyUsers();
    }
}
