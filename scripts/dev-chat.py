#!/usr/bin/env python3
"""Chat with the locally running app as if you were a WhatsApp customer. No Meta account needed.

It plays both sides of the WhatsApp Cloud API:
  - sends your messages to the app as signed webhooks (like Meta would), and
  - runs a fake Graph API that catches the app's replies and prints them.

Start the app for it first, in another terminal:
    ./scripts/dev-chat-app.sh
then:
    python3 scripts/dev-chat.py

Type a message and press Enter. When a reply has buttons or a list, its options are numbered:
type the number to tap one. Commands: /new (become a new customer), /quit,
/pin LAT,LNG [name] (share a location pin, e.g. /pin 4.8982,-1.7603 Market Circle).
Nothing here talks to Meta or to real numbers.
"""
# Dev-only webhook signing secret; scripts/dev-chat-app.sh starts the app with the same value.
DEV_CHAT_SECRET = "local-dev-chat-secret"

import argparse, hashlib, hmac, http.server, itertools, json, os, queue, random, threading, time, urllib.error, urllib.request

def load_dotenv(path=".env"):
    """Read KEY=value lines (inline # comments allowed) without overriding the environment."""
    if not os.path.exists(path):
        return
    for line in open(path):
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        value = value.split(" #", 1)[0].strip().strip('"').strip("'")
        os.environ.setdefault(key.strip(), value)

replies = queue.Queue()
wamid_counter = itertools.count(1)

