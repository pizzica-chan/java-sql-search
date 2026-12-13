package sample.shop.web;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.shop.domain.Product;
import sample.shop.service.CatalogService;

/** 商品の検索の API。ProductController と同じ products を、別のサービスから読む */
@RestController
@RequestMapping("/catalog")
public class CatalogController {

    private final CatalogService catalogService;

    public CatalogController(CatalogService catalogService) {
        this.catalogService = catalogService;
    }

    @GetMapping("/search")
    public List<Product> search(@RequestParam String q) {
        return catalogService.search(q);
    }

    @GetMapping("/{id}")
    public Map<String, Object> withStock(@PathVariable long id) {
        return catalogService.withStock(id);
    }
}
