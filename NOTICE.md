# Third-Party Notices

**Nova VPN** is licensed under the **GNU Affero General Public License v3.0 or later (AGPL-3.0-or-later)**.

Nova VPN incorporates or adapts components from the following open-source projects:

- **Aether (`libaether.so`, `libpsiphon.so`, `liblyrebird.so`)**
  - Repository: https://github.com/CluvexStudio/Aether
  - Pinned CI Commit: `88393a60b4976f334446ce59f125fa7426fa4ec7`
  - License: GNU Affero General Public License v3.0 (AGPL-3.0)

- **Arman VPN Client (`libfxcore.so`)**
  - Repository: https://github.com/armanlife/arman-vpn-client
  - Pinned CI Commit: `984fcea2a2380bb9f591a52d60accb70f5726a7d`
  - License: GNU General Public License v3.0 (GPL-3.0)

- **8VPN (Firefox VPN UI & `fxcore` orchestration patterns adapted)**
  - Repository: https://github.com/clubapp8/8vpn
  - License: GNU Affero General Public License v3.0 (AGPL-3.0)

- **sing-box (`libbox.aar`)**
  - Repository: https://github.com/SagerNet/sing-box
  - Version: `v1.12.25` (GitHub Actions CI `.github/workflows/android-ci.yml`) / `v1.14.0` (`scripts/build-libbox.sh`)
  - License: GNU General Public License v3.0 or later (GPL-3.0-or-later)

- **hev-socks5-tunnel (`hev-socks5-tunnel.aar`)**
  - Repository: https://github.com/heiher/hev-socks5-tunnel
  - Version: `2.20.0`
  - License: MIT License

- **AndroidLiquidGlass (`io.github.kyant0:backdrop:1.0.6`)**
  - Repository: https://github.com/Kyant0/AndroidLiquidGlass
  - License: Apache License 2.0

- **Iran Routing Rule-Sets & Geo Resources**
  - Repositories: `Chocolate4U/Iran-sing-box-rules`, `Chocolate4U/Iran-v2ray-rules`, `bootmortis/sing-geosite`, `bootmortis/iran-hosted-domains`

To download the full upstream license texts locally into `LICENSE` and `THIRD_PARTY_LICENSES/`, run:

```bash
./scripts/fetch-licenses.sh
```

> **Disclaimer:** Nova VPN is an independent, unofficial client and is not affiliated with, endorsed by, or sponsored by Mozilla. Firefox and Mozilla are trademarks of the Mozilla Foundation.
