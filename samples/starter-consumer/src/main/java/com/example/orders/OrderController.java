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

    /** Expensive: a stricter rate-limit policy suits it (see docs/STARTER.md). */
    @GetMapping("/api/orders/export")
    String export() {
        return "id,total\norder-1,10\norder-2,20\n";
    }

    @GetMapping("/about")
    String about() {
        return "Orders, not rate limited";
    }
}
