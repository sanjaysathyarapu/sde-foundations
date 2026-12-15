package foundations.e015_layered_architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import foundations.e015_layered_architecture.OrderService.Order;
import foundations.e015_layered_architecture.OrderService.Status;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class LayersTest {

    /** In-memory data-access layer. The service can't tell it from a database-backed one. */
    private static final class FakeStore
            implements OrderService.Orders, OrderService.Stock, OrderService.Transactions {
        Map<String, Order> orders = new HashMap<>();
        Map<String, Integer> stock = new HashMap<>();
        boolean stockFails;
        Runnable afterRead = () -> {}; // lets a test change a row between the read and the write

        @Override public Optional<Order> findOwned(String id, String ownerId) {
            Optional<Order> found = Optional.ofNullable(orders.get(id)).filter(o -> o.ownerId().equals(ownerId));
            afterRead.run();
            return found;
        }

        @Override public boolean changeStatus(String id, Status from, Status to) {
            Order o = orders.get(id);
            if (o == null || o.status() != from) return false;
            put(id, o.ownerId(), to);
            return true;
        }

        @Override public void add(String sku, int quantity) {
            if (stockFails) throw new IllegalStateException("stock table unavailable");
            stock.merge(sku, quantity, Integer::sum);
        }

        @Override public <T> T inTransaction(Supplier<T> work) {
            Map<String, Order> ordersBefore = new HashMap<>(orders);
            Map<String, Integer> stockBefore = new HashMap<>(stock);
            try {
                return work.get();
            } catch (RuntimeException e) {
                orders = ordersBefore; // roll back both tables, as a database would
                stock = stockBefore;
                throw e;
            }
        }

        void put(String id, String ownerId, Status status) {
            orders.put(id, new Order(id, ownerId, "mug", 2, status));
        }
    }

    private final FakeStore store = new FakeStore();
    private final OrderService service = new OrderService(store, store, store);
    private final OrderController controller = new OrderController(service);

    @Test
    void controllerTranslatesEachOutcomeToAStatusCode() {
        store.put("ord-1", "ada", Status.PLACED);
        store.put("ord-2", "ada", Status.SHIPPED);
        assertEquals(204, controller.cancel("ord-1", "ada").status());
        assertEquals(409, controller.cancel("ord-2", "ada").status());
        assertEquals(404, controller.cancel("ord-2", "bob").status()); // not Bob's: same as missing
        assertEquals(400, controller.cancel("42; drop", "ada").status());
        assertEquals(401, controller.cancel("ord-1", null).status());
    }

    @Test
    void ruleHoldsForACallerThatHasNoHttp() {
        store.put("ord-2", "ada", Status.SHIPPED);
        // A batch job or message consumer calls the service directly and can't skip the rule.
        assertThrows(OrderService.NotCancellable.class, () -> service.cancel("ord-2", "ada"));
        assertEquals(Map.of(), store.stock);
    }

    @Test
    void bothWritesRollBackWhenTheSecondFails() {
        store.put("ord-1", "ada", Status.PLACED);
        store.stockFails = true;
        assertThrows(IllegalStateException.class, () -> service.cancel("ord-1", "ada"));
        assertEquals(Status.PLACED, store.orders.get("ord-1").status());
    }

    @Test
    void cancellingTwiceRestocksOnce() {
        store.put("ord-1", "ada", Status.PLACED);
        service.cancel("ord-1", "ada");
        service.cancel("ord-1", "ada");
        assertEquals(2, store.stock.get("mug"));
    }

    @Test
    void orderShippedBetweenReadAndWriteIsNotCancelled() {
        store.put("ord-1", "ada", Status.PLACED);
        store.afterRead = () -> store.put("ord-1", "ada", Status.SHIPPED);
        assertEquals(409, controller.cancel("ord-1", "ada").status());
        assertEquals(Map.of(), store.stock);
    }
}
