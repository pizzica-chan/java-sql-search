package sample.shop.web;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import sample.shop.domain.Product;
import sample.shop.service.ProductService;

/** Controller → Service（インターフェース）→ Repository（インターフェース、2 段）→ mapper */
@RestController
@RequestMapping("/products")
public class ProductController {

    private final ProductService productService;

    public ProductController(ProductService productService) {
        this.productService = productService;
    }

    @GetMapping("/{id}")
    public Product get(@PathVariable long id) {
        return productService.find(id);
    }

    @GetMapping
    public List<Product> list() {
        return productService.list();
    }

    @PutMapping("/{id}/price")
    public void changePrice(@PathVariable long id, @RequestParam int price) {
        productService.changePrice(id, price);
    }
}
