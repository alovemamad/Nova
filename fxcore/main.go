// Adapted from armanlife/arman-vpn-client (GPL-3.0), core/mobile/mobile.go
//
// Command fxcore runs the Firefox VPN core headless, as a child process of the Nova VPN app.
//
// It is built inside the upstream core's module (the workflow copies this folder to
// core/cmd/fxcore), because the core keeps its packages under internal/.
//
// What it does:
//   - applies the few settings Nova VPN controls (listen address, location, transport, IP version),
//   - runs the service with a private, token-protected API on a free loopback port,
//   - prints "FXCORE_READY <host:port>" on standard output once that API answers,
//   - when -tun is set and -off is false, opens the core's TUN listener, writes tun2socks.yml
//     (mode 0600), and prints "FXCORE_TUN <absolute path> <mtu>",
//   - handles stdin commands: NET 1, NET 0, RESTART, TUN_CLOSE, DIRECT_APPS,
//   - stops on SIGTERM, or when its standard input ends (the app died), so no orphan stays behind.
//
// The log goes to standard error, which the app reads.
package main

import (
	"bufio"
	_ "embed"
	"flag"
	"fmt"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/armanlife/arman-vpn-client/core/internal/config"
	"github.com/armanlife/arman-vpn-client/core/internal/logx"
	"github.com/armanlife/arman-vpn-client/core/internal/securefile"
	"github.com/armanlife/arman-vpn-client/core/internal/service"
	"github.com/armanlife/arman-vpn-client/core/internal/tun"
)

// Root CAs the upstream servers chain to that older Android system stores lack.
//
//go:embed extra-roots.pem
var extraRoots []byte

const (
	// Android's updatable store (Android 10+), then the system one, then the roots the user added.
	apexCerts   = "/apex/com.android.conscrypt/cacerts"
	systemCerts = "/system/etc/security/cacerts"
	userCerts   = "/data/misc/keychain/certs-added"

	// What hev-socks5-tunnel waits for (tun2socksConfig), in milliseconds.
	// tunConnectTimeout bounds a connection through the proxy, which may first wake and connect to Mozilla.
	tunConnectTimeout = 30_000
	// tunIdleTimeout closes a TCP connection that carried nothing for a day.
	tunIdleTimeout = 24 * 60 * 60 * 1000
	// tunUDPIdleTimeout closes a UDP flow without packets for 2 minutes.
	tunUDPIdleTimeout = 2 * 60 * 1000
	// tunMaxSessions caps concurrent TCP/UDP sessions before the core's TUN listener limit.
	tunMaxSessions = 3000

	defaultTunMTU = 1500
)

// useAndroidRoots points Go's certificate checks at the roots Android trusts, plus extraRoots.
// A static Linux binary finds no roots on Android by itself. Go reads these variables once,
// at the first verification, so this runs first.
func useAndroidRoots(dataDir string) {
	if _, err := os.Stat(systemCerts); err != nil {
		return // not Android
	}
	file := filepath.Join(dataDir, "extra-roots.pem")
	if err := os.WriteFile(file, extraRoots, 0o600); err != nil {
		return
	}
	store := systemCerts
	if _, err := os.Stat(apexCerts); err == nil {
		store = apexCerts
	}
	_ = os.Setenv("SSL_CERT_DIR", strings.Join([]string{store, userCerts}, ":"))
	_ = os.Setenv("SSL_CERT_FILE", file)
}

// tun2socksConfig is hev-socks5-tunnel's configuration. DNS sent to the VPN's server (172.19.0.2)
// is answered by the library with fake addresses from tun.FakeNet(), so connections reach the
// proxy with the domain name. pipeline:true sends the SOCKS5 handshake in one go.
func tun2socksConfig(mtu int, listener, user, password string) (string, error) {
	host, port, err := net.SplitHostPort(listener)
	if err != nil {
		return "", err
	}
	network, netmask := tun.FakeNet()
	return fmt.Sprintf(`tunnel:
  mtu: %d
socks5:
  address: '%s'
  port: %s
  udp: udp
  pipeline: true
  username: '%s'
  password: '%s'
mapdns:
  address: 172.19.0.2
  port: 53
  network: %s
  netmask: %s
  cache-size: 10000
misc:
  connect-timeout: %d
  tcp-read-write-timeout: %d
  udp-read-write-timeout: %d
  max-session-count: %d
`, mtu, host, port, user, password, network, netmask, tunConnectTimeout, tunIdleTimeout, tunUDPIdleTimeout, tunMaxSessions), nil
}