class FakeGraph(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        try:
            replies.put(json.loads(body))
        except ValueError:
            pass
        out = json.dumps({"messages": [{"id": f"wamid.DEVOUT{next(wamid_counter)}"}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(out)

    def do_GET(self):
        # The console's "connect by hand" asks Meta whether a token controls a number (SEC.8); here, any number does.
        number_id = self.path.split("?", 1)[0].rstrip("/").rsplit("/", 1)[-1]
        out = json.dumps({"id": number_id, "display_phone_number": "+233 00 000 0000", "verified_name": "Dev shop"}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(out)

    def log_message(self, *args):
        pass

def show(reply):
    """Print one outbound message; return the tappable options as (id, title) pairs."""
    kind = reply.get("type")
    if kind == "text":
        print(f"\nshop> {reply['text']['body']}")
        return []
    if kind == "interactive":
        inter = reply["interactive"]
        print(f"\nshop> {inter['body']['text']}")
        action = inter.get("action", {})
        if "buttons" in action:
            options = [(b["reply"]["id"], b["reply"]["title"], "button") for b in action["buttons"]]
        else:
            options = [(r["id"], r["title"], "list") for s in action.get("sections", []) for r in s["rows"]]
        for i, (_, title, _) in enumerate(options, 1):
            print(f"   [{i}] {title}")
        return options
    print(f"\nshop> ({kind} message) {json.dumps(reply)[:200]}")
    return []

def send(args, secret, customer, message):
    msg = {"from": customer, "id": f"wamid.DEVIN{int(time.time() * 1000)}", "timestamp": str(int(time.time())), **message}
    body = json.dumps({"object": "whatsapp_business_account", "entry": [{"id": "DEV_WABA", "changes": [{"field": "messages", "value": {
        "messaging_product": "whatsapp",
        "metadata": {"display_phone_number": "233200000000", "phone_number_id": args.phone_number_id},
        "contacts": [{"profile": {"name": "Dev Customer"}, "wa_id": customer}],
        "messages": [msg]}}]}]}).encode()
    sig = hmac.new(secret.encode(), body, hashlib.sha256).hexdigest()
    req = urllib.request.Request(f"{args.app}/webhooks/whatsapp", body,
                                 {"Content-Type": "application/json", "X-Hub-Signature-256": "sha256=" + sig})
    urllib.request.urlopen(req, timeout=10).read()

def collect(timeout, quiet):
    """Wait for the first reply, then keep printing any that follow within `quiet` seconds."""
    options, deadline, got = [], time.time() + timeout, False
    while True:
        wait = (deadline - time.time()) if not got else quiet
        if wait <= 0:
            break
        try:
            reply = replies.get(timeout=wait)
        except queue.Empty:
            break
        got = True
        options = show(reply) or options
    if not got:
        print(f"\n(no reply in {timeout:.0f}s: check the app terminal for errors)")
    return options

def parse_pin(text):
    """'/pin 4.89,-1.76 Market Circle' -> (4.89, -1.76, 'Market Circle'); None if it isn't a valid pin."""
    if not text.startswith("/pin "):
        return None
    coords, _, name = text[5:].strip().partition(" ")
    try:
        lat, lng = (float(v) for v in coords.split(","))
    except ValueError:
        return None
    if not (-90 <= lat <= 90 and -180 <= lng <= 180):
        return None
    return lat, lng, name.strip() or None


def main():
    load_dotenv()
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--app", default=f"http://localhost:{os.environ.get('SERVER_PORT', '8081')}")
    p.add_argument("--graph-port", type=int, default=8099, help="port of the fake Graph API (the app's graph-base-url)")
    p.add_argument("--phone-number-id", default=os.environ.get("DEV_CHAT_PHONE_NUMBER_ID", "DEV_PNID"))
    p.add_argument("--customer", help="customer number; default: a random fake 23300xxxxxxx number (no real Ghana number starts 2330)")
    p.add_argument("--timeout", type=float, default=120, help="seconds to wait for a reply (local LLMs are slow)")
    args = p.parse_args()

    secret = DEV_CHAT_SECRET

    try:
        server = http.server.ThreadingHTTPServer(("127.0.0.1", args.graph_port), FakeGraph)
    except OSError:
        raise SystemExit(f"Port {args.graph_port} is in use: another dev-chat is probably running (only one at a time). "
                         f"Close it, or find what holds the port with: lsof -iTCP:{args.graph_port} -sTCP:LISTEN")
    threading.Thread(target=server.serve_forever, daemon=True).start()

    new_customer = lambda: f"23300{random.randint(1000000, 9999999)}"
    customer = args.customer or new_customer()
    print(f"Fake Graph API on http://localhost:{args.graph_port} | app {args.app} | shop {args.phone_number_id} | you are {customer}")
    print("Type a message. Numbers tap buttons/list rows. /pin LAT,LNG [name] = send a location. /new = new customer, /quit = exit.")

    options = []
    while True:
        try:
            text = input("\nyou> ").strip()
        except (EOFError, KeyboardInterrupt):
            print()
            break
        if not text:
            continue
        if text == "/quit":
            break
        if text == "/new":
            customer, options = new_customer(), []
            print(f"(you are now {customer})")
            continue
        pin = parse_pin(text)
        if text.startswith("/pin") and pin is None:
            print("(usage: /pin LAT,LNG [name], e.g. /pin 6.6885,-1.6244 Adum)")
            continue
        if pin is not None:
            lat, lng, name = pin
            location = {"latitude": lat, "longitude": lng}
            if name:
                location["name"] = name
            message = {"type": "location", "location": location}
            print(f"(shared location {lat},{lng}{' ' + name if name else ''})")
        elif text.isdigit() and options and 1 <= int(text) <= len(options):
            opt_id, title, kind = options[int(text) - 1]
            if kind == "button":
                message = {"type": "interactive", "interactive": {"type": "button_reply", "button_reply": {"id": opt_id, "title": title}}}
            else:
                message = {"type": "interactive", "interactive": {"type": "list_reply", "list_reply": {"id": opt_id, "title": title}}}
            print(f"(tapped: {title})")
        else:
            message = {"type": "text", "text": {"body": text}}
        try:
            send(args, secret, customer, message)
        except urllib.error.HTTPError as e:
            print(f"(app answered HTTP {e.code}: was the app started with ./scripts/dev-chat-app.sh?)")
            continue
        except urllib.error.URLError as e:
            print(f"(can't reach the app at {args.app}: {e.reason})")
            continue
        options = collect(args.timeout, quiet=3)

if __name__ == "__main__":
    main()
