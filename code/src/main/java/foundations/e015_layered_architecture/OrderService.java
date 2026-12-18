package foundations.e015_layered_architecture;

import java.util.Optional;
import java.util.function.Supplier;

/** Business layer: decides whether an order may be cancelled. Knows nothing about HTTP or SQL. */
public final class OrderService {
    public enum Status { PLACED, SHIPPED, CANCELLED }
    public record Order(String id, String ownerId, String sku, int quantity, Status status) {}

    // Failures are named in business terms. Each caller decides what they mean in its own protocol.
    public static final class OrderNotFound extends RuntimeException {}
    public static final class NotCancellable extends RuntimeException {}

    // The service declares what it needs from storage; the data-access layer implements it.
    public interface Orders {
        Optional<Order> findOwned(String orderId, String ownerId);
        /** Atomic: changes the row only if its status is still {@code from}. False if it wasn't. */
        boolean changeStatus(String orderId, Status from, Status to);
    }
    public interface Stock { void add(String sku, int quantity); }
    public interface Transactions { <T> T inTransaction(Supplier<T> work); }

    private final Orders orders;
    private final Stock stock;
    private final Transactions tx;

    public OrderService(Orders orders, Stock stock, Transactions tx) {
        this.orders = orders;
        this.stock = stock;
        this.tx = tx;
    }

    public void cancel(String orderId, String userId) {
        // The boundary is here because only this layer knows the two writes are one operation.
        tx.inTransaction(() -> {
            Order order = orders.findOwned(orderId, userId).orElseThrow(OrderNotFound::new);
            if (order.status() == Status.CANCELLED) return null; // a repeat must not restock twice
            // The read can be stale by now, so the write re-checks the status and reports if it lost.
            if (order.status() != Status.PLACED
                    || !orders.changeStatus(orderId, Status.PLACED, Status.CANCELLED)) {
                throw new NotCancellable();
            }
            stock.add(order.sku(), order.quantity());
            return null;
        });
    }
}
