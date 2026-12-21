import concurrent.futures
import hashlib
import hmac
import json
import os
import pathlib
import socket
import subprocess
import tempfile
import time
import unittest
import httpx

ROOT=pathlib.Path(__file__).resolve().parents[1]
SECRET="whsec_aiopen_r2_test"
def auth(a):return {"Authorization":"Bearer "+a["token"]}
class Integration(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.port=self.freeport()
        self.env={**os.environ,"ENABLE_EVAL":"true","JWT_SECRET":"secret-"+"x"*40,"PAYMENT_WEBHOOK_SECRET":SECRET,
                  "DATABASE_PATH":self.temp.name+"/delivery.journal","PORT":str(self.port),"OFFER_SECONDS":"1","OFFLINE_SECONDS":"60","RATE_LIMIT_ENABLED":"false"}
        self.start()
        self.actors=self.post("/api/eval/actors",{"riders":3,"restaurants":2,"customers":3,"near":{"lat":19.07,"lng":72.88},"rider_capacity":2}).json()
        self.riders=self.actors["riders"];self.customer=self.actors["customers"][0];self.restaurant=self.actors["restaurants"][0]
    @staticmethod
    def freeport():
        with socket.socket() as s:s.bind(("127.0.0.1",0));return s.getsockname()[1]
    def start(self):
        self.proc=subprocess.Popen(["java","-cp","build/classes","tomato.Main"],cwd=ROOT,env=self.env,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
        self.client=httpx.Client(base_url=f"http://127.0.0.1:{self.port}",trust_env=False,timeout=10)
        for _ in range(100):
            try:
                if self.client.get("/healthz").status_code==200:return
            except httpx.HTTPError:pass
            if self.proc.poll() is not None:raise RuntimeError(self.proc.stderr.read().decode())
            time.sleep(.04)
        raise RuntimeError("Server failed to start")
    def stop(self):
        self.client.close();self.proc.terminate()
        try:self.proc.wait(timeout=5)
        except subprocess.TimeoutExpired:self.proc.kill();self.proc.wait()
        self.proc.stderr.close()
    def tearDown(self):self.stop();self.temp.cleanup()
    def post(self,path,body=None,a=None,headers=None):
        return self.client.post(path,json=body,headers={**(auth(a) if a else {}),**(headers or {})})
    def order(self,k="key",amount=120):
        r=self.post("/api/orders",{"restaurant_id":self.restaurant["id"],"total":amount,"delivery":{"lat":19.08,"lng":72.89}},self.customer,{"Idempotency-Key":k})
        self.assertIn(r.status_code,[201,200],r.text);return r.json()
    def pay(self,o,event="e1",amount=None,secret=SECRET,t=None):
        raw=json.dumps({"id":event,"type":"payment.succeeded","data":{"order_id":o["id"],"amount":o["total"] if amount is None else amount}},separators=(",",":")).encode()
        t=int(time.time()) if t is None else t;sig=hmac.new(secret.encode(),str(t).encode()+b"."+raw,hashlib.sha256).hexdigest()
        return self.client.post("/api/payments/webhook",content=raw,headers={"X-Signature":f"t={t},v1={sig}"})
    def status(self,o,state,a=None):return self.post("/api/orders/"+o["id"]+"/status",{"status":state},a or self.restaurant)
    def ready(self,k):
        o=self.order(k);self.assertEqual(self.pay(o,"evt-"+k).status_code,200);self.assertEqual(self.status(o,"ACCEPTED").status_code,200);self.assertEqual(self.status(o,"READY").status_code,200);return o
    def ping(self,r,lat,lng):
        self.assertEqual(self.post("/api/riders/"+r["id"]+"/location",{"lat":lat,"lng":lng},r).status_code,200)
    def offers(self,r):
        t=self.client.get("/api/riders/"+r["id"]+"/offers",headers=auth(r));self.assertEqual(t.status_code,200,t.text);return t.json()["offers"]
    def accept(self,r,f):return self.post("/api/riders/"+r["id"]+"/offers/"+f["offer_id"]+"/accept",None,r)
    def wait_offer(self,o,exclude=()):
        for _ in range(150):
            for r in self.riders:
                if r["id"] in exclude:continue
                for f in self.offers(r):
                    if f["order_id"]==o["id"]:return r,f
            time.sleep(.025)
        self.fail("offer not found")
    def test_contract_auth_validation(self):
        self.assertEqual(set(self.actors),{"riders","customers","restaurants"})
        self.assertEqual(set(self.riders[0]),{"id","token","capacity"})
        self.assertEqual(self.post("/api/orders",{}).status_code,401)
        self.assertEqual(self.post("/api/riders/"+self.riders[0]["id"]+"/location",{"lat":1,"lng":1},self.customer).status_code,403)
        self.assertEqual(self.post("/api/riders/"+self.riders[0]["id"]+"/location",{"lat":91,"lng":1},self.riders[0]).status_code,422)
        self.assertEqual(self.client.get("/docs").status_code,200)
        self.assertIn("/api/orders/{id}/track",self.client.get("/openapi.json").json()["paths"])
        self.assertEqual(self.client.get("/").status_code,200)
    def test_idempotency_parallel(self):
        with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:orders=list(pool.map(lambda _:self.order("shared"),range(24)))
        self.assertEqual(len({o["id"] for o in orders}),1)
        r=self.post("/api/orders",{"restaurant_id":self.restaurant["id"],"total":500,"delivery":{"lat":19.08,"lng":72.89}},self.customer,{"Idempotency-Key":"shared"})
        self.assertEqual(r.status_code,409)
        self.assertEqual(self.client.get("/api/orders/"+orders[0]["id"],headers=auth(self.actors["customers"][1])).status_code,403)
    def test_payment_and_state(self):
        o=self.order();self.assertEqual(self.status(o,"READY").status_code,409);self.assertEqual(self.status(o,"ACCEPTED").status_code,409)
        self.assertEqual(self.pay(o,secret="bad").status_code,401);self.assertEqual(self.pay(o,t=int(time.time())-400).status_code,401);self.assertEqual(self.pay(o,amount=1).status_code,409)
        self.assertEqual(self.pay(o).status_code,200);self.assertEqual(self.pay(o).status_code,409)
        self.assertEqual(self.status(o,"ACCEPTED").status_code,200);self.assertEqual(self.status(o,"READY").status_code,200)
        self.assertEqual(self.status(o,"CANCELLED",self.customer).status_code,409)
    def test_nearest_and_late_offer(self):
        self.ping(self.riders[0],19.07001,72.88);self.ping(self.riders[1],19.071,72.88);self.ping(self.riders[2],20,73)
        o=self.ready("nearest");r,f=self.wait_offer(o);self.assertEqual(r["id"],self.riders[0]["id"])
        time.sleep(1.1);self.assertEqual(self.accept(r,f).json()["error"]["code"],"OFFER_EXPIRED")
        r2,f2=self.wait_offer(o,[r["id"]]);self.assertEqual(r2["id"],self.riders[1]["id"]);self.assertEqual(self.accept(r2,f2).status_code,200)
    def test_capacity_and_accept_races(self):
        # Keep all READY jobs racing for three riders, capacity two.
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:orders=list(pool.map(lambda i:self.ready("race-"+str(i)),range(12)))
        accepted={};tasks=[];deadline=time.monotonic()+.9
        while time.monotonic()<deadline:
            for r in self.riders:
                fs=self.offers(r)
                if len(fs)==2:
                    for f in fs:
                        if f["offer_id"] not in accepted:
                            accepted[f["offer_id"]]=(r,f);tasks.extend([(r,f)]*3)
            if len(accepted)==6:break
            time.sleep(.025)
        self.assertEqual(len(accepted),6)
        with concurrent.futures.ThreadPoolExecutor(max_workers=15) as pool:responses=list(pool.map(lambda args:self.accept(*args),tasks))
        self.assertTrue(all(r.status_code==200 for r in responses),[r.text for r in responses if r.status_code!=200])
        for r in self.riders:
            profile=self.client.get("/api/riders/"+r["id"],headers=auth(r)).json();self.assertEqual(profile["active_orders"],2)
            route=self.client.get("/api/riders/"+r["id"]+"/route",headers=auth(r)).json()
            self.assertTrue(route["batched"])
            self.assertEqual(route["order_count"],2)
            stops=[(s["order_id"],s["type"]) for s in route["stops"]]
            for oid in {s[0] for s in stops}:
                self.assertLess(stops.index((oid,"PICKUP")),stops.index((oid,"DELIVERY")))
        self.assertEqual(len({r.json()["id"] for r in responses}),6)
    def test_sse_eta_support(self):
        o=self.ready("live");r,f=self.wait_offer(o);self.assertEqual(self.accept(r,f).status_code,200);self.assertEqual(self.status(o,"PICKED_UP",r).status_code,200)
        with self.client.stream("GET","/api/orders/"+o["id"]+"/track",headers=auth(self.customer)) as stream:
            self.assertEqual(stream.status_code,200)
            lines=stream.iter_lines()
            def snapshot():
                for line in lines:
                    if line.startswith("data: "):return json.loads(line[6:])
                self.fail("stream closed")
            first=snapshot();self.ping(r,19.0799,72.8899);moved=snapshot();self.assertLess(moved["eta_seconds"],first["eta_seconds"])
            support=self.post("/api/support/ask",{"order_id":o["id"],"question":"why is it late?"},self.customer).json();self.assertEqual(support["status"],"PICKED_UP");self.assertEqual(support["delay_reason"],"IN_TRANSIT");self.assertEqual(len(support["tool_calls"]),2)
            self.assertEqual(self.status(o,"DELIVERED",r).status_code,200);end=snapshot();self.assertEqual(end["status"],"DELIVERED");self.assertEqual(end["eta_seconds"],0)
    def test_silent_rider_is_offline(self):
        self.stop();self.env["OFFLINE_SECONDS"]="1";self.start()
        near=self.riders[0];far=self.riders[1];self.ping(near,19.07001,72.88)
        time.sleep(1.1)
        self.ping(far,19.071,72.88)
        self.assertFalse(self.client.get("/api/riders/"+near["id"],headers=auth(near)).json()["online"])
        o=self.ready("offline");r,f=self.wait_offer(o)
        self.assertEqual(r["id"],far["id"])
        self.assertEqual(self.accept(r,f).status_code,200)
    def test_restart_queue_and_idempotency(self):
        o=self.ready("persist");self.stop();self.start()
        for r in self.riders:self.ping(r,19.07,72.88)
        try:
            self.assertEqual(self.order("persist")["id"],o["id"])
            self.assertTrue(self.client.get("/api/orders/"+o["id"],headers=auth(self.customer)).json()["paid"])
            r,f=self.wait_offer(o);self.assertEqual(self.accept(r,f).status_code,200)
        except Exception:raise

if __name__=="__main__":unittest.main()
