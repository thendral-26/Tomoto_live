package live.tomato;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class Payments {
    private static final Pattern SIGNATURE = Pattern.compile("t=(\\d{1,12}),v1=([0-9a-f]{64})");
    private final JdbcTemplate db;
    private final ObjectMapper json;
    @Value("${app.webhook-secret}") String secret;

    Payments(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @PostMapping("/api/payments/webhook")
    @Transactional
    public Map<String, Object> webhook(@RequestHeader(value = "X-Signature", defaultValue = "") String header, @RequestBody byte[] raw)
            throws GeneralSecurityException, IOException {
        var m = SIGNATURE.matcher(header);
        if (!m.matches()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Bad signature header");
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((m.group(1) + ".").getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(mac.doFinal(raw), HexFormat.of().parseHex(m.group(2))))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Signature mismatch");
        if (Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(m.group(1))) > 300)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Timestamp too old");

        var event = json.readTree(raw);
        String id = event.path("id").asText("");
        if (id.isBlank() || !event.path("type").asText().equals("payment.succeeded"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported event");
        if (db.update("INSERT INTO webhook_events(id) VALUES(?) ON CONFLICT DO NOTHING", id) == 0)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Event already processed");
        var data = event.path("data");
        var total = db.queryForList("SELECT total FROM orders WHERE id=? FOR UPDATE", BigDecimal.class, data.path("order_id").asLong());
        if (total.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        if (!data.path("amount").isNumber() || total.get(0).compareTo(data.path("amount").decimalValue()) != 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Amount does not match order total");
        db.update("UPDATE orders SET paid=TRUE WHERE id=?", data.path("order_id").asLong());
        return Map.of("ok", true);
    }
}
