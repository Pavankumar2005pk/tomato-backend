#!/usr/bin/env python3
"""Send a mock signed payment event from the command line."""
import argparse
from decimal import Decimal
import hashlib
import hmac
import json
import os
import time
import urllib.request
import uuid

p=argparse.ArgumentParser()
p.add_argument("--url",default="http://127.0.0.1:8000")
p.add_argument("--order-id",required=True)
p.add_argument("--amount",type=Decimal,required=True)
p.add_argument("--secret",default=os.getenv("PAYMENT_WEBHOOK_SECRET","whsec_aiopen_r2_test"))
p.add_argument("--event-id",default=None)
a=p.parse_args()
body=json.dumps({"id":a.event_id or "evt-"+uuid.uuid4().hex,"type":"payment.succeeded",
                 "data":{"order_id":a.order_id,"amount":str(a.amount)}},separators=(",",":")).encode()
t=str(int(time.time()))
signature=hmac.new(a.secret.encode(),t.encode()+b"."+body,hashlib.sha256).hexdigest()
r=urllib.request.Request(a.url.rstrip("/")+"/api/payments/webhook",data=body,
    headers={"Content-Type":"application/json","X-Signature":f"t={t},v1={signature}"},method="POST")
with urllib.request.urlopen(r,timeout=10) as response:
    print(response.read().decode())
