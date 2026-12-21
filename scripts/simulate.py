#!/usr/bin/env python3
"""Exact-contract simulator: concurrent orders and moving riders over HTTP.

Defaults to 200 orders/100 riders; use --orders 300 for evaluation-sized run.
"""
import argparse
import asyncio
import hashlib
import hmac
import json
import random
import statistics
import time
import uuid
from urllib.parse import urlparse
from collections import Counter
import httpx

SECRET = "whsec_aiopen_r2_test"


def auth(actor):
    return {"Authorization": "Bearer "+actor["token"]}


async def run(args):
    rng = random.Random(args.seed)
    prefix = uuid.uuid4().hex
    started = time.monotonic()
    assigned = {}
    delivered = set()
    ready_at = {}
    active = Counter()
    peak = Counter()
    errors = []
    latency = []
    stop = asyncio.Event()
    semaphore = asyncio.Semaphore(args.concurrency)
    async with httpx.AsyncClient(base_url=args.url.rstrip("/"), timeout=20,
            trust_env=urlparse(args.url).hostname not in {"localhost", "127.0.0.1", "::1"},
            limits=httpx.Limits(max_connections=200, max_keepalive_connections=100)) as client:
        async def req(method, path, *, actor=None, headers=None, **kwargs):
            hdr = {**(auth(actor) if actor else {}), **(headers or {})}
            response = await client.request(method, path, headers=hdr, **kwargs)
            if response.status_code >= 400:
                raise RuntimeError(f"{method} {path}: {response.status_code} {response.text[:300]}")
            return response.json()

        actors = await req("POST","/api/eval/actors",json={"riders":args.riders,"restaurants":10,
            "customers":args.orders,"near":{"lat":19.075,"lng":72.877},"rider_capacity":2})

        async def move(rider, base_lat, base_lng):
            while not stop.is_set():
                try:
                    await req("POST",f"/api/riders/{rider['id']}/location",actor=rider,
                        json={"lat":base_lat+rng.uniform(-.001,.001),"lng":base_lng+rng.uniform(-.001,.001)})
                except Exception as exc:
                    errors.append(str(exc))
                try:
                    await asyncio.wait_for(stop.wait(),timeout=5)
                except asyncio.TimeoutError:
                    pass

        async def handle_offer(rider, offer):
            rid, oid, fid = rider["id"], offer["order_id"], offer["offer_id"]
            # Only consume this run's orders. Public eval instances may be shared.
            if oid not in ready_at:
                return
            try:
                accepted=await req("POST",f"/api/riders/{rid}/offers/{fid}/accept",actor=rider)
                assert accepted["rider_id"]==rid and accepted["id"]==oid, "Incorrect assignment response"
                if oid in assigned and assigned[oid]!=rid:
                    raise AssertionError("Double assignment")
                assigned[oid]=rid
                active[rid]+=1
                peak[rid]=max(peak[rid],active[rid])
                if active[rid]>rider["capacity"]:
                    raise AssertionError("Rider capacity exceeded")
                latency.append(time.monotonic()-ready_at[oid])
                await req("POST",f"/api/orders/{oid}/status",actor=rider,json={"status":"PICKED_UP"})
                await asyncio.sleep(args.delivery_delay)
                await req("POST",f"/api/orders/{oid}/status",actor=rider,json={"status":"DELIVERED"})
                delivered.add(oid)
                active[rid]-=1
            except Exception as exc:
                errors.append(str(exc))

        async def dispatch_loop(rider):
            tasks={}
            while not stop.is_set():
                try:
                    offers=(await req("GET",f"/api/riders/{rider['id']}/offers",actor=rider))["offers"]
                    for offer in offers:
                        oid=offer["order_id"]
                        if oid in ready_at and oid not in tasks and oid not in assigned:
                            tasks[oid]=asyncio.create_task(handle_offer(rider,offer))
                    tasks={oid:t for oid,t in tasks.items() if not t.done()}
                except Exception as exc:
                    errors.append(str(exc))
                try:
                    await asyncio.wait_for(stop.wait(), timeout=.5)
                except asyncio.TimeoutError:
                    pass
            if tasks:
                await asyncio.gather(*tasks.values(),return_exceptions=True)

        async def order_flow(i):
            customer=actors["customers"][i]
            restaurant=actors["restaurants"][i%len(actors["restaurants"])]
            async with semaphore:
                try:
                    order=await req("POST","/api/orders",actor=customer,headers={"Idempotency-Key":f"{prefix}-{i}"},
                        json={"restaurant_id":restaurant["id"],"items":[{"name":"meal","quantity":1,"price":200}],
                              "total":200,"pickup":{"lat":19.075,"lng":72.877},
                              "delivery":{"lat":19.075+rng.uniform(-.02,.02),"lng":72.877+rng.uniform(-.02,.02)}})
                    raw=json.dumps({"id":f"evt-{prefix}-{i}","type":"payment.succeeded","data":{"order_id":order["id"],"amount":order["total"]}},separators=(",",":")).encode()
                    stamp=int(time.time())
                    sig=hmac.new(args.secret.encode(),str(stamp).encode()+b"."+raw,hashlib.sha256).hexdigest()
                    await req("POST","/api/payments/webhook",headers={"X-Signature":f"t={stamp},v1={sig}","Content-Type":"application/json"},content=raw)
                    await req("POST",f"/api/orders/{order['id']}/status",actor=restaurant,json={"status":"ACCEPTED"})
                    ready_at[order["id"]]=time.monotonic()
                    await req("POST",f"/api/orders/{order['id']}/status",actor=restaurant,json={"status":"READY"})
                except Exception as exc:
                    errors.append(str(exc))

        background=[]
        for rider in actors["riders"]:
            background.append(asyncio.create_task(move(rider,19.075+rng.uniform(-.01,.01),72.877+rng.uniform(-.01,.01))))
            background.append(asyncio.create_task(dispatch_loop(rider)))
        try:
            await asyncio.gather(*(order_flow(i) for i in range(args.orders)))
            while len(delivered)<args.orders and time.monotonic()-started<args.timeout and not errors:
                await asyncio.sleep(.5)
        finally:
            stop.set()
            await asyncio.gather(*background,return_exceptions=True)
        elapsed=time.monotonic()-started
        metrics={"orders_requested":args.orders,"riders":args.riders,"ready":len(ready_at),"assigned":len(assigned),
            "delivered":len(delivered),"max_observed_rider_load":max(peak.values(),default=0),
            "elapsed_seconds":round(elapsed,2),"errors":errors[:15],"error_count":len(errors)}
        if latency:
            sorted_=sorted(latency)
            metrics.update({"assignment_latency_p50_s":round(statistics.median(latency),3),
                "assignment_latency_p95_s":round(sorted_[min(len(sorted_)-1,int(.95*(len(sorted_)-1)))],3),
                "assignment_latency_max_s":round(max(latency),3)})
        print(json.dumps(metrics,indent=2))
        return 0 if len(delivered)==args.orders and not errors else 1


def main():
    p=argparse.ArgumentParser()
    p.add_argument("--url",default="http://127.0.0.1:8000")
    p.add_argument("--orders",type=int,default=200)
    p.add_argument("--riders",type=int,default=100)
    p.add_argument("--concurrency",type=int,default=24)
    p.add_argument("--timeout",type=float,default=120)
    p.add_argument("--delivery-delay",type=float,default=.75)
    p.add_argument("--secret",default=SECRET)
    p.add_argument("--seed",type=int,default=42)
    args=p.parse_args()
    raise SystemExit(asyncio.run(run(args)))


if __name__=="__main__":
    main()
