#!/usr/bin/env python3
"""
Phase I: fill a LOCAL dev shop with 30 days of synthetic chats, bot turns and orders, so the Overview,
Conversations, Orders, Customers and Insights pages have something to show.

All names are made up and every phone number is 23300xxxxxxx: after Ghana's 233 a national number never
starts with 0, so no real customer can have one, and --clear only ever removes these. Never run this against a shared or production database.

    python3 scripts/seed-insights-demo.py --email ama@shop.test            # add demo data to that seller's shop
    python3 scripts/seed-insights-demo.py --email ama@shop.test --clear    # remove it again
    python3 scripts/seed-insights-demo.py --email ama@shop.test --db oa_check

Runs psql inside the docker compose Postgres container as the owner (outside Row-Level Security).
"""
import argparse
import json
import random
import subprocess
import sys
import uuid
from datetime import datetime, timedelta, timezone

FIRST = ["Ama", "Akosua", "Abena", "Efua", "Adwoa", "Yaa", "Afua", "Esi", "Kofi", "Kwame", "Kwabena", "Yaw",
         "Kojo", "Kwaku", "Kwesi", "Fiifi", "Nana", "Selorm", "Edem", "Dzifa", "Mawuli", "Naa", "Aku", "Sena"]
LAST = ["Mensah", "Owusu", "Boateng", "Asante", "Osei", "Agyeman", "Appiah", "Darko", "Ofori", "Amoah",
        "Quaye", "Tetteh", "Addo", "Lartey", "Agbeko", "Ansah", "Frimpong", "Nyarko"]
REGIONS_OWN = ["Greater Accra"]
REGIONS_BUS = ["Ashanti", "Central", "Western", "Eastern", "Volta", "Northern", "Bono"]
NOT_SERVED = ["Tamale", "Bolgatanga", "Wa", "Ho", "Sunyani"]
UNKNOWN = ["wig", "iphone case", "perfume", "jollof", "kids shoes", "hair cream"]
HANDOFF_REASONS = ["wants a discount", "asked to talk to a person", "complaint about delivery", "wholesale price"]
DEMO_PRODUCTS = [
    ("DEMO-SNK", "Air sneakers", 45000, ["black", "white"], ["40", "41", "42", "43"]),
    ("DEMO-DRS", "Maxi dress", 27000, ["red", "blue"], ["S", "M", "L"]),
    ("DEMO-SDL", "Leather sandals", 18000, ["brown"], ["39", "40", "41"]),
    ("DEMO-TOT", "Kente tote bag", 12000, [None], [None]),
    ("DEMO-SHT", "Ankara shirt", 15000, ["green", "orange"], ["M", "L", "XL"]),
]


def psql(db, sql, capture=False):
    cmd = ["docker", "compose", "exec", "-T", "postgres", "psql", "-v", "ON_ERROR_STOP=1", "-q", "-At", "-U", "orderassistant", "-d", db]
    out = subprocess.run(cmd, input=sql, text=True, capture_output=True)
    if out.returncode != 0:
        sys.exit(out.stderr.strip())
    return out.stdout.strip()


def lit(v):
    if v is None:
        return "NULL"
    if isinstance(v, bool):
        return "TRUE" if v else "FALSE"
    if isinstance(v, (int, float)):
        return str(v)
    if isinstance(v, datetime):
        return "'" + v.isoformat() + "'"
    if isinstance(v, list):
        return "ARRAY[" + ", ".join(lit(x) for x in v) + "]::text[]" if v else "'{}'::text[]"
    return "'" + str(v).replace("'", "''") + "'"