func main() {
	dataDir := flag.String("data-dir", "", "data folder (required)")
	listen := flag.String("listen", "127.0.0.1:1819", "local SOCKS5 / HTTP proxy address")
	country := flag.String("country", "", `location: "" recommended, "fastest", or a country code`)
	transport := flag.String("transport", "h2", "h2 (HTTP/2), h3 (HTTP/3) or h1")
	ipVersion := flag.String("ip-version", "auto", "auto, dual, ipv6_first, ipv4 or ipv6")
	upstream := flag.String("upstream", "", "host:port of a local SOCKS5 proxy (Aether) that carries every connection to Mozilla")
	off := flag.Bool("off", false, "account and location management only: the proxy stays off")
	enableTun := flag.Bool("tun", false, "open core TUN listener and emit hev-socks5-tunnel YAML config")
	tunMTU := flag.Int("tun-mtu", defaultTunMTU, "default VPN TUN MTU when core tun.mtu is unset")
	forgetUpstream := flag.Bool("forget-upstream", false, "clear any persisted upstream proxy config before start")
	verbose := flag.Bool("verbose", false, "log more")
	flag.Parse()

	if strings.TrimSpace(*dataDir) == "" {
		fmt.Fprintln(os.Stderr, "fxcore: -data-dir is required")
		os.Exit(2)
	}
	if err := run(*dataDir, *listen, *country, *transport, *ipVersion, *upstream, *off, *enableTun, *tunMTU, *forgetUpstream, *verbose); err != nil {
		fmt.Fprintf(os.Stderr, "fxcore: %v\n", err)
		os.Exit(1)
	}
}

// dropStaleUpstream clears any previously persisted upstream proxy when running direct,
// when forgetUpstream is requested, or when the configured loopback upstream is unreachable.
func dropStaleUpstream(cfg *config.Config, upstream string, forget bool) string {
	if forget || upstream == "" {
		if cfg.Network.UpstreamProxyEnabled || cfg.Network.UpstreamProxy != "" {
			logx.Info("fxcore: dropStaleUpstream cleared persisted upstream=%s forget=%v", cfg.Network.UpstreamProxy, forget)
		}
		cfg.Network.UpstreamProxyEnabled = false
		cfg.Network.UpstreamProxy = ""
		cfg.Network.UpstreamProxyUsername = ""
		cfg.Network.UpstreamProxyPassword = ""
		return ""
	}
	conn, err := net.DialTimeout("tcp", upstream, 500*time.Millisecond)
	if err != nil {
		logx.Info("fxcore: dropStaleUpstream unreachable upstream=%s err=%s", upstream, logx.Err(err))
		cfg.Network.UpstreamProxyEnabled = false
		cfg.Network.UpstreamProxy = ""
		cfg.Network.UpstreamProxyUsername = ""
		cfg.Network.UpstreamProxyPassword = ""
		return ""
	}
	_ = conn.Close()
	return upstream
}

// freeLoopback checks if a loopback address is free to bind; if busy, returns a fresh free 127.0.0.1 port.
func freeLoopback(addr string) string {
	ln, err := net.Listen("tcp", addr)
	if err == nil {
		_ = ln.Close()
		return addr
	}
	ln2, err2 := net.Listen("tcp", "127.0.0.1:0")
	if err2 != nil {
		return addr
	}
	picked := ln2.Addr().String()
	_ = ln2.Close()
	logx.Info("fxcore: freeLoopback replaced busy %s with %s", addr, picked)
	return picked
}

