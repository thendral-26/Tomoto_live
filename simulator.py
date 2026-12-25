"""100 moving riders, 200 orders. Usage: python3 simulator.py [base_url]  (server needs EVAL_ENABLED=true)"""
import collections, json, random, sys, threading, time, urllib.error, urllib.request, uuid
from concurrent.futures import ThreadPoolExecutor

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8080"
RIDERS, ORDERS, LAT, LNG = 100, 200, 13.0827, 80.2707

def call(method, path, token=None, body=None, headers=None):
    req = urllib.request.Request(BASE + path, method=method, data=json.dumps(body).encode() if body is not None else None)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=30) as res:
            return res.status, json.loads(res.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read())

actors = call("POST", "/api/eval/actors", body={"riders": RIDERS, "restaurants": 10, "customers": 20,
              "near": {"lat": LAT, "lng": LNG}, "rider_capacity": 2})[1]
assigned = collections.defaultdict(set)   # order -> riders whose accept succeeded
carrying = collections.Counter()          # rider -> orders held
peak = collections.Counter()
lock = threading.Lock()
done = threading.Event()

def ride(r):
    path, held = f"/api/riders/{r['id']}", []
    lat, lng = LAT + random.uniform(-.01, .01), LNG + random.uniform(-.01, .01)
    last_ping = 0
    while not done.is_set():
        if time.time() - last_ping >= 5:
            lat, lng = lat + random.uniform(-.001, .001), lng + random.uniform(-.001, .001)
            call("POST", path + "/location", r["token"], {"lat": lat, "lng": lng})
            last_ping = time.time()
        for o in call("GET", path + "/offers", r["token"])[1]["offers"]:
            if call("POST", f"{path}/offers/{o['offer_id']}/accept", r["token"])[0] == 200:
                held.append((o["order_id"], time.time()))
                with lock:
                    assigned[o["order_id"]].add(r["id"])
                    carrying[r["id"]] += 1
                    peak[r["id"]] = max(peak[r["id"]], carrying[r["id"]])
        for order, since in list(held):
            if time.time() - since > 8:
                with lock:
                    carrying[r["id"]] -= 1
                for status in ("PICKED_UP", "DELIVERED"):
                    call("POST", f"/api/orders/{order}/status", r["token"], {"status": status})
                held.remove((order, since))
        time.sleep(1)

def place(i):
    customer = actors["customers"][i % 20]
    restaurant = actors["restaurants"][i % 10]
    order = call("POST", "/api/orders", customer["token"],
                 {"restaurant_id": restaurant["id"], "items": [{"name": "meal", "price": 150, "qty": 1}]},
                 {"Idempotency-Key": str(uuid.uuid4())})[1]
    for status in ("ACCEPTED", "READY"):
        call("POST", f"/api/orders/{order['id']}/status", restaurant["token"], {"status": status})
    return order["id"]

threads = [threading.Thread(target=ride, args=(r,), daemon=True) for r in actors["riders"]]
for t in threads:
    t.start()
time.sleep(3)
start = time.time()
with ThreadPoolExecutor(20) as pool:
    ids = list(pool.map(place, range(ORDERS)))
while time.time() - start < 180 and len(assigned) < len(ids):
    time.sleep(1)
done.set()
for t in threads:
    t.join(timeout=10)
double = sum(len(v) > 1 for v in assigned.values())
print(f"assigned {len(assigned)}/{len(ids)} in {time.time() - start:.0f}s, double assignments: {double}, "
      f"max carried by one rider: {max(peak.values(), default=0)}")
sys.exit(0 if len(assigned) == len(ids) and not double and max(peak.values(), default=0) <= 2 else 1)
