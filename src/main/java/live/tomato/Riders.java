package live.tomato;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/riders/{id}")
class Riders {
    record Location(@NotNull @DecimalMin("-85") @DecimalMax("85") Double lat, @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final StringRedisTemplate redis;
    private final Tracking tracking;

    Riders(JdbcTemplate db, TransactionTemplate tx, StringRedisTemplate redis, Tracking tracking) {
        this.db = db;
        this.tx = tx;
        this.redis = redis;
        this.tracking = tracking;
    }

    @ModelAttribute
    void onlySelf(@RequestAttribute User user, @PathVariable long id) {
        if (!user.role().equals("rider") || user.id() != id) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not your rider account");
    }

    @PostMapping("/location")
    Map<String, Object> location(@PathVariable long id, @Valid @RequestBody Location at) {
        // Redis only: no database write per ping
        redis.opsForGeo().add("riders", new Point(at.lng(), at.lat()), "" + id);
        redis.opsForZSet().add("seen", "" + id, System.currentTimeMillis());
        tracking.moved(id, at.lat(), at.lng());
        return Map.of("ok", true);
    }

    @GetMapping("/offers")
    Map<String, Object> offers(@PathVariable long id) {
        return Map.of("offers", db.queryForList(
            "SELECT id AS offer_id, order_id FROM offers WHERE rider_id=? AND status='PENDING' AND expires_at>now() ORDER BY id", id));
    }

    @PostMapping("/offers/{offerId}/accept")
    Map<String, Object> accept(@PathVariable long id, @PathVariable long offerId) {
        long orderId = tx.execute(t -> {
            var found = db.queryForList("SELECT order_id FROM offers WHERE id=? AND rider_id=?", Long.class, offerId, id);
            if (found.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Offer not found");
            long order = found.get(0);
            // lock order first (same lock order everywhere), then re-check everything
            var row = db.queryForMap("SELECT status,rider_id FROM orders WHERE id=? FOR UPDATE", order);
            var offer = db.queryForMap("SELECT status, expires_at>now() AS live FROM offers WHERE id=?", offerId);
            if (offer.get("status").equals("ACCEPTED")) return order; // safe retry
            if (!offer.get("status").equals("PENDING") || !(Boolean) offer.get("live") || !row.get("status").equals("READY") || row.get("rider_id") != null)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Offer no longer available");
            if (db.update("UPDATE users SET load=load+1 WHERE id=? AND load<capacity", id) == 0)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Rider is at capacity");
            db.update("UPDATE orders SET rider_id=? WHERE id=?", id, order);
            db.update("UPDATE offers SET status='ACCEPTED' WHERE id=?", offerId);
            return order;
        });
        redis.opsForZSet().remove("dispatch", "" + orderId);
        tracking.send(orderId, "assigned", Map.of("rider_id", id));
        return Map.of("order_id", orderId, "rider_id", id);
    }
}
