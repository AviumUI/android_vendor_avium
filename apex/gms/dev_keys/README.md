# Development / Test Signing Keys ONLY

These keys (`org.avium.gms.dev.*`) exist solely so community / local Vanilla builds
can compile the `org.avium.gms.core` and `org.avium.gms.apps` stub APEXes out of the box
without requiring private release keys.

**DO NOT use these keys for official or public releases.**
For official updatable releases matching `AviumUI/avium_gms_apex`, place your out-of-tree
private keys in `vendor/avium-priv/keys/gms_apex` (or set `AVIUM_GMS_APEX_KEYS_DIR`).
