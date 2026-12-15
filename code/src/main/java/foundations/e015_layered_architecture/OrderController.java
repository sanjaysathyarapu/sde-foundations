package foundations.e015_layered_architecture;

/** Presentation layer: translates HTTP to a service call and the outcome back to HTTP. No rules. */
public final class OrderController {
    public record Response(int status, String body) {}

    private final OrderService service;

    public OrderController(OrderService service) { this.service = service; }

    /** POST /orders/{id}/cancel. userId is null when authentication found no valid session. */
    public Response cancel(String orderId, String userId) {
        if (userId == null) return new Response(401, "log in first");
        if (!orderId.matches("ord-[0-9]{1,18}")) return new Response(400, "malformed order id");
        try {
            service.cancel(orderId, userId);
            return new Response(204, "");
        } catch (OrderService.OrderNotFound e) {
            return new Response(404, "no such order");
        } catch (OrderService.NotCancellable e) {
            return new Response(409, "order can no longer be cancelled");
        }
    }
}
