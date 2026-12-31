# Manual testing (no Meta account needed)

You chat with the app from your terminal as if you were a WhatsApp customer. `scripts/dev-chat.py` plays Meta's part: it sends your messages to the app as signed webhooks and runs a fake Graph API that catches the app's replies. Nothing reaches real WhatsApp numbers. When Meta setup (P2.0) is done, the same flows can be tried from a real phone.

## 1. Start the dependencies

```bash
docker compose up -d
```

```bash
./scripts/ollama-models.sh
```

## 2. Start the app (terminal 1)

```bash
./scripts/dev-chat-app.sh
```

This builds the jar if the source changed, then starts the app on :8081 with the agent on. It sends replies to the fake Graph API on :8099 and uses the `-8k` model aliases. The first run seeds a dev shop from `eval/catalog.json`: 6 products, 5 in stock per variant, and a GHS 25 delivery fee. Wait for `Started OrderAssistantApplicationKt`.

The WhatsApp settings it uses are fixed, dev-only values. They override `.env`, so your real Meta values are never used.

## 3. Chat (terminal 2)

```bash
python3 scripts/dev-chat.py
```

Type messages. When the shop sends buttons or a list, its options are numbered, so type the number to tap one. `/new` makes you a new customer with a fresh conversation, and `/quit` exits. Replies take a few seconds to tens of seconds, because the models run locally.

## What to try

| Try | Expected |
|---|---|
| `hello` | Greeting that names the shop and what it can do |
| `how much are the air sneakers?` | GHS 350, with colours and sizes from the DB |
| `do you deliver to Kasoa?` | An answer based on the delivery areas |
| `I want 2 black air sneakers size 42, deliver to Madina` | Order summary: GHS 700 + GHS 25 delivery = GHS 725, with Confirm / Change buttons |
| `I want sneakers` | A follow-up question for what's missing (colour, size, area), often as a list |
| Tap **Yes, confirm** (or type `yes`) | Confirmed, with the total; stock is reserved |
| `make it 3 instead` before confirming | A new summary; the old proposal is cancelled |
| `when will my order come?` | Status read from the DB ("confirmed, waiting for payment") |
| `I want to talk to a person` | Hand-off message |
| `write me a poem` | Polite redirect back to the shop |
| Twi or Pidgin, e.g. `me pɛ sneakers black 2` | Understood like English |
| `I want 10 bob wigs natural black, deliver to Kasoa` | Asks the size, then says only 5 are left |
| `2 black air sneakers size 42, send to Market Circle, Takoradi` | Outside the shop's areas: "Sent by bus", the bus-station fee on the order, and "You pay the bus or driver when it arrives" |
| `I want 2 black air sneakers size 42` | Asks "What's your delivery address?" |
| then `/pin 6.6885,-1.6244 Adum` | The pin answers the address question without an LLM call (Adum, near Kumasi), then the order summary |

Known gaps at this stage:
- Voice notes get a "please type" reply. They're handled from Phase 4, and `dev-chat` only sends text anyway.
- Payment links are not built yet (Phase 5).

Run one app per database. Two apps on the same database share its message queue, so either one can pick up a message and the reply goes to that app's fake Graph API.

## Check the database

```bash
docker compose exec postgres psql -U orderassistant -d orderassistant
```

```sql
-- latest orders
SELECT status, total_minor / 100.0 AS total_ghs, delivery_fee_minor / 100.0 AS fee_ghs, created_at
FROM customer_order ORDER BY created_at DESC LIMIT 5;

-- reserved stock in the dev shop
SELECT p.name, p.option_names, v.option_values, v.stock, v.reserved
FROM variant v JOIN product p ON p.id = v.product_id JOIN business b ON b.id = v.business_id
WHERE b.whatsapp_phone_number_id = 'DEV_PNID' AND v.reserved > 0;

-- the conversation as stored
SELECT direction, text, sent_at FROM message_log ORDER BY sent_at DESC LIMIT 10;
```

## Variations

- **Echo mode (Gate 2 check):** `AGENT_ENABLED=false WHATSAPP_ECHO_ENABLED=true ./scripts/dev-chat-app.sh`. Every message comes back as "You said: ...".
- **Other models:** `LLM_CHEAPEST_MODEL=qwen3-8b-8k:latest ./scripts/dev-chat-app.sh`.
- **Start the shop over:** the catalog is seeded only when the dev shop has no products, so stock and orders carry over between runs. To reset everything, run `docker compose down -v && docker compose up -d`. This wipes the whole local database.

## Seller console (Phase S)

With the app started by `./scripts/dev-chat-app.sh` (it turns on the manual connect form):

