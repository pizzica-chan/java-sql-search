package sample.shop.web;

import java.util.List;
import sample.shop.domain.OrderLine;

/** 注文の API で受け取る値 */
public record OrderRequest(long customerId, List<OrderLine> lines) {
}
