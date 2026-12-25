package live.tomato;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.*;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Queue = Redis sorted set "dispatch" (member: order id, score: when to look next).
 *  An entry stays until the order is assigned or cancelled, so a crashed worker loses nothing. */
@Component
class Dispatch {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final StringRedisTemplate redis;
    @Value("${app.radius-km}") double radiusKm;
    @Value("${app.offer-seconds}") int offerSeconds;

    Dispatch(JdbcTemplate db, TransactionTemplate tx, StringRedisTemplate redis) {
        this.db = db;
        this.tx = tx;
        this.redis = redis;
    }

    @Scheduled(fixedDelay = 200)
    void work() {
        var due = redis.opsForZSet().rangeByScore("dispatch", 0, System.currentTimeMillis(), 0, 200);
        for (String member : due) {
            try {
                Long next = tx.execute(t -> offer(Long.parseLong(member)));
                if (next == null) redis.opsForZSet().remove("dispatch", member);
                else redis.opsForZSet().add("dispatch", member, next);
            } catch (Exception e) {
                LoggerFactory.getLogger(Dispatch.class).warn("Dispatch of order {} failed, will retry", member, e);
                redis.opsForZSet().add("dispatch", member, System.currentTimeMillis() + 2000);
            }
        }
    }

    /** Returns when to check this order again, or null when nothing is left to do. */
    private Long offer(long orderId) {
        var rows = db.queryForList("SELECT o.status,o.rider_id,u.lat,u.lng FROM orders o JOIN users u ON u.id=o.restaurant_id WHERE o.id=? FOR UPDATE OF o", orderId);
        if (rows.isEmpty() || !rows.get(0).get("status").equals("READY") || rows.get(0).get("rider_id") != null) return null;

        db.update("UPDATE offers SET status='EXPIRED' WHERE order_id=? AND status='PENDING' AND expires_at<=now()", orderId);
        var live = db.queryForList("SELECT (extract(epoch FROM expires_at)*1000)::bigint FROM offers WHERE order_id=? AND status='PENDING'", Long.class, orderId);
        if (!live.isEmpty()) return live.get(0);

        var near = redis.opsForGeo().search("riders",
            GeoReference.fromCoordinate((Double) rows.get(0).get("lng"), (Double) rows.get(0).get("lat")),
            new Distance(radiusKm, Metrics.KILOMETERS), GeoSearchCommandArgs.newGeoSearchArgs().sortAscending().limit(200));
        for (var hit : near) {
            String rider = hit.getContent().getName();
            Double seen = redis.opsForZSet().score("seen", rider);
            if (seen == null || seen < System.currentTimeMillis() - 60_000) continue;
            long riderId = Long.parseLong(rider);
            // row lock stops parallel workers over-offering to the same rider
            var free = db.queryForList("""
                SELECT id FROM users u WHERE id=? AND load + (SELECT count(*) FROM offers WHERE rider_id=u.id AND status='PENDING' AND expires_at>now()) < capacity
                AND NOT EXISTS (SELECT 1 FROM offers WHERE rider_id=u.id AND order_id=? AND expires_at>now() - interval '2 minutes')
                FOR UPDATE SKIP LOCKED""", riderId, orderId);
            if (free.isEmpty()) continue;
            db.update("INSERT INTO offers(order_id,rider_id,expires_at) VALUES(?,?,now() + make_interval(secs => ?))", orderId, riderId, offerSeconds);
            return System.currentTimeMillis() + offerSeconds * 1000L;
        }
        return System.currentTimeMillis() + 2000;
    }

    /** Offline riders leave the geo index; READY orders missing from the queue are put back. */
    @Scheduled(fixedDelay = 10_000)
    void sweep() {
        double cutoff = System.currentTimeMillis() - 60_000;
        for (String rider : redis.opsForZSet().rangeByScore("seen", 0, cutoff)) redis.opsForZSet().remove("riders", rider);
        redis.opsForZSet().removeRangeByScore("seen", 0, cutoff);
        for (Long id : db.queryForList("SELECT id FROM orders WHERE status='READY' AND rider_id IS NULL", Long.class))
            redis.opsForZSet().addIfAbsent("dispatch", "" + id, System.currentTimeMillis());
    }
}
