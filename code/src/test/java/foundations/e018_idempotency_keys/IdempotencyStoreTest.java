package foundations.e018_idempotency_keys;

import static org.junit.jupiter.api.Assertions.assertEquals;

import foundations.e018_idempotency_keys.IdempotencyStore.NoEffect;
import foundations.e018_idempotency_keys.IdempotencyStore.Response;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class IdempotencyStoreTest {

    private final IdempotencyStore store = new IdempotencyStore();
    private final AtomicInteger charges = new AtomicInteger();

    /** The unsafe operation under test: every execution is one more charge. */
    private Supplier<Response> charge() {
        return () -> new Response(201, "payment " + charges.incrementAndGet());
    }

    @Test
    void aRetryReplaysTheFirstResponseWithoutChargingAgain() {
        Response first = store.handle("acct_1", "k1", "POST /payments amount=10", charge());
        Response retry = store.handle("acct_1", "k1", "POST /payments amount=10", charge());
        assertEquals(new Response(201, "payment 1"), first);
        assertEquals(first, retry);
        assertEquals(1, charges.get());
    }

    @Test
    void aNewKeyIsANewIntentEvenWithAnIdenticalBody() {
        store.handle("acct_1", "k1", "POST /payments amount=10", charge());
        store.handle("acct_1", "k2", "POST /payments amount=10", charge());
        assertEquals(2, charges.get()); // two deliberate payments of the same amount
    }

    @Test
    void theSameKeyWithADifferentRequestIsRejected() {
        store.handle("acct_1", "k1", "POST /payments amount=10", charge());
        Response reused = store.handle("acct_1", "k1", "POST /payments amount=99", charge());
        assertEquals(422, reused.status());
        assertEquals(1, charges.get());
    }

    @Test
    void keysAreScopedPerAccount() {
        store.handle("acct_1", "k1", "POST /payments amount=10", charge());
        Response other = store.handle("acct_2", "k1", "POST /payments amount=10", charge());
        assertEquals("payment 2", other.body()); // not acct_1's stored response
    }

    @Test
    void aRetryWhileTheFirstRequestRunsGets409() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread first = new Thread(() -> store.handle("acct_1", "k1", "f", () -> {
            started.countDown();
            await(release); // the first request is slow, so the client times out and retries
            return charge().get();
        }));
        first.start();
        started.await();
        assertEquals(409, store.handle("acct_1", "k1", "f", charge()).status());
        release.countDown();
        first.join();
        assertEquals(new Response(201, "payment 1"), store.handle("acct_1", "k1", "f", charge()));
        assertEquals(1, charges.get());
    }

    @Test
    void aRejectionWithNoEffectReleasesTheKey() {
        Response rejected = store.handle("acct_1", "k1", "f", () -> {
            throw new NoEffect(new Response(400, "amount must be positive"));
        });
        assertEquals(400, rejected.status());
        assertEquals(201, store.handle("acct_1", "k1", "f", charge()).status());
    }

    @Test
    void anUnknownFailureIsRecordedSoItIsNotRunTwice() {
        Response failed = store.handle("acct_1", "k1", "f", () -> {
            charges.incrementAndGet(); // the charge went through...
            throw new IllegalStateException("...but the process failed before responding");
        });
        assertEquals(500, failed.status());
        assertEquals(failed, store.handle("acct_1", "k1", "f", charge()));
        assertEquals(1, charges.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