1. Open http://localhost:8081/console and create a shop (any email, password of 10+ characters).
2. **Connect WhatsApp**: under "Connect by hand", enter a made-up phone number id such as `100000000001`. Leave the token empty: the dev launcher's fake token is used.
3. **Shop profile**: type a name and watch the greeting preview change; add what you sell.
4. **Products & delivery**: add a product with up to 3 options of any name (Colour and Size, or Length and Texture for a wig, Storage for a phone), or import a CSV (there is a template link; extra options go in `option: <Name>` columns). Then ask for it in the test chat: the bot asks about each option by its name. Under "How is it sold?" try **Made to order** (ready in N days, an optional limit per day), **Pre-order** (arrives in N days or on a date, with a deposit %) or **One of a kind**; add details to ask for ("Message on the cake") and quantity prices ("6+ 20"). The proposal shows the details word for word, the timing, bulk prices and the deposit.
   - **Services (Phase C.3)**: set **Opening hours for bookings** (untick Closed for the days you work; "Bookings at the same time" is how many customers you serve at once), then add a product sold as **Service** with how long it takes and where (at the shop, at the customer's home, or either). In the test chat say "I want to book braids on Saturday": the bot lists free Saturday times (at least an hour ahead, up to two weeks out). Tap one, or type "Saturday 2pm". An at-shop booking asks for no address; a home visit asks for one in your delivery areas only. The proposal shows When and Where, and the order page shows the booking. With no opening hours the chat goes to you.

   Delivery (Phase D):
   - **Nationwide** (new shops start here): set the fee to take parcels to the bus station (0 if free). Buyers outside your areas pay the bus or driver on arrival.
   - **Only specific locations**: buyers elsewhere are told where you deliver.
   - **Your delivery areas**: e.g. Osu 20. For a nationwide shop these are the places your own rider covers.
   - In the test chat, order without an address: the agent asks for one. Try a full address (`Hse 15, Anaji, near the Shell station, Takoradi`), a spelling slip (`Takradi`), an address in one of your areas, and a made-up village. Each gets a priced proposal, or for a specific-locations shop a clear "we only deliver to ...". Asked twice without an answer, the seller takes over.
4a. **Kind of shop (Phase C.6)**: sign up as "Food and drinks" (or another type): Settings already has a cut-off, hand-off words and opening hours, Messages has a food greeting, and the product form starts as made to order with food examples. On Settings, "Kind of shop" → another type → "Fill in suggestions" fills only what you haven't set. To chat with a whole sample shop of one type, start the dev chat app on a fresh database with `DEV_SEED_CATALOG=eval/catalogs/services.json` (or food, hair_beauty, electronics, pre_order).
5. **Settings (Phase C.4)**: opening hours, and what happens outside them (keep taking orders, away message, or pass to you); minimum order, same-day cut-off, "confirm without asking under"; delivery, pickup or both (with the pickup address); MoMo, bank and pay-on-delivery details and a deposit %; hand-off words, "orders from" an amount, and how many times the same question is asked. In the test chat: with "Both", an order without an address asks "delivered or pick up?"; a minimum order asks what else to add; the confirmation lists your payment details; outside your hours the away rule applies (Ghana time).
5a. **Last price (Phase C.8)**: in the test chat, start an order and send "last price?" or "can you reduce it small": the reply says the prices are fixed (with any quantity prices the item has), and the order carries on. On Settings, "When a customer asks for a lower price" → "Pass the chat to me": the same message now goes to you (Conversations shows "Asked for a lower price"). "How much is it?" is a price question, not haggling.
6. **Messages (Phase C.5)**: give the assistant a name, tone, emoji and a sign-off; open a message (say "Order confirmed"), reword it and watch the preview; remove `{total}` and the preview says why it can't be saved. In the test chat, "hi" uses the name and a confirmation uses your wording, with the real total and the sign-off. "Reset to default" brings the old wording back.
7. **Test & go live**: order something in the test chat and tap "Yes, confirm". The checklist reaches 4 of 4, the order is cancelled and its stock given back. Then press **Go live**.
7. Chat with that shop from the terminal: `python3 scripts/dev-chat.py --phone-number-id 100000000001`.

Shops that are not live get no agent replies (the global `AGENT_ENABLED` must be on too).

## Voice notes in the test chat (P4.1)

The test chat has a microphone button next to Send. Tap it, speak as a customer, then tap it again to send (✕ drops the recording; it stops by itself after a minute). The note goes through the same listener as a WhatsApp voice note (`app.voice.model`, the shop's products and areas as spelling hints), and the agent answers the transcript.

- Use your own Chrome, Safari or Firefox on `http://localhost:8081/console/test` and allow the microphone when asked. The microphone is blocked inside the Claude app's browser pane.
- Each voice bubble shows what was heard and how long listening took ("Heard in 1.2 s"), with a player for your own recording, so you can compare what you said with what the bot understood.
- Things worth trying: quantities ("I want two black sneakers"), Twi or Pidgin, a place name, background noise, and a recording with no speech at all (you should get "Sorry, I couldn't make out that voice note…", never an order).
- Transcripts are kept on `audio_asset` and in `message_log.text`; the audio itself is not stored yet:
  ```bash
  docker compose exec -T postgres psql -U orderassistant -d orderassistant -c "SELECT created_at, size_bytes, transcript FROM audio_asset ORDER BY created_at DESC LIMIT 5"
  ```
- Ollama must be running with `gemma4-e4b-8k` (`./scripts/ollama-models.sh`). `VOICE_ENABLED=false` turns listening off.

## Photos in the test chat (Phase C.7)

1. On **Products & delivery**, edit a product and upload a photo in "Photo and Status link" (JPEG or PNG, under 8 MB). The product list shows a small thumbnail. With a WhatsApp number connected, the same card gives a tap-to-order caption to paste under a Status post.
2. In the test chat, tap the camera button next to Send and pick a picture. Text in the box goes with it as the caption.
   - A photo of a product you uploaded (a screenshot or a different angle works): "Matched: …" on the bubble, and the reply gives its price and options from your list. Then "I want it in red" orders that product.
   - Something you don't sell: "Not sure…" or "Didn't match any product", and a list to pick from.
   - With a caption that names a product ("how much is the tote?"), the caption is answered as usual.
3. Paste a product's code in brackets, for example "Hi! I'd like to order Maxi dress (DRS-MAXI)": the bot goes straight to that product.

Ollama must be running with `gemma4-e4b-8k`. `VISION_ENABLED=false` turns photo matching off. Customer photos are not stored; `photo_match` keeps only the hash and the result.

## Shop pages (Phase I)

Once a shop is live, the console opens on **Overview** and the left menu gains Overview, Conversations, Orders,
Customers and Insights. To see them full, give your shop 30 days of made-up data (local database only):

```bash
python3 scripts/seed-insights-demo.py --email you@shop.test
```

`--clear` removes it again. Names are invented and numbers are `23300xxxxxxx`, which no real Ghana number can be (data seeded before 2026-12-31 used `2332000…` and must be removed by hand). What to check:

1. **Overview**: switch Today / 7 days / 30 days; the tiles compare with the period before. "Needs your attention"
   refreshes every 30 s. "Today's summary" is the text the daily WhatsApp summary sends.
2. **Conversations**: under each customer message, what the bot understood. **Take over**, then send a message from
   `dev-chat.py`: the bot stays quiet (the app log says "Bot paused"). Reply from the console: it arrives in dev-chat.
   **Hand back to bot** and the bot answers the next message. Outside 24 hours of the customer's last message the reply
   box is closed (a WhatsApp rule).
3. **Orders**: tabs by status, filters, and an order page with its history. Mark out for delivery, delivered (stock
   leaves the shelf), cancel with a reason (reserved stock comes back), record a cash or MoMo payment (Part paid / Paid).
   "Tell the customer" sends a short note written by the app, inside the 24-hour window only.
4. **Customers**: filters (ordered, asked only, repeat, tag, last contact); a customer page with stats, one history of
   messages, order steps and hand-offs, tags (suggested from ones you've used) and private notes.
5. **Insights**: prices waiting for a yes, with **Follow up** (the price again with Yes / Change buttons), sold-out
   demand with a rough missed amount, things asked for that you don't sell, places you don't deliver to, and why the bot
   handed over.
6. **Downloads**: Orders, Customers and Insights each have a CSV button. Open the files in Excel or Google Sheets.
7. **Daily summary**: Shop profile → Daily summary on WhatsApp. It is only sent when `SUMMARY_ENABLED=true`, after
   Meta approves the template (docs/META_SETUP.md section 5).

To try the live chat parts against a shop you made in the console, connect it by hand with a made-up phone number id
(see above) and point dev-chat at it: `python3 scripts/dev-chat.py --phone-number-id <that id>`. If something already
uses port 8081, start the dev app with `SERVER_PORT=8083 DEV_CHAT_GRAPH_PORT=8098 ./scripts/dev-chat-app.sh` and run
`python3 scripts/dev-chat.py --app http://localhost:8083 --graph-port 8098 ...`.

## Automated checks

```bash
./mvnw test
```

```bash
./eval/run --eval.run=a,c
```

`./mvnw test` runs the unit and integration tests (needs Docker). The eval scores intent extraction on the synthetic set; see `eval/README.md`.
