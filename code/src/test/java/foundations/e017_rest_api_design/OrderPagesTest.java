package foundations.e017_rest_api_design;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import foundations.e017_rest_api_design.OrderPages.Order;
import foundations.e017_rest_api_design.OrderPages.Page;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class OrderPagesTest {

    /** Orders 1..n, where a higher id is newer. */
    private static List<Order> table(int n) {
        List<Order> rows = new ArrayList<>();
        for (int i = 1; i <= n; i++) rows.add(new Order(i, 1000 + i));
        return rows;
    }

    private static List<Long> ids(List<Order> orders) {
        return orders.stream().map(Order::id).toList();
    }

    @Test
    void offsetRepeatsARowWhenOneIsInsertedBetweenPages() {
        List<Order> table = table(4);
        assertEquals(List.of(4L, 3L), ids(OrderPages.byOffset(table, 2, 0)));
        table.add(new Order(5, 1005));
        assertEquals(List.of(3L, 2L), ids(OrderPages.byOffset(table, 2, 2))); // 3 again
    }

    @Test
    void offsetSkipsARowWhenOneIsDeletedBetweenPages() {
        List<Order> table = table(4);
        assertEquals(List.of(4L, 3L), ids(OrderPages.byOffset(table, 2, 0)));
        table.removeIf(o -> o.id() == 4);
        assertEquals(List.of(1L), ids(OrderPages.byOffset(table, 2, 2))); // 2 is never returned
    }

    @Test
    void cursorKeepsItsPlaceThroughInsertsAndDeletes() {
        List<Order> table = table(4);
        Page first = OrderPages.byCursor(table, 2, null);
        assertEquals(List.of(4L, 3L), ids(first.items()));
        table.add(new Order(5, 1005));
        table.removeIf(o -> o.id() == 3); // even the row the cursor points at may disappear
        Page second = OrderPages.byCursor(table, 2, first.nextCursor());
        assertEquals(List.of(2L, 1L), ids(second.items()));
        assertNull(second.nextCursor()); // exactly full, but nothing follows
    }

    @Test
    void rowsWithTheSameTimestampAreNeitherSkippedNorRepeated() {
        List<Order> table = List.of(new Order(1, 1000), new Order(2, 1000), new Order(3, 1000));
        Page first = OrderPages.byCursor(table, 2, null);
        Page second = OrderPages.byCursor(table, 2, first.nextCursor());
        assertEquals(List.of(3L, 2L), ids(first.items()));
        assertEquals(List.of(1L), ids(second.items()));
    }

    @Test
    void clientInputIsBoundedAndChecked() {
        assertEquals(OrderPages.MAX_LIMIT, OrderPages.byCursor(table(150), 1_000_000, null).items().size());
        assertThrows(OrderPages.InvalidCursor.class, () -> OrderPages.byCursor(table(3), 2, "not a cursor!"));
        assertThrows(OrderPages.InvalidCursor.class, () -> OrderPages.byCursor(table(3), 2, "YWJj")); // "abc"
    }
}
