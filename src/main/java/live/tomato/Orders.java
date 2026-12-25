package live.tomato;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/orders")
class Orders {
    static final Map<String, String> NEXT = Map.of("PLACED", "ACCEPTED", "ACCEPTED", "READY", "READY", "PICKED_UP", "PICKED_UP", "DELIVERED");
    record Status(String status) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final StringRedisTemplate redis;
    private final Tracking tracking;

    Orders(JdbcTemplate db, TransactionTemplate tx, StringRedisTemplate redis, Tracking tracking) {
        this.db = db;
        this.tx = tx;
        this.redis = redis;
        this.tracking = tracking;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(@RequestAttribute User user, @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        if (!user.role().equals("customer")) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only customers place orders");
        if (key.isBlank() || key.length() > 200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Bad Idempotency-Key");

        BigDecimal total = BigDecimal.ZERO;
        for (JsonNode item : body.path("items")) {
            BigDecimal price = item.path("price").decimalValue();
            int qty = item.path("qty").asInt(item.path("quantity").asInt(1));
            if (price.signum() < 0 || qty < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Bad item price or quantity");
            total = total.add(price.multiply(BigDecimal.valueOf(qty)));
        }
        if (body.path("items").isEmpty()) total = body.path("total").isNumber() ? body.path("total").decimalValue() : BigDecimal.ZERO;
        if (total.signum() <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "items with price, or a positive total, required");

        var restaurant = db.queryForList("SELECT id,lat,lng FROM users WHERE id=? AND role='restaurant'", body.path("restaurant_id").asLong());
        if (restaurant.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown restaurant_id");
        var drop = body.path("drop");
        double lat = drop.path("lat").asDouble((Double) restaurant.get(0).get("lat"));
        double lng = drop.path("lng").asDouble((Double) restaurant.get(0).get("lng"));

        db.update("INSERT INTO orders(customer_id,restaurant_id,total,drop_lat,drop_lng,idem_key,request_hash) VALUES(?,?,?,?,?,?,?) ON CONFLICT (customer_id,idem_key) DO NOTHING",
            user.id(), restaurant.get(0).get("id"), total, lat, lng, key, body.hashCode());
        var saved = db.queryForMap("SELECT id,request_hash FROM orders WHERE customer_id=? AND idem_key=?", user.id(), key);
        if ((Integer) saved.get("request_hash") != body.hashCode())
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Idempotency-Key reused with a different body");
        return view((Long) saved.get("id"));
    }

    @GetMapping("/{id}")
    Map<String, Object> get(@RequestAttribute User user, @PathVariable long id) {
        var order = view(id);
        boolean allowed = user.role().equals("admin") || Objects.equals(order.get(user.role() + "_id"), user.id());
        if (!allowed) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not your order");
        return order;
    }

    @PostMapping("/{id}/status")
    Map<String, Object> status(@RequestAttribute User user, @PathVariable long id, @RequestBody Status body) {
        String to = body.status();
        tx.executeWithoutResult(t -> {
            var rows = db.queryForList("SELECT * FROM orders WHERE id=? FOR UPDATE", id);
            if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
            var order = rows.get(0);
            String from = (String) order.get("status");
            Long rider = (Long) order.get("rider_id");
            boolean admin = user.role().equals("admin");
            boolean mine = admin || Objects.equals(order.get(user.role() + "_id"), user.id());
            if (!mine) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not your order");

            boolean cancel = "CANCELLED".equals(to);
            boolean legal = cancel ? List.of("PLACED", "ACCEPTED", "READY").contains(from) : to != null && to.equals(NEXT.get(from));
            if (!legal) throw new ResponseStatusException(HttpStatus.CONFLICT, "Illegal transition " + from + " -> " + to);
            boolean permitted = admin || (cancel
                ? user.role().equals("customer") && from.equals("PLACED") || user.role().equals("restaurant") && !from.equals("READY")
                : user.role().equals(List.of("ACCEPTED", "READY").contains(to) ? "restaurant" : "rider"));
            if (!permitted) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Your role cannot do this transition");
            if ("PICKED_UP".equals(to) && rider == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "No rider assigned yet");

            db.update("UPDATE orders SET status=? WHERE id=?", to, id);
            if (cancel) db.update("UPDATE offers SET status='CANCELLED' WHERE order_id=? AND status='PENDING'", id);
            if (rider != null && (cancel || to.equals("DELIVERED"))) db.update("UPDATE users SET load=load-1 WHERE id=?", rider);
        });
        // queued only after commit; the worker does the dispatch, never this request
        if (to.equals("READY")) redis.opsForZSet().add("dispatch", "" + id, System.currentTimeMillis());
        tracking.send(id, "status", Map.of("status", to));
        return view(id);
    }

    private Map<String, Object> view(long id) {
        var rows = db.queryForList("SELECT id,status,total,paid,customer_id,restaurant_id,rider_id FROM orders WHERE id=?", id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        return rows.get(0);
    }
}
