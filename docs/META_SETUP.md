# Meta / WhatsApp Cloud API setup (P0.7)

Goal: a developer app with the WhatsApp product, using Meta's **free test number**, a permanent token, and a webhook pointing at this machine. **Don't register any real seller number** at this stage.

> Meta's dashboard changes often. These steps were written 2026-12-31 from general knowledge of the flow. If a screen looks different, follow Meta's current "Get started" guide for the WhatsApp Cloud API and update this file.

You (the human) do these steps; Claude doesn't enter credentials or accept Meta's terms.

## 1. Developer app + test number

1. Go to developers.facebook.com → **My Apps** → **Create app**.
2. Pick the use case for connecting with customers through WhatsApp (business app type). Link it to a Meta Business portfolio (create one if needed).
3. In the app, open **WhatsApp → API Setup**. Meta gives you:
   - a **test phone number** (free, can message up to 5 verified recipients)
   - a **temporary access token** (expires in ~24 h; only for the first test)
   - the **Phone number ID** and **WhatsApp Business Account ID**
4. Under "To", add your own phone number as a recipient and verify it with the code Meta sends.
5. Click **Send message** to send the `hello_world` template to your phone. ✅ This is the Gate 0 check: you should receive it on WhatsApp.

Put these in `.env` (copied from `.env.example`):

```
WHATSAPP_PHONE_NUMBER_ID=...
WHATSAPP_BUSINESS_ACCOUNT_ID=...
WHATSAPP_GRAPH_API_VERSION=...    # the version shown in the API Setup sample request, e.g. v2x.0
```

## 2. Permanent system-user token

The temporary token expires, so the app needs a system-user token.

1. business.facebook.com → **Business settings** → **Users → System users** → **Add** (role: Admin).
2. **Assign assets**: the app (full control) and the WhatsApp Business Account (full control).
3. **Generate token** for the app, expiry **Never**, with permissions:
   - `whatsapp_business_messaging`
   - `whatsapp_business_management`
4. Copy it into `.env` as `WHATSAPP_ACCESS_TOKEN`. It's shown only once. Store it in your password manager too.

## 3. App secret

App dashboard → **App settings → Basic** → **App secret** → copy into `.env` as `WHATSAPP_APP_SECRET`. Used to check the `X-Hub-Signature-256` header on webhooks (P2.3).

## 4. Webhook (done in Phase 2, when the endpoint exists)

1. Pick a random verify token and put it in `.env` as `WHATSAPP_VERIFY_TOKEN`.
2. Start the app (port 8081) and a tunnel:
   ```bash
   cloudflared tunnel --url http://localhost:8081
   ```
   It prints an `https://<random>.trycloudflare.com` URL. That URL changes every run; set up a named tunnel later if that becomes annoying.
3. App dashboard → **WhatsApp → Configuration → Webhook** → **Edit**:
   - Callback URL: `https://<tunnel-host>/webhooks/whatsapp`
   - Verify token: the same `WHATSAPP_VERIFY_TOKEN`
4. **Subscribe** to the `messages` webhook field.

## 5. Daily summary template (Phase I.9, your step)

The seller's evening summary is a business-initiated message, so WhatsApp only delivers it as an approved template.
The app sends it only when `SUMMARY_ENABLED=true`; keep that `false` until the template below is approved.

1. WhatsApp Manager → **Message templates** → **Create template**. Category **Utility**, name `daily_summary`
   (or set `SUMMARY_TEMPLATE_NAME`), language **English** (`en`, or set `SUMMARY_TEMPLATE_LANGUAGE`).
2. Body, exactly (the app fills the eight values; it is `DailySummary.TEMPLATE_BODY` in the code):

   ```
   {{1}} today ({{2}}): {{3}} messaged you and {{4}} confirmed, worth {{5}}. Still unpaid: {{6}}. To send out: {{7}}. {{8}}
   ```

   Sample values for review: `Ama's Closet`, `Thu 31 Dec`, `12 people`, `3 orders`, `GHS 1350`, `2 orders, GHS 925`,
   `2 orders`, `Needs you: 2 chats waiting for you.`
3. Once it shows **Active**, set `SUMMARY_ENABLED=true` and restart. Each seller turns it on in **Shop profile →
   Daily summary** and picks the hour; it goes to the "talk to a person" phone on that page.

## Not now

- Registering a real phone number, business verification, display-name approval: Phase 9 (P9.4).
- Embedded Signup / Coexistence for sellers: Phase 7 (P7.2).
- Submitting message templates: P5.5, and only after you approve the drafts.
