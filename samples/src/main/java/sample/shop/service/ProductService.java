package sample.shop.service;

import java.util.List;
import sample.shop.domain.Product;

/** 商品のサービス。Controller はこのインターフェースの型で受け取る */
public interface ProductService {

    Product find(long id);

    List<Product> list();

    void changePrice(long id, int price);
}