def insert(table, row):
    return f"INSERT INTO {table} ({', '.join(row)}) VALUES ({', '.join(lit(v) for v in row.values())});"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--email", required=True, help="the seller whose shop gets the demo data")
    ap.add_argument("--db", default="orderassistant")
    ap.add_argument("--customers", type=int, default=70)
    ap.add_argument("--clear", action="store_true", help="remove the demo customers and everything linked to them")
    ap.add_argument("--seed", type=int, default=7)
    a = ap.parse_args()

    shop = psql(a.db, f"SELECT business_id FROM seller_user WHERE email = {lit(a.email)};")
    if not shop:
        sys.exit(f"No seller {a.email} in database {a.db}")
    demo = f"business_id = {lit(shop)} AND wa_user_id LIKE '23300%' AND NOT is_test"
    clear = f"""
        CREATE TEMP TABLE d AS SELECT id FROM customer WHERE {demo};
        CREATE TEMP TABLE o AS SELECT id FROM customer_order WHERE customer_id IN (SELECT id FROM d);
        DELETE FROM conversation_turn WHERE customer_id IN (SELECT id FROM d);
        DELETE FROM order_event WHERE order_id IN (SELECT id FROM o);
        DELETE FROM payment WHERE order_id IN (SELECT id FROM o);
        DELETE FROM order_item WHERE order_id IN (SELECT id FROM o);
        UPDATE message_log SET order_id = NULL WHERE order_id IN (SELECT id FROM o);
        DELETE FROM customer_order WHERE id IN (SELECT id FROM o);
        DELETE FROM handoff WHERE customer_id IN (SELECT id FROM d);
        DELETE FROM customer_note WHERE customer_id IN (SELECT id FROM d);
        DELETE FROM conversation_state WHERE customer_id IN (SELECT id FROM d);
        DELETE FROM audio_asset WHERE message_log_id IN (SELECT id FROM message_log WHERE customer_id IN (SELECT id FROM d));
        DELETE FROM message_log WHERE customer_id IN (SELECT id FROM d);
        DELETE FROM customer WHERE id IN (SELECT id FROM d);
    """
    if a.clear:
        psql(a.db, "BEGIN;" + clear + "COMMIT;")
        print("Demo data removed.")
        return

    rnd = random.Random(a.seed)
    sql = ["BEGIN;"]

    rows = psql(a.db, f"""SELECT v.id, p.code, p.name, p.price_minor, coalesce(v.option_values[1], ''), coalesce(v.option_values[2], '')
                         FROM variant v JOIN product p ON p.id = v.product_id WHERE p.business_id = {lit(shop)} AND p.active;""")
    variants = [r.split("|") for r in rows.splitlines() if r]
    if not variants:
        for code, name, price, colours, sizes in DEMO_PRODUCTS:
            pid = str(uuid.uuid4())
            names = (["Colour"] if colours != [None] else []) + (["Size"] if sizes != [None] else [])
            sql.append(insert("product", {"id": pid, "business_id": shop, "code": code, "name": name, "price_minor": price, "option_names": names}))
            for c in colours:
                for s in sizes:
                    vid = str(uuid.uuid4())
                    values = [x for x in (c, s) if x is not None]
                    sql.append(insert("variant", {"id": vid, "business_id": shop, "product_id": pid, "option_values": values, "stock": 20}))
                    variants.append([vid, code, name, str(price), c or "", s or ""])

    now = datetime.now(timezone.utc)
    used_numbers = set()

    def when(day_back):
        # Evenings and Saturdays are busiest.
        base = (now - timedelta(days=day_back)).replace(minute=0, second=0, microsecond=0)
        hour = rnd.choices(range(24), weights=[1, 1, 1, 1, 1, 2, 3, 5, 7, 8, 8, 8, 9, 9, 8, 8, 9, 11, 14, 16, 15, 10, 5, 2])[0]
        t = base.replace(hour=hour) + timedelta(minutes=rnd.randint(0, 59), seconds=rnd.randint(0, 59))
        return min(t, now - timedelta(minutes=rnd.randint(1, 30)))

    for _ in range(a.customers):
        cid = str(uuid.uuid4())
        while True:
            phone = f"23300{rnd.randint(1000000, 9999999)}"
            if phone not in used_numbers:
                used_numbers.add(phone)
                break
        name = f"{rnd.choice(FIRST)} {rnd.choice(LAST)}"
        first_day = rnd.randint(0, 34)
        sql.append(insert("customer", {"id": cid, "business_id": shop, "wa_user_id": phone, "phone": phone, "display_name": name,
                                       "created_at": now - timedelta(days=first_day)}))
        for visit in range(rnd.choices([1, 2, 3], weights=[6, 3, 1])[0]):
            day = max(0, first_day - visit * rnd.randint(2, 9))
            t = when(day)
            # Saturdays get more chats.
            if t.weekday() != 5 and rnd.random() < 0.15:
                continue
            v = rnd.choice(variants)
            vid, code, pname, price, colour, size = v[0], v[1], v[2], int(v[3]), v[4] or None, v[5] or None
            kind = rnd.choices(["order", "question", "stock", "unknown", "not_served", "hello", "status"], weights=[38, 22, 8, 6, 5, 12, 9])[0]
            modality = "VOICE_NOTE" if rnd.random() < 0.35 else "TEXT"

            def msg(direction, at, text, mod="TEXT", by=None):
                mid = str(uuid.uuid4())
                sql.append(insert("message_log", {"id": mid, "business_id": shop, "customer_id": cid, "direction": direction,
                                                  "modality": mod, "text": text, "sent_at": at, "created_at": at,
                                                  "handled_at": at if direction == "IN" else None, "sent_by": by}))
                if mod == "VOICE_NOTE":
                    sql.append(insert("audio_asset", {"id": str(uuid.uuid4()), "business_id": shop, "message_log_id": mid,
                                                      "media_id": "demo-" + mid[:8], "mime_type": "audio/ogg", "transcript": text,
                                                      "confidence": 0.9, "created_at": at}))
                return mid

            def turn(mid, at, intent, route, products=(), missing=None, order=None):
                sql.append(insert("conversation_turn", {
                    "id": str(uuid.uuid4()), "business_id": shop, "customer_id": cid, "message_log_id": mid, "modality": modality,
                    "intent": intent, "route": route, "confidence": round(rnd.uniform(0.6, 0.98), 2),
                    "products": json.dumps(list(products)), "missing_kind": missing[0] if missing else None,
                    "missing_detail": missing[1] if missing else None, "order_id": order, "created_at": at}))

            def reply(at, text):
                msg("OUT", at + timedelta(seconds=rnd.choice([3, 4, 6, 8, 9, 12, 15, 25, 40])), text, by="AGENT")

            item = {"code": code, "mention": pname.lower(), "options": [colour] if colour else [], "size": size, "qty": 1}
            if kind == "hello":
                m = msg("IN", t, "Hello", modality); turn(m, t, "OTHER", "GREET"); reply(t, "Hi! How can we help?")
            elif kind == "question":
                m = msg("IN", t, f"How much is the {pname.lower()}?", modality)
                turn(m, t, "ASK_QUESTION", "ANSWER_QUESTION", [item]); reply(t, f"The {pname} is GHS {price // 100}.")
            elif kind == "status":
                m = msg("IN", t, "Where is my order?", modality); turn(m, t, "ORDER_STATUS", "ORDER_STATUS"); reply(t, "Your order is on its way.")
            elif kind == "stock":
                m = msg("IN", t, f"Do you have {pname.lower()} {colour or ''} {size or ''}".strip(), modality)
                turn(m, t, "PLACE_ORDER", "CLARIFY", [item], ("STOCK", "|".join(x for x in (code, colour, size) if x))); reply(t, "Sorry, that one is sold out.")
            elif kind == "unknown":
                ask = rnd.choice(UNKNOWN)
                m = msg("IN", t, f"Do you sell {ask}?", modality)
                turn(m, t, "PLACE_ORDER", "CLARIFY", [{"mention": ask, "qty": 1}], ("PRODUCT", ask)); reply(t, "We don't have that, sorry.")
            elif kind == "not_served":
                place = rnd.choice(NOT_SERVED)
                m = msg("IN", t, f"Can you deliver to {place}?", modality)
                turn(m, t, "ASK_QUESTION", "CLARIFY", missing=("NOT_SERVED", place)); reply(t, f"We don't deliver to {place} yet.")
            else:
                if rnd.random() < 0.4:
                    m = msg("IN", t, f"How much is the {pname.lower()}?", modality)
                    turn(m, t, "ASK_QUESTION", "ANSWER_QUESTION", [item]); reply(t, f"The {pname} is GHS {price // 100}.")
                    t += timedelta(minutes=rnd.randint(1, 20))
                own = rnd.random() < 0.6
                region = rnd.choice(REGIONS_OWN if own else REGIONS_BUS)
                fee = rnd.choice([2000, 3000]) if own else 2500
                oid = str(uuid.uuid4())
                total = price + fee
                outcome = rnd.choices(["confirm", "abandon", "superseded"], weights=[62, 30, 8])[0]
                confirmed_at = t + timedelta(minutes=rnd.randint(1, 15))
                status = "PENDING_CONFIRMATION"
                events = [(None, "PENDING_CONFIRMATION", "AGENT", None, t)]
                if outcome == "superseded":
                    status = "CANCELLED"
                    events.append(("PENDING_CONFIRMATION", "CANCELLED", "AGENT", "superseded", t + timedelta(minutes=2)))
                elif outcome == "confirm":
                    events.append(("PENDING_CONFIRMATION", "CONFIRMED", "CUSTOMER", None, confirmed_at))
                    status = "CONFIRMED"
                    age = (now - confirmed_at).days
                    if age >= 1 and rnd.random() < 0.85:
                        sent = confirmed_at + timedelta(hours=rnd.randint(3, 20))
                        events.append(("CONFIRMED", "OUT_FOR_DELIVERY", "SELLER", None, sent)); status = "OUT_FOR_DELIVERY"
                        if age >= 2 and rnd.random() < 0.9:
                            events.append(("OUT_FOR_DELIVERY", "DELIVERED", "SELLER", None, sent + timedelta(hours=rnd.randint(2, 30)))); status = "DELIVERED"
                    elif rnd.random() < 0.06:
                        events.append(("CONFIRMED", "CANCELLED", "SELLER", "customer changed their mind", confirmed_at + timedelta(hours=2))); status = "CANCELLED"
                last = events[-1][4]
                sql.append(insert("customer_order", {
                    "id": oid, "business_id": shop, "customer_id": cid, "status": status, "delivery_location": region,
                    "delivery_region": region, "delivery_by_bus": not own, "delivery_fee_minor": fee, "total_minor": total,
                    "created_at": t, "updated_at": last}))
                sql.append(insert("order_item", {"id": str(uuid.uuid4()), "business_id": shop, "order_id": oid, "variant_id": vid,
                                                 "qty": 1, "unit_price_minor": price}))
                for frm, to, actor, reason, at in events:
                    sql.append(insert("order_event", {"id": str(uuid.uuid4()), "business_id": shop, "order_id": oid, "from_status": frm,
                                                      "to_status": to, "actor": actor, "reason": reason, "created_at": at}))
                m = msg("IN", t, f"I want the {pname.lower()} {colour or ''} {size or ''}, deliver to {region}".strip(), modality)
                turn(m, t, "PLACE_ORDER", "PROPOSE_ORDER", [item], order=oid)
                reply(t, f"{pname}: GHS {price // 100}, delivery GHS {fee // 100}. Total GHS {total // 100}. Confirm?")
                if outcome == "confirm":
                    m = msg("IN", confirmed_at, "Yes", "BUTTON_REPLY"); turn(m, confirmed_at, None, "CONFIRM_ORDER", order=oid)
                    reply(confirmed_at, "Thank you! Your order is confirmed.")
                    if status in ("OUT_FOR_DELIVERY", "DELIVERED") and rnd.random() < 0.5:
                        sql.append(insert("payment", {"id": str(uuid.uuid4()), "business_id": shop, "order_id": oid, "provider": "MANUAL",
                                                      "provider_ref": str(uuid.uuid4()), "amount_minor": total, "status": "RECEIVED",
                                                      "raw": json.dumps({"method": "MoMo", "note": "demo"}), "created_at": last}))
            if rnd.random() < 0.06:
                ht = t + timedelta(minutes=5)
                sql.append(insert("handoff", {"id": str(uuid.uuid4()), "business_id": shop, "customer_id": cid,
                                              "reason": rnd.choice(HANDOFF_REASONS), "created_at": ht,
                                              "resolved_at": None if day < 2 else ht + timedelta(hours=1)}))
    sql.append("COMMIT;")
    psql(a.db, "\n".join(sql))
    customers = psql(a.db, f"SELECT count(*) FROM customer WHERE {demo};")
    orders = psql(a.db, f"SELECT count(*) FROM customer_order WHERE customer_id IN (SELECT id FROM customer WHERE {demo});")
    print(f"Demo data in shop {shop}: {customers} customers, {orders} orders.")


if __name__ == "__main__":
    main()
