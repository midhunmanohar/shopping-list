#!/usr/bin/env python3
"""QuickCommerceAPI probe — mirrors app PriceClient.java's selection logic.

Run: python3 scripts/qca_probe.py "milk" "curry leaves"
Reads the key from .qca-key (gitignored). Costs ~3 credits per item.

This is a FAITHFUL Python twin of PriceClient (relevance filter → pack-size
vote → cheapest-of-size), so what you see here is what the app will show.
Keep the two in sync if either changes.
"""
import json
import os
import re
import sys
import urllib.parse
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
KEY = open(os.path.join(ROOT, ".qca-key")).read().strip()
EPS = ["BigBasket", "BlinkIt", "Zepto"]


def tokens(s):
    return [t for t in re.split(r"[^a-z0-9]+", (s or "").lower())
            if t and t not in ("and", "the", "of")]


def relevant(query, arr):
    qt = tokens(query)
    if not qt:
        return arr
    hit = []
    for o in arr:
        nm = ((o.get("name") or "") + " " + (o.get("brand") or "")).lower()
        if all(t in nm or (t + "s") in nm or t.replace("leaves", "leaf") in nm
               for t in qt):
            hit.append(o)
    return hit if hit else arr


def norm_qty(q):
    if not q:
        return ""
    s = q.lower().strip().replace(",", "")
    if any(c in s for c in "x*+"):
        return ""
    m = re.search(r"([0-9]+(?:\.[0-9]+)?)\s*(ml|l|ltr|litre|liter|kg|g|gm|gms)\b", s)
    if not m:
        return ""
    n, u = float(m.group(1)), m.group(2)
    v = n if u == "ml" else (n * 1000 if u in ("l", "ltr", "litre", "liter", "kg") else n)
    return (str(int(v)) if v == int(v) else str(v)) + ("g" if u in ("kg", "g", "gm", "gms") else "ml")


def price(o):
    try:
        return float(o.get("offer_price"))
    except (TypeError, ValueError):
        return None


def probe(item):
    q = urllib.parse.quote(item)
    url = (f"https://api.quickcommerceapi.com/v1/groupsearch?q={q}"
           f"&lat=12.88&lon=77.66&platforms={','.join(EPS)}")
    req = urllib.request.Request(url, headers={"X-API-Key": KEY})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


for item in sys.argv[1:]:
    print(f"=== {item}")
    d = probe(item)
    if d.get("status") != "success":
        print("  ERR", d)
        continue
    res = d["data"]["results"]
    rel = {p: relevant(item, res.get(p) or []) for p in EPS}

    votes = {}
    for p in EPS:
        seen = set()
        for o in rel[p]:
            if not o.get("available"):
                continue
            k = norm_qty(o.get("quantity", ""))
            if not k or k in seen:
                continue
            seen.add(k)
            votes.setdefault(k, set()).add(p)
    bq, bv = None, 1
    for k, v in votes.items():
        if len(v) > bv:
            bq, bv = k, len(v)

    print(f"  pack size={bq or '(none agreed)'} platforms_agreeing={bv} "
          f"failed={d['data'].get('failed_platforms')} left={d.get('credits_remaining')}")
    for p in EPS:
        cands = [o for o in rel[p] if o.get("available") and price(o) is not None]
        sized = [o for o in cands if bq and norm_qty(o.get("quantity", "")) == bq]
        c = sized or cands
        if not c:
            print(f"   {p:10s} -> none")
            continue
        best = min(c, key=lambda o: price(o) or 0.0)
        print(f"   {p:10s} -> Rs{best.get('offer_price')} | {best.get('quantity')} | "
              f"{best.get('name')}")
