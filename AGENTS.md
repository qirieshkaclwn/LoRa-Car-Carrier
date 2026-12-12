# LoRa Car project rules

## Versioning and compatibility

1. Always keep `versionCode` strictly increasing.
2. Follow semantic versioning for `versionName`:
   - **PATCH** (`1.5.0` -> `1.5.1`): backward-compatible fixes.
   - **MINOR** (`1.5.0` -> `1.6.0`): backward-compatible features.
   - **MAJOR** (`1.5.0` -> `2.0.0`): any compatibility break.
3. A change is compatibility-breaking if old and new Android clients, firmware,
   or test tools can no longer safely exchange data. This includes changes to:
   - the on-air packet format, magic/version, field layout or size limits;
   - encryption context, key derivation or authentication rules;
   - audio codec, codec mode selection, frame sizes or timing;
   - BLE GATT UUIDs, KISS framing or radio profile semantics;
   - call/channel state machine messages or their meaning.
4. For a compatibility break:
   - bump the major `versionName` and `versionCode`;
   - bump the protocol magic/version so incompatible peers reject each other;
   - update every client, firmware component, PC tool and document in the same change;
   - state in the commit message and README that all devices must be updated together.
5. Never keep an old protocol version silently accepting a new incompatible
   payload. It must fail explicitly or remain waiting, never decode garbage.
