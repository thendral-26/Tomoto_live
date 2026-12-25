package live.tomato;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;

/** Needs local PostgreSQL and Redis (docker compose up db redis). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "app.eval-enabled=true")
class ApiTest {
    @Autowired TestRestTemplate http;

    ResponseEntity<JsonNode> post(String path, JsonNode actor, Object body, String... header) {
        var h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (actor != null) h.setBearerAuth(actor.get("token").asText());
        if (header.length == 2) h.set(header[0], header[1]);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    @Test
    void orderFlowIdempotencyParallelAcceptAndWebhook() throws Exception {
        // a random spot so riders left over from other runs are out of radius
        double lat = ThreadLocalRandom.current().nextDouble(-60, 60), lng = ThreadLocalRandom.current().nextDouble(-170, 170);
        var actors = post("/api/eval/actors", null, Map.of("riders", 1, "restaurants", 1, "customers", 1,
            "near", Map.of("lat", lat, "lng", lng), "rider_capacity", 1)).getBody();
        JsonNode rider = actors.at("/riders/0"), shop = actors.at("/restaurants/0"), customer = actors.at("/customers/0");
        var order = Map.of("restaurant_id", shop.get("id").asLong(), "items", List.of(Map.of("price", 100, "qty", 2)));

        String key = UUID.randomUUID().toString();
        long id = post("/api/orders", customer, order, "Idempotency-Key", key).getBody().get("id").asLong();
        assertEquals(id, post("/api/orders", customer, order, "Idempotency-Key", key).getBody().get("id").asLong());

        String status = "/api/orders/" + id + "/status";
        assertEquals(409, post(status, shop, Map.of("status", "DELIVERED")).getStatusCode().value());
        String riderPath = "/api/riders/" + rider.get("id").asLong();
        post(riderPath + "/location", rider, Map.of("lat", lat, "lng", lng));
        post(status, shop, Map.of("status", "ACCEPTED"));
        post(status, shop, Map.of("status", "READY"));

        var h = new HttpHeaders();
        h.setBearerAuth(rider.get("token").asText());
        JsonNode offers = null;
        for (int i = 0; i < 50; i++, Thread.sleep(100)) {
            offers = http.exchange(riderPath + "/offers", HttpMethod.GET, new HttpEntity<>(h), JsonNode.class).getBody().get("offers");
            if (!offers.isEmpty()) break;
        }
        String accept = riderPath + "/offers/" + offers.get(0).get("offer_id").asLong() + "/accept";
        var pool = Executors.newFixedThreadPool(8);
        var calls = pool.invokeAll(Collections.nCopies(8, (Callable<Integer>) () -> post(accept, rider, null).getStatusCode().value()));
        for (var c : calls) assertEquals(200, c.get()); // retries are safe and load goes up only once
        pool.shutdown();

        String event = "{\"id\":\"" + UUID.randomUUID() + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":" + id + ",\"amount\":200}}";
        long now = System.currentTimeMillis() / 1000;
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("whsec_aiopen_r2_test".getBytes(), "HmacSHA256"));
        String signature = "t=" + now + ",v1=" + HexFormat.of().formatHex(mac.doFinal((now + "." + event).getBytes()));
        String hook = "/api/payments/webhook";
        assertEquals(401, post(hook, null, event, "X-Signature", "t=" + now + ",v1=" + "0".repeat(64)).getStatusCode().value());
        assertEquals(200, post(hook, null, event, "X-Signature", signature).getStatusCode().value());
        assertEquals(409, post(hook, null, event, "X-Signature", signature).getStatusCode().value());
    }
}
