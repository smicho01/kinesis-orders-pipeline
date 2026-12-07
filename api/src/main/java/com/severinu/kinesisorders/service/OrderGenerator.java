package com.severinu.kinesisorders.service;

import com.severinu.kinesisorders.api.OrderRequest;
import com.severinu.kinesisorders.model.OrderEvent;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;

/**
 * Generates random but plausible orders, so the stream has enough data for the
 * Lambda consumer, Firehose and Athena queries.
 *
 * <p>Orders are built as {@link OrderRequest}s and converted with
 * {@link OrderEvent#from(OrderRequest)}, so generated events go through exactly
 * the same creation logic as real ones. Roughly one in twenty is a bulk order
 * with a total above 500, which the Lambda consumer will flag.
 */
@Component
public class OrderGenerator {

    private record CatalogItem(String product, String category, BigDecimal price) {
    }

    private static final List<CatalogItem> CATALOG = List.of(
            new CatalogItem("Mechanical Keyboard", "electronics", new BigDecimal("89.99")),
            new CatalogItem("Wireless Mouse", "electronics", new BigDecimal("24.50")),
            new CatalogItem("4K Monitor", "electronics", new BigDecimal("329.00")),
            new CatalogItem("Chef Knife", "kitchen", new BigDecimal("59.90")),
            new CatalogItem("Cast Iron Pan", "kitchen", new BigDecimal("42.00")),
            new CatalogItem("Espresso Beans 1kg", "grocery", new BigDecimal("18.75")),
            new CatalogItem("Olive Oil 1l", "grocery", new BigDecimal("11.20")),
            new CatalogItem("Running Shoes", "sport", new BigDecimal("99.00")),
            new CatalogItem("Yoga Mat", "sport", new BigDecimal("29.99")),
            new CatalogItem("Java Concurrency Book", "books", new BigDecimal("39.95"))
    );

    private static final List<String> COUNTRIES = List.of("GB", "PL", "DE", "FR", "ES", "IE");
    private static final int CUSTOMER_COUNT = 50;

    public List<OrderEvent> generate(int count) {
        return IntStream.range(0, count)
                .mapToObj(i -> OrderEvent.from(randomRequest()))
                .toList();
    }

    private OrderRequest randomRequest() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        CatalogItem item = CATALOG.get(random.nextInt(CATALOG.size()));
        boolean bulkOrder = random.nextInt(20) == 0;
        int quantity = bulkOrder ? random.nextInt(10, 30) : random.nextInt(1, 4);

        return new OrderRequest(
                "customer-%03d".formatted(random.nextInt(1, CUSTOMER_COUNT + 1)),
                item.product(),
                item.category(),
                quantity,
                item.price(),
                COUNTRIES.get(random.nextInt(COUNTRIES.size()))
        );
    }
}