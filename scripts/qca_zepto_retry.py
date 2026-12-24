#!/usr/bin/env python3
"""Mirror of PriceClient's Zepto retry.

Group call (3 platforms) -> if Zepto missing, single-platform Zepto call.
Reports whether the retry recovered Zepto, and the credit cost of each step.

Run: python3 scripts/qca_zepto_retry.py "bread" "pumpkin 500g"
"""
import json
import os
import sys
import urllib.parse
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
KEY = open(os.path.join(ROOT, ".qca-key")).read().strip()
LAT, LON = "12.880418", "77.658500"


def call(item, platforms):
    url = (f"https://api.quickcommerceapi.com/v1/groupsearch"
           f"?q={urllib.parse.quote(item)}&lat={LAT}&lon={LON}"
           f"&platforms={urllib.parse.quote(platforms)}")
    req = urllib.request.Request(url, headers={"X-API-Key": KEY})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


for item in sys.argv[1:]:
    d = call(item, "BigBasket,BlinkIt,Zepto")
    res = d["data"]["results"]
    picked = [p for p in ("BigBasket", "BlinkIt", "Zepto")
              if (res.get(p) or [])]
    print(f"=== {item}")
    print(f"  group: picked={picked} failed={d['data'].get('failed_platforms')} "
          f"cost={d['data'].get('credit_cost')} left={d.get('credits_remaining')}")
    if "Zepto" in picked:
        print("  -> Zepto present, NO retry needed (3 credits)")
        continue
    # retry Zepto only
    d2 = call(item, "Zepto")
    r2 = d2["data"]["results"].get("Zepto") or []
    print(f"  retry Zepto: rows={len(r2)} cost={d2['data'].get('credit_cost')} "
          f"left={d2.get('credits_remaining')}")
    if r2:
        first = r2[0]
        print(f"  -> RECOVERED: Rs{first.get('offer_price')} | {first.get('quantity')} "
              f"| {first.get('name')}  (total cost 4 credits)")
    else:
        print("  -> Zepto still empty (truly out of stock) — column stays hidden")
