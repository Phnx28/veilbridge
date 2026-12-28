# Third-party notices

## CluvexStudio Aether (vendored unmodified in this repository)

- Source: https://github.com/CluvexStudio/Aether
- Binary tracked at `jniLibs/arm64-v8a/libaether.so` (and fetchable/verifiable via `tools/fetch_aether.py`): `v2.5.0`, archive `aether-android-arm64.tar.gz` (pinned SHA-256 `24e5ada7cab528da4c876c6686c3b67f3500a70e4a146139f18a620800c12c5f`).
- License: GNU Affero General Public License v3.0 (AGPL-3.0), plus its bundled third-party notices. `tools/fetch_aether.py` places upstream license texts into `app/assets/licenses/` so `build.sh` packages them into local APKs.
- Corresponding Source: unmodified upstream source at tag `v2.5.0` on the repository linked above. This project does not modify the engine source or binary.
- Trademark: the name "Aether" and related logos are trademarks of CluvexStudio and are subject to upstream `TRADEMARK.md`. CluvexStudio's policy requires derivative clients to use a different name and branding without prior written permission. That is why this project and app use the **VeilBridge** name. VeilBridge is not endorsed by or affiliated with CluvexStudio.

## WireGuard Android tunnel (`lib/tunnel.aar`)

- Project: https://www.wireguard.com/ and https://git.zx2c4.com/wireguard-android/
- License: Apache License 2.0 (full text in `lib/LICENSE-tunnel-apache2.txt`). Unmodified AAR.
- Pinned SHA-256 (verified by `build.sh`): `2b9c16db026496123e4db695d26d03d1958a201096c7c4c89b21077dc70f3119`.
- Version metadata: not recorded inside the AAR's `aar-metadata.properties` (manifest copyright 2017–2025 WireGuard LLC).

## AndroidX Annotation and Collection

- `androidx.annotation:annotation-jvm:1.8.2` and `androidx.collection:collection:1.1.0`, fetched from Google's Maven repository (`https://dl.google.com/dl/android/maven2/...`) by `build.sh` when absent.
- License: Apache License 2.0.

## Hotspot Shield interoperability

- VeilBridge's Hotspot Shield API and WireGuard client code is original code for protocol interoperability. "Hotspot Shield" is a trademark of its owner and is used here only to describe protocol compatibility.

## FDeghy Iran-v2ray-rules (optional runtime download, not vendored)

- Source: https://github.com/FDeghy/Iran-v2ray-rules
- File optionally downloaded when the user taps **Update geo rules** in Settings: `amnezia-ir-ipv4.json` from the latest GitHub release. Used only for optional IPv4 bypass routing.

## Be Vietnam Pro

- Bundled files: `app/res/font/bevietnampro_regular.ttf`, `bevietnampro_medium.ttf`, `bevietnampro_semibold.ttf`, and `bevietnampro_bold.ttf`.
- Source: https://github.com/google/fonts/tree/main/ofl/bevietnampro
- Copyright 2021 The Be Vietnam Pro Project Authors (https://github.com/bettergui/BeVietnamPro).
- License: SIL Open Font License 1.1. Full text: `app/assets/licenses/bevietnampro-OFL.txt`.

## Instrument Serif

- Bundled files: `app/res/font/instrumentserif_regular.ttf` and `instrumentserif_italic.ttf`.
- Source: https://github.com/google/fonts/tree/main/ofl/instrumentserif
- Copyright 2022 The Instrument Serif Project Authors (https://github.com/Instrument/instrument-serif).
- License: SIL Open Font License 1.1. Full text: `app/assets/licenses/instrumentserif-OFL.txt`.

## Material Icons

- Some filled vector path data in `app/res/drawable/ic_*.xml` comes from Material Icons: https://github.com/google/material-design-icons
- License: Apache License 2.0. Full text: `app/assets/licenses/material-icons-LICENSE.txt`.
