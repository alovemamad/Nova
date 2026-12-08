`libfxcore.so` is the headless Firefox VPN core binary built from `armanlife/arman-vpn-client` for Nova VPN.
Arguments: `-data-dir <dir> -listen <host:port> -country <""|fastest|CC> -transport <h2|h3|h1> -ip-version <auto|dual|ipv6_first|ipv4|ipv6> [-upstream <host:port>] [-off] [-verbose]`.
It writes a private loopback API token into `local-api.token` and prints `FXCORE_READY <host:port>` to stdout once the API is ready.
