package foundations.e017_rest_api_design;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;

/** Two ways to page through orders, newest first. The list stands in for a database table. */
public final class OrderPages {
    public record Order(long id, long createdAt) {}

    /** nextCursor is null on the last page. That is the only end-of-list signal. */
    public record Page(List<Order> items, String nextCursor) {}

    public static final class InvalidCursor extends RuntimeException {}

    static final int MAX_LIMIT = 100;

    // createdAt alone can tie. The unique id makes the order total, so every row has one position.
    private static final Comparator<Order> NEWEST_FIRST =
            Comparator.comparingLong(Order::createdAt).thenComparingLong(Order::id).reversed();

    /** ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ? */
    public static List<Order> byOffset(List<Order> table, int limit, int offset) {
        return table.stream().sorted(NEWEST_FIRST).skip(offset).limit(limit).toList();
    }

    /** WHERE (created_at, id) < (?, ?) ORDER BY created_at DESC, id DESC LIMIT ? + 1 */
    public static Page byCursor(List<Order> table, int requestedLimit, String cursor) {
        int limit = Math.clamp(requestedLimit, 1, MAX_LIMIT); // the client doesn't get to choose our memory use
        Order last = cursor == null ? null : decode(cursor);
        List<Order> rows = table.stream()
                .sorted(NEWEST_FIRST)
                .filter(o -> last == null || NEWEST_FIRST.compare(o, last) > 0) // strictly after the last row sent
                .limit(limit + 1) // one extra row answers "is there more?" without a COUNT
                .toList();
        if (rows.size() <= limit) return new Page(rows, null);
        List<Order> items = rows.subList(0, limit);
        return new Page(items, encode(items.getLast()));
    }

    // URL-safe Base64 keeps the cursor intact in a query string. It is encoding, not protection.
    private static String encode(Order o) {
        byte[] raw = (o.createdAt() + ":" + o.id()).getBytes(StandardCharsets.UTF_8);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static Order decode(String cursor) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split(":", -1);
            if (parts.length != 2) throw new InvalidCursor();
            return new Order(Long.parseLong(parts[1]), Long.parseLong(parts[0]));
        } catch (IllegalArgumentException e) { // bad Base64 or bad number: client input, so a 400 and not a 500
            throw new InvalidCursor();
        }
    }

    private OrderPages() {}
}
