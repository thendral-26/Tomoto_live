CREATE TABLE IF NOT EXISTS users(
  id BIGSERIAL PRIMARY KEY,
  role TEXT NOT NULL,
  email TEXT UNIQUE,
  password TEXT,
  lat DOUBLE PRECISION,
  lng DOUBLE PRECISION,
  capacity INT NOT NULL DEFAULT 0,
  load INT NOT NULL DEFAULT 0,
  CHECK (load >= 0 AND load <= capacity)
);
CREATE TABLE IF NOT EXISTS orders(
  id BIGSERIAL PRIMARY KEY,
  customer_id BIGINT NOT NULL REFERENCES users,
  restaurant_id BIGINT NOT NULL REFERENCES users,
  rider_id BIGINT REFERENCES users,
  status TEXT NOT NULL DEFAULT 'PLACED',
  total NUMERIC(12,2) NOT NULL,
  paid BOOLEAN NOT NULL DEFAULT FALSE,
  drop_lat DOUBLE PRECISION NOT NULL,
  drop_lng DOUBLE PRECISION NOT NULL,
  idem_key TEXT NOT NULL,
  request_hash INT NOT NULL,
  UNIQUE (customer_id, idem_key)
);
CREATE INDEX IF NOT EXISTS orders_rider ON orders(rider_id, status);
CREATE TABLE IF NOT EXISTS offers(
  id BIGSERIAL PRIMARY KEY,
  order_id BIGINT NOT NULL REFERENCES orders,
  rider_id BIGINT NOT NULL REFERENCES users,
  status TEXT NOT NULL DEFAULT 'PENDING',
  expires_at TIMESTAMPTZ NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS one_live_offer ON offers(order_id) WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS offers_rider ON offers(rider_id, status);
CREATE TABLE IF NOT EXISTS webhook_events(id TEXT PRIMARY KEY);
