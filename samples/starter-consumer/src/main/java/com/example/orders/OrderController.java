package com.example.orders;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Knows nothing about rate limiting. */
@RestController
class OrderController {

    @GetMapping("/api/orders")
    List<String> orders() {
        return List.of("order-1", "order-2");
    }

    @GetMapping("/about")
    String about() {
        return "Orders, not rate limited";
    }
}
