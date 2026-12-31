# Evaluation data: voice notes and text orders

The Phase 1 harness measures how well the system understands real orders, especially mixed English/Twi voice notes. It needs real samples: target **≥ 50 voice notes (aim for 100) and ≥ 50 text orders**.

> **Status:** draft (P0.9). The dataset format is finalised in P1.1. Have the consent wording checked as part of P8.1 (Ghana Data Protection Act, 2012 (Act 843) / Data Protection Commission).

## Rules

1. **Consent first, always.** Only collect a sample if the person who recorded or wrote it has agreed, using the wording below. No consent, no sample. This includes messages already sitting in a seller's chats.
2. **Never commit samples.** `eval/data/` is git-ignored. Keep the data on this machine (or an encrypted drive). Don't upload it to shared drives, chat groups or cloud AI tools.
3. **Collect as little as possible.** Keep only the audio or text and the order details. Don't record names, phone numbers or addresses in `meta.json`; use an area name (e.g. "Madina") instead of a house address. If a voice note says a full name or number, note `"contains_pii": true` so it can be excluded from anything shared.
4. **Withdrawal.** If someone withdraws, delete their samples and log the deletion (sample IDs only) in `eval/WITHDRAWALS.md` (local, not committed).
5. **Retention.** Delete all raw samples at the end of the pilot (Phase 8) unless people agreed to longer.

## Consent wording (draft)

Say or send this before collecting. Record the answer (yes/no + date) in the sample's `meta.json`.

**English**

> Hi! We're building a tool to help sellers like [seller] take WhatsApp orders without mistakes. Could we use your order message / voice note to test it? Only our small team will listen to or read it. We'll remove your name and number, won't share it with anyone else, and will delete it by [date]. You can say no, or change your mind any time; just tell us and we'll delete it. Is that okay?

**Twi** — *to be translated and checked by a native speaker before use.*

Ways to collect:
- **Pilot sellers' existing chats:** ask the customer with the message above before exporting anything. If you can't reach them, don't use it.
- **Role-play:** ask friends and family who speak Twi/English to record orders in their own words, using the sample catalog (`eval/catalog.json`). Same consent wording. Ask them to vary: accents, background noise, length, multi-item orders, unclear sizes, local place names.

## Dataset format (draft, finalised in P1.1)

```
eval/data/<id>/
  audio.ogg        # voice note as received from WhatsApp (Ogg/Opus); absent for text samples
  text.txt         # text order; absent for voice samples
  meta.json
```

`meta.json`:

```json
{
  "id": "v0001",
  "modality": "VOICE_NOTE",
  "consent": { "given": true, "date": "2027-01-05", "method": "whatsapp-message" },
  "contains_pii": false,
  "language_mix": ["en", "tw"],
  "duration_s": 14.2,
  "expected": {
    "intent": "PLACE_ORDER",
    "items": [
      { "product": "Air sneakers", "variant": "black", "size": "42", "qty": 2 }
    ],
    "delivery": { "location": "Madina", "time": "Saturday afternoon" }
  },
  "notes": "background traffic noise"
}
```

`expected` is written by a person listening carefully. It is the ground truth the harness scores against.
