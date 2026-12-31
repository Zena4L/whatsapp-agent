# Evaluation data: voice notes and text orders

The Phase 1 harness measures how well the system understands real orders, especially mixed English/Twi voice notes. It needs real samples: target **≥ 50 voice notes (aim for 100) and ≥ 50 text orders**.

> **Status:** format final (P1.1). Consent wording is a draft: have it checked as part of P8.1 (Ghana Data Protection Act, 2012 (Act 843) / Data Protection Commission).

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

## Running the eval

```bash
./scripts/ollama-models.sh                 # once: create the 8k-context model aliases
./eval/scripts/make-synthetic-audio.sh     # once: generate audio for the synthetic voice samples
./eval/run                                 # config a on eval/synthetic
./eval/run --eval.run=a,c                  # several configs (defined in src/main/resources/application-eval.yml)
./eval/run --eval.data=eval/data           # your real samples (git-ignored)
```

Results go to `eval/results/<timestamp>.csv` (one row per sample × config) and `.md` (summary: order-level and field-level accuracy for voice and text separately, p50/p95 latency per stage, confidence calibration, failures). `eval/results/` is git-ignored because real transcripts are personal data.

Per shop type (Phase C.6): `eval/presets/<type>/` holds a few made-up text orders for each sample shop in `eval/catalogs/<type>.json` (food, hair and beauty, services, electronics, pre-order). `./eval/run-presets` runs each set against its catalog (extra arguments such as `--eval.run=a,c` are passed on).

Two sample sets:
- `eval/synthetic/`: committed, made-up orders against `eval/catalog.json`; voice audio generated with macOS text-to-speech. Good for checking the pipeline, **not** for judging accuracy on real Ghanaian voices.
- `eval/data/`: real samples, git-ignored. Same format.

## Dataset format

```
eval/<set>/<id>/
  meta.json        # ground truth + consent
  audio.ogg        # voice note as received from WhatsApp (Ogg/Opus); voice samples only
  text.txt         # text order; text samples only
  speech.txt       # synthetic voice samples only: the script fed to text-to-speech
```

The folder name must equal `id`. Samples whose `consent.given` is not `true` are skipped, never scored.

`meta.json`:

```json
{
  "id": "v0001",
  "modality": "VOICE_NOTE",
  "consent": { "given": true, "date": "2027-01-05", "method": "whatsapp-message" },
  "contains_pii": false,
  "language_mix": ["en", "tw"],
  "expected": {
    "intent": "PLACE_ORDER",
    "items": [
      { "productId": "SNK-AIR", "variant": "black", "size": "42", "qty": 2 }
    ],
    "delivery": { "location": "Madina", "time": "Saturday afternoon" }
  },
  "notes": "background traffic noise"
}
```

- `modality`: `VOICE_NOTE` or `TEXT`.
- `intent`: `PLACE_ORDER`, `ASK_QUESTION`, `CHANGE_ORDER`, `ORDER_STATUS` or `OTHER`.
- `items`: use catalog ids and the catalog's spelling of variant and size; `null` when the customer didn't say it. `qty` is 1 if no number was said. Items are only scored for `PLACE_ORDER` and `CHANGE_ORDER`.
- `delivery.location` is scored per field; `delivery.time` is recorded but not scored yet.

`expected` is written by a person listening carefully. It is the ground truth the harness scores against.

## How scoring works

- **Order-level correct:** intent right, and (for orders/changes) every item's product, variant, size and quantity right, with no extra items. Item order doesn't matter.
- **Field-level:** each field counted separately; extra items count against `item.product`.
- **Confidence calibration:** order-level accuracy within each confidence band (< 0.3, 0.3–0.6, ≥ 0.6), to tune the P4.2 thresholds.
