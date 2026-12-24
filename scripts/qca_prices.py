#!/usr/bin/env python3
"""Twin of PriceClient v4 — the QUANTITY rule (current).

    no quantity in name   -> cheapest in-stock name-relevant item, any brand/size
    quantity in name      -> exact pack size, cheapest per platform

Run: python3 scripts/qca_prices.py "milk" "milk 500ml" "paneer 200g"
Costs 3 credits per item (1 per platform that answers).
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
QTY_RE = r"([0-9]+(?:\.[0-9]+)?)\s*(ml|l|ltr|litre|liter|kg|g|gm|gms)\b"


def probe(item):
    q = urllib.parse.quote(item)
    url = (f"https://api.quickcommerceapi.com/v1/groupsearch?q={q}"
           f"&lat=12.88&lon=77.66&platforms={','.join(EPS)}")
    req = urllib.request.Request(url, headers={"X-API-Key": KEY})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


def norm_qty(q):
    if not q:
        return ""
    s = q.lower().strip().replace(",", "")
    if any(c in s for c in "x*+"):
        return ""
    m = re.search(QTY_RE, s)
    if not m:
        return ""
    n, u = float(m.group(1)), m.group(2)
    v = n if u == "ml" else (n * 1000 if u in ("l", "ltr", "litre", "liter", "kg") else n)
    return (str(int(v)) if v == int(v) else str(v)) + ("g" if u in ("kg", "g", "gm", "gms") else "ml")


def query_qty(name):
    m = re.search(QTY_RE, (name or "").lower())
    return m.group(0) if m else ""


def tokens(s):
    out = []
    for t in re.split(r"[^a-z0-9]+", (s or "").lower()):
        if not t or t in ("and", "the", "of"):
            continue
        if re.fullmatch(r"[0-9]+(\.[0-9]+)?", t):
            continue
        if re.fullmatch(r"[0-9]+(\.[0-9]+)?(ml|l|ltr|litre|liter|kg|g|gm|gms)", t):
            continue
        out.append(t)
    return out


def relevant(query, arr):
    qt = tokens(query)
    if not qt:
        return arr
    hit = []
    for o in arr:
        nm = ((o.get("name") or "") + " " + (o.get("brand") or "")).lower()
        if all(t in nm or (t + "s") in nm for t in qt):
            hit.append(o)
    return hit if hit else arr


def price(o):
    try:
        return float(o.get("offer_price"))
    except (TypeError, ValueError):
        return None


def cheapest(arr, want_qty=""):
    best, bp = None, 1e18
    for o in arr:
        if not o.get("available"):
            continue
        if want_qty and norm_qty(o.get("quantity", "")) != want_qty:
            continue
        p = price(o)
        if p is None:
            continue
        if p < bp:
            bp, best = p, o
    return best


for item in sys.argv[1:]:
    d = probe(item)
    if d.get("status") != "success":
        print(f"=== {item} ERR {d}")
        continue
    wq = norm_qty(query_qty(item))
    print(f"=== '{item}'  rule={'EXACT ' + wq if wq else 'CHEAPEST ANYWHERE'}"
          f"  failed={d['data'].get('failed_platforms')} left={d.get('credits_remaining')}")
    res = d["data"]["results"]
    for p in EPS:
        arr = res.get(p) or []
        rel = relevant(item, arr)
        pick = cheapest(rel, wq) if wq else None
        if pick is None:
            pick = cheapest(rel)
        if not pick:
            print(f"   {p:10s} -> none")
            continue
        print(f"   {p:10s} -> Rs{pick.get('offer_price')} | {pick.get('quantity')} | "
              f"{pick.get('brand')} {pick.get('name')}")