func run(dataDir, listen, country, transport, ipVersion, upstream string, off, enableTun bool, tunMTU int, forgetUpstream, verbose bool) error {
	paths, err := service.ResolveDataPaths(dataDir)
	if err != nil {
		return err
	}
	useAndroidRoots(paths.Dir)
	logx.SetOutput(os.Stderr)

	tunConfigFile := filepath.Join(paths.Dir, "tun2socks.yml")
	_ = os.Remove(tunConfigFile)

	// The settings the app owns are written before the service reads the file.
	cfg, _, err := config.Load(paths.Config)
	if err != nil {
		return err
	}
	cfg.Proxy.Listen = freeLoopback(listen)
	cfg.Proxy.Country = strings.TrimSpace(country)
	cfg.Proxy.Server = "" // an exact server would override the chosen location
	cfg.Proxy.Transport = transport
	cfg.Proxy.IPVersion = ipVersion
	cfg.Proxy.IdleSleep = 0 // the phone keeps the connection to Mozilla open while it is on
	cfg.Network.WarpEnabled = false
	// Chained behind Aether: every connection to Mozilla goes through Aether's local SOCKS5 port.
	// A SOCKS5 proxy carries TCP only, so HTTP/3 cannot be used then.
	effectiveUpstream := dropStaleUpstream(&cfg, upstream, forgetUpstream)
	cfg.Network.UpstreamProxyEnabled = effectiveUpstream != ""
	if effectiveUpstream != "" {
		cfg.Network.UpstreamProxyType = config.UpstreamSOCKS5
		cfg.Network.UpstreamProxy = effectiveUpstream
		cfg.Network.UpstreamProxyUsername = ""
		cfg.Network.UpstreamProxyPassword = ""
		if cfg.Proxy.Transport == "h3" {
			cfg.Proxy.Transport = "h2"
		}
	}
	cfg.Routing.Enabled = false
	cfg.SystemProxy.Mode = config.SystemProxyClear
	if err := config.Save(paths.Config, cfg); err != nil {
		return err
	}

	d, err := service.NewDaemon(paths, verbose)
	if err != nil {
		return err
	}
	// The phone's apps can all reach loopback: the API answers only to the token in the data folder.
	d.UsePrivateDashboard()
	if off {
		d.Off()
	}

	var (
		stdoutMu sync.Mutex
		tunMu    sync.Mutex
		tunOpen  bool
	)
	printLine := func(format string, args ...interface{}) {
		stdoutMu.Lock()
		defer stdoutMu.Unlock()
		fmt.Printf(format+"\n", args...)
	}
	closeTun := func() {
		tunMu.Lock()
		wasOpen := tunOpen
		tunOpen = false
		tunMu.Unlock()
		if wasOpen {
			d.CloseTunListener()
		}
		_ = os.Remove(tunConfigFile)
	}

	// Stop on SIGTERM / Ctrl+C, and when the app closes our standard input (it died).
	stop := make(chan struct{}, 1)
	signals := make(chan os.Signal, 1)
	signal.Notify(signals, os.Interrupt, syscall.SIGTERM)
	go func() {
		<-signals
		stop <- struct{}{}
	}()
	go func() {
		scanner := bufio.NewScanner(os.Stdin)
		scanner.Buffer(make([]byte, 0, 64*1024), 64*1024)
		for scanner.Scan() {
			cmd := strings.TrimSpace(scanner.Text())
			switch cmd {
			case "NET 1":
				if nc, ok := interface{}(d).(interface{ NetworkChanged(bool) }); ok {
					nc.NetworkChanged(true)
					logx.Info("fxcore: NET 1 -> NetworkChanged(true)")
				}
			case "NET 0":
				if nc, ok := interface{}(d).(interface{ NetworkChanged(bool) }); ok {
					nc.NetworkChanged(false)
					logx.Info("fxcore: NET 0 -> NetworkChanged(false)")
				}
			case "RESTART":
				// Daemon.Restart() may not exist in pinned core ref 1.0.22 (984fcea); type-assert to keep builds safe.
				if rs, ok := interface{}(d).(interface{ Restart() }); ok {
					logx.Info("fxcore: RESTART -> Daemon.Restart()")
					rs.Restart()
				}
			case "TUN_CLOSE":
				logx.Info("fxcore: TUN_CLOSE -> CloseTunListener()")
				closeTun()
			case "DIRECT_APPS":
				apps := d.DirectApps()
				printLine("FXCORE_DIRECT_APPS %s", strings.Join(apps, ","))
			case "FORGET_UPSTREAM":
				if cur, _, err := config.Load(paths.Config); err == nil {
					dropStaleUpstream(&cur, "", true)
					_ = config.Save(paths.Config, cur)
					logx.Info("fxcore: FORGET_UPSTREAM cleared persisted upstream config")
				} else {
					logx.Error("fxcore: FORGET_UPSTREAM load failed err=%s", logx.Err(err))
				}
			default:
				// Ignore unknown stdin commands so malformed lines do not kill the core.
			}
		}
		stop <- struct{}{}
	}()
	go func() {
		<-stop
		logx.Info("stopping")
		closeTun()
		d.Shutdown()
	}()

	// Tell the app where the API is, start connecting, and optionally open the TUN listener.
	go func() {
		for i := 0; i < 200; i++ { // up to 20 s
			if addr := d.PrivateDashboardAddress(); addr != "" {
				if !off {
					d.Connect()
				}
				printLine("FXCORE_READY %s", addr)
				if enableTun && !off {
					listenerAddr, user, password, err := d.OpenTunListener()
					if err != nil {
						logx.Error("fxcore: OpenTunListener failed err=%s", logx.Err(err))
						return
					}
					mtu := d.TunMTU()
					if mtu <= 0 {
						mtu = tunMTU
					}
					if mtu <= 0 {
						mtu = defaultTunMTU
					}
					yml, err := tun2socksConfig(mtu, listenerAddr, user, password)
					if err != nil {
						d.CloseTunListener()
						logx.Error("fxcore: tun2socksConfig failed err=%s", logx.Err(err))
						return
					}
					if err := securefile.WritePrivate(tunConfigFile, []byte(yml)); err != nil {
						d.CloseTunListener()
						logx.Error("fxcore: write tun2socks.yml failed err=%s", logx.Err(err))
						return
					}
					tunMu.Lock()
					tunOpen = true
					tunMu.Unlock()
					absPath, err := filepath.Abs(tunConfigFile)
					if err != nil {
						absPath = tunConfigFile
					}
					printLine("FXCORE_TUN %s %d", absPath, mtu)
				}
				return
			}
			time.Sleep(100 * time.Millisecond)
		}
		fmt.Fprintln(os.Stderr, "fxcore: the API did not come up")
	}()

	return d.Run()
}
