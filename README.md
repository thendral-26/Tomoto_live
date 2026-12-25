# Tomato Live

Order dispatch and live tracking backend. Java 21, Spring Boot, PostgreSQL, Redis.

## Run
    docker compose up --build                  # API on :8080, docs at /docs
    python3 simulator.py                       # 100 riders, 200 orders
    docker compose up -d db redis && mvn test  # tests

## Environment
`DB_URL`, `DB_USER`, `DB_PASSWORD`, `REDIS_URL`, `PORT`, `JWT_SECRET` (set your own, 32+ characters),
`WEBHOOK_SECRET`, `EVAL_ENABLED`, `ADMIN_EMAIL`, `ADMIN_PASSWORD`, `RADIUS_KM`.

## API
Send `Authorization: Bearer <token>`. Errors are `{"error":{"code":409,"message":"..."}}`.

| Endpoint | Body |
|---|---|
| POST /api/auth/register | `{email, password, role, lat?, lng?}` |
| POST /api/auth/login | `{email, password}` |
| POST /api/orders (+ `Idempotency-Key`) | `{restaurant_id, items:[{name, price, qty}], drop?:{lat,lng}}` |
| POST /api/orders/:id/status | `{status}` |
| GET /api/orders/:id | |
| GET /api/orders/:id/track | SSE events: `status`, `assigned`, `location` (with `eta_seconds`), `ping` |
| POST /api/riders/:id/location | `{lat, lng}` |
| GET /api/riders/:id/offers | |
| POST /api/riders/:id/offers/:offerId/accept | |
| POST /api/payments/webhook | signed with `X-Signature` |

## Design
- **Queue:** Redis sorted set of READY orders, scored by next check time. The worker runs outside HTTP requests.
  Entries are removed only once assigned or cancelled, and a sweep re-adds any that go missing.
- **No double assignment:** accept locks the order row and re-checks it; one pending offer per order (unique index).
- **Capacity:** `UPDATE ... WHERE load < capacity`, backed by a CHECK constraint.
- **Locations:** pings go to Redis GEO only. Riders silent for 60 s are offline.
- **Cancellation:** customer while PLACED; restaurant while PLACED or ACCEPTED; admin any time before pickup.

## Limitations
SSE subscribers are held in memory, so tracking needs a single app instance.
No rate limiting, order batching or surge logic.
