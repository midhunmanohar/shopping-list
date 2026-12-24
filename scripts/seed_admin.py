#!/usr/bin/env python3
"""Seed admins/<uid> + config/app.pricingEnabled via the Firebase CLI token.

Reads the households list to find the admin uid, then writes:
  admins/<admin_uid>          { admin: true }
  config/app.pricingEnabled   true   (only if the doc already exists)
"""
import json
import os
import urllib.request

PROJ = "shopping-list-2dac9"
BASE = f"https://firestore.googleapis.com/v1/projects/{PROJ}/databases/(default)/documents"

tok_path = os.path.expanduser("~/.config/configstore/firebase-tools.json")
token = json.load(open(tok_path))["tokens"]["access_token"]


def get(path):
    req = urllib.request.Request(f"{BASE}/{path}",
                                 headers={"Authorization": f"Bearer {token}"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


def patch(path, fields):
    body = json.dumps({"fields": fields}).encode()
    req = urllib.request.Request(f"{BASE}/{path}",
                                 data=body, method="PATCH",
                                 headers={"Authorization": f"Bearer {token}",
                                          "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


hs = get("households")
for doc in hs.get("documents", []):
    hid = doc["name"].split("/")[-1]
    name = doc.get("fields", {}).get("name", {}).get("stringValue")
    print(f"household {hid}  name={name!r}")
    members = get(f"households/{hid}/members")
    for m in members.get("documents", []):
        uid = m["name"].split("/")[-1]
        f = m.get("fields", {})
        role = f.get("role", {}).get("stringValue")
        who = f.get("displayName", {}).get("stringValue")
        print(f"   member uid={uid} role={role} name={who!r}")
        if role == "admin":
            patch(f"admins/{uid}", {"admin": {"booleanValue": True}})
            print(f"   -> seeded admins/{uid}")

print("\nconfig/app before:", get("config/app").get("fields", {}).keys())
