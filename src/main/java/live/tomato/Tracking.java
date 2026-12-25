package live.tomato;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
class Tracking {
    private final Map<Long, List<SseEmitter>> subscribers = new ConcurrentHashMap<>();
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;

    Tracking(JdbcTemplate db, StringRedisTemplate redis) {
        this.db = db;
        this.redis = redis;
    }

    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter track(@RequestAttribute User user, @PathVariable long id) throws IOException {
        var rows = db.queryForList("SELECT status,customer_id,restaurant_id,rider_id FROM orders WHERE id=?", id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
        var order = rows.get(0);
        if (!user.role().equals("admin") && !Objects.equals(order.get(user.role() + "_id"), user.id()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not your order");

        var emitter = new SseEmitter(0L);
        Runnable remove = () -> subscribers.computeIfPresent(id, (k, list) -> {
            list.remove(emitter);
            return list.isEmpty() ? null : list;
        });
        emitter.onCompletion(remove);
        emitter.onError(e -> remove.run());
        subscribers.computeIfAbsent(id, k -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.send(SseEmitter.event().name("status").data(Map.of("status", order.get("status"))));

        if (order.get("rider_id") != null) {
            var at = redis.opsForGeo().position("riders", "" + order.get("rider_id"));
            if (at != null && !at.isEmpty() && at.get(0) != null) moved((Long) order.get("rider_id"), at.get(0).getY(), at.get(0).getX());
        }
        return emitter;
    }

    void send(long orderId, String event, Object data) {
        for (var emitter : subscribers.getOrDefault(orderId, List.of())) {
            try {
                emitter.send(SseEmitter.event().name(event).data(data));
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        }
    }

    void moved(long riderId, double lat, double lng) {
        if (subscribers.isEmpty()) return;
        var orders = db.queryForList("""
            SELECT o.id,o.status,o.drop_lat,o.drop_lng,u.lat,u.lng FROM orders o JOIN users u ON u.id=o.restaurant_id
            WHERE o.rider_id=? AND o.status IN ('READY','PICKED_UP')""", riderId);
        for (var o : orders) {
            double dropLat = (Double) o.get("drop_lat"), dropLng = (Double) o.get("drop_lng");
            // before pickup the rider goes via the restaurant
            double km = o.get("status").equals("PICKED_UP") ? km(lat, lng, dropLat, dropLng)
                : km(lat, lng, (Double) o.get("lat"), (Double) o.get("lng")) + km((Double) o.get("lat"), (Double) o.get("lng"), dropLat, dropLng);
            // 20 km/h city average, 1.3 for roads not being straight lines
            send((Long) o.get("id"), "location", Map.of("lat", lat, "lng", lng, "eta_seconds", Math.round(km * 1.3 / 20 * 3600)));
        }
    }

    static double km(double lat1, double lng1, double lat2, double lng2) {
        double a = Math.pow(Math.sin(Math.toRadians(lat2 - lat1) / 2), 2)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.pow(Math.sin(Math.toRadians(lng2 - lng1) / 2), 2);
        return 12742 * Math.asin(Math.sqrt(a));
    }

    @Scheduled(fixedDelay = 15_000)
    void heartbeat() {
        subscribers.keySet().forEach(id -> send(id, "ping", ""));
    }
}
