package foundations.e019_error_handling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import foundations.e019_error_handling.ErrorMapper.Conflict;
import foundations.e019_error_handling.ErrorMapper.DomainException;
import foundations.e019_error_handling.ErrorMapper.Invalid;
import foundations.e019_error_handling.ErrorMapper.NotFound;
import foundations.e019_error_handling.ErrorMapper.Problem;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ErrorMapperTest {

    @Test
    void aMissingResourceBecomes404WithAStableType() {
        Problem p = ErrorMapper.toProblem(new DomainException(new NotFound("order", "41")), "req-1");
        assertEquals(404, p.status());
        assertEquals("https://example.com/problems/not-found", p.type()); // what clients branch on
        assertEquals("order 41 does not exist", p.detail());
    }

    @Test
    void aStateConflictBecomes409() {
        Problem p = ErrorMapper.toProblem(new DomainException(new Conflict("order 41 is already shipped")), "req-2");
        assertEquals(409, p.status());
        assertEquals("order 41 is already shipped", p.detail());
    }

    @Test
    void everyInvalidFieldIsReportedAtOnce() {
        Map<String, String> fields = Map.of("email", "must be an email address", "quantity", "must be at least 1");
        Problem p = ErrorMapper.toProblem(new DomainException(new Invalid(fields)), "req-3");
        assertEquals(422, p.status());
        assertEquals(fields, p.extensions().get("errors")); // the client can fix both in one round trip
    }

    @Test
    void anUnexpectedExceptionLeaksNothingButTheRequestId() {
        var bug = new IllegalStateException("relation \"orders\" does not exist at /srv/app/db/OrderRepo.java:88");
        Problem p = ErrorMapper.toProblem(bug, "req-4");
        assertEquals(500, p.status());
        assertEquals("about:blank", p.type());
        assertEquals(Map.of("requestId", "req-4"), p.extensions());
        assertFalse(p.toString().contains("orders"));
        assertFalse(p.toString().contains("IllegalStateException"));
    }
}
