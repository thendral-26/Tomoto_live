package live.tomato;

import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class Errors {
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    void disconnected() {}

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> handle(Exception e) {
        HttpStatusCode status = e instanceof ErrorResponse r ? r.getStatusCode()
            : e instanceof HttpMessageNotReadableException || e instanceof MethodArgumentTypeMismatchException
                ? HttpStatus.BAD_REQUEST : HttpStatus.INTERNAL_SERVER_ERROR;
        String message = e instanceof ResponseStatusException r ? r.getReason() : HttpStatus.valueOf(status.value()).getReasonPhrase();
        if (status.is5xxServerError()) LoggerFactory.getLogger(Errors.class).error("Unhandled error", e);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("error", Map.of("code", status.value(), "message", message)));
    }
}
