package main

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"reflect"
	"runtime"
	"runtime/debug"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unsafe"

	"tailscale.com/envknob"
	// Interface discovery and DNS for raw binaries inside the Android app sandbox.
	_ "tailscale.com/feature/androidbin"
	"tailscale.com/ipn/ipnlocal"
	"tailscale.com/tsnet"
)

// Optional Tailscale Funnel front end. Enabled only when TS_HOSTNAME is set.
//
//	TS_HOSTNAME   node name on the tailnet
//	TS_STATE_DIR  directory for the node state (must be writable)
//	TS_AUTHKEY    optional; without it the node prints a login URL
//
// Funnel terminates TLS inside this process and the decrypted stream is copied
// to the loopback listeners, so the proxies themselves are unchanged:
//
//	https://<node>.<tailnet>.ts.net:443   -> ADDR      (CORS proxy)
//	https://<node>.<tailnet>.ts.net:8443  -> FWD_ADDR  (forward proxy, only if enabled)
func init() {
	host := os.Getenv("TS_HOSTNAME")
	if host == "" {
		return
	}
	go runFunnel(host)
}

func runFunnel(host string) {
	// main() lowers the memory limit and thread count for the bare proxies;
	// tsnet's userspace WireGuard and TCP stack need more.
	time.Sleep(time.Second)
	debug.SetMemoryLimit(256 << 20)
	debug.SetGCPercent(100)
	runtime.GOMAXPROCS(min(runtime.NumCPU(), 4))

	if dns := os.Getenv("DNS"); dns != "" {
		net.DefaultResolver = &net.Resolver{
			PreferGo: true,
			Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
				var dd net.Dialer
				return dd.DialContext(ctx, network, dns)
			},
		}
	}

	dir := os.Getenv("TS_STATE_DIR")
	if dir == "" {
		log.Println("tailscale error: TS_STATE_DIR is not set")
		return
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		log.Println("tailscale error:", err)
		return
	}

	// No log uploads to Tailscale.
	envknob.SetNoLogsNoSupport()

	// tsnet repeats the login URL every few seconds; print each message once.
	var mu sync.Mutex
	last := ""
	srv := &tsnet.Server{
		Hostname: host,
		Dir:      dir,
		AuthKey:  os.Getenv("TS_AUTHKEY"),
		UserLogf: func(format string, args ...any) {
			msg := fmt.Sprintf(format, args...)
			mu.Lock()
			dup := msg == last
			last = msg
			mu.Unlock()
			if !dup {
				log.Println("tailscale:", msg)
			}
		},
		Logf: func(string, ...any) {},
	}

	for {
		err := startFunnel(srv)
		if err == nil {
			return
		}
		log.Println("tailscale error:", err)
		time.Sleep(30 * time.Second)
	}
}

// startFunnel returns nil once the listeners are serving, or an error that is
// worth retrying (for example Funnel not yet allowed in the tailnet policy).
func startFunnel(srv *tsnet.Server) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
	defer cancel()
	if _, err := srv.Up(ctx); err != nil {
		return err
	}

	domains := srv.CertDomains()
	if len(domains) == 0 {
		return errNoDomains
	}

	// Fetch the HTTPS certificate now instead of during the first browser
	// request, so a failure is visible here and the first request is fast.
	lb, err := backendOf(srv)
	if err != nil {
		return err
	}
	certs := &certSource{lb: lb, domain: domains[0]}
	log.Println("tailscale: requesting HTTPS certificate for", domains[0], "(the first time can take a minute)")
	certCtx, certCancel := context.WithTimeout(ctx, 3*time.Minute)
	defer certCancel()
	if _, err := certs.get(certCtx); err != nil {
		return fmt.Errorf("HTTPS certificate for %s: %w", domains[0], err)
	}
	log.Println("tailscale: HTTPS certificate ready")
	tlsOpt := tsnet.FunnelTLSConfig(&tls.Config{GetCertificate: certs.getCertificate})

	corsAddr := os.Getenv("ADDR")
	if corsAddr == "" {
		corsAddr = "127.0.0.1:8080"
	}
	l, err := srv.ListenFunnel("tcp", ":443", tlsOpt)
	if err != nil {
		return err
	}
	go serveBridge(l, corsAddr)
	log.Println("tailscale funnel ready:", domains[0])
	go watchPaths(srv)

	fwdAddr := os.Getenv("FWD_ADDR")
	if fwdAddr != "" && os.Getenv("FWD_USER") != "" && os.Getenv("FWD_PASS") != "" {
		fl, err := srv.ListenFunnel("tcp", ":8443", tlsOpt)
		if err != nil {
			log.Println("tailscale error: forward proxy port 8443:", err)
		} else {
			go serveBridge(fl, fwdAddr)
			log.Println("tailscale funnel forward ready:", domains[0]+":8443")
		}
	}
	return nil
}

// backendOf returns tsnet's LocalBackend. tsnet serves certificates through
// the local API, whose cert handler is not compiled for GOOS=android, so on
// Android we call the backend's certificate code directly.
func backendOf(srv *tsnet.Server) (*ipnlocal.LocalBackend, error) {
	f := reflect.ValueOf(srv).Elem().FieldByName("lb")
	if !f.IsValid() || f.Type() != reflect.TypeOf((*ipnlocal.LocalBackend)(nil)) {
		return nil, errors.New("unsupported tsnet version: no LocalBackend field")
	}
	lb := *(**ipnlocal.LocalBackend)(unsafe.Pointer(f.UnsafeAddr()))
	if lb == nil {
		return nil, errors.New("tsnet backend not started")
	}
	return lb, nil
}

// certSource hands out the node's HTTPS certificate, cached in memory and
// refreshed through the backend (which renews it before it expires).
type certSource struct {
	lb     *ipnlocal.LocalBackend
	domain string

	mu      sync.Mutex
	cert    *tls.Certificate
	fetched time.Time
}

func (c *certSource) get(ctx context.Context) (*tls.Certificate, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.cert != nil && time.Since(c.fetched) < time.Hour {
		return c.cert, nil
	}
	pair, err := c.lb.GetCertPEM(ctx, c.domain)
	if err != nil {
		return nil, err
	}
	cert, err := tls.X509KeyPair(pair.CertPEM, pair.KeyPEM)
	if err != nil {
		return nil, err
	}
	c.cert, c.fetched = &cert, time.Now()
	return c.cert, nil
}

func (c *certSource) getCertificate(hi *tls.ClientHelloInfo) (*tls.Certificate, error) {
	if hi.ServerName != "" && !strings.EqualFold(strings.TrimSuffix(hi.ServerName, "."), c.domain) {
		return nil, fmt.Errorf("unexpected server name %q", hi.ServerName)
	}
	ctx, cancel := context.WithTimeout(hi.Context(), 2*time.Minute)
	defer cancel()
	return c.get(ctx)
}

// watchPaths logs, while traffic flows, how it reaches the peers (direct UDP,
// peer relay or DERP relay) and the rate, to explain slow transfers.
func watchPaths(srv *tsnet.Server) {
	lc, err := srv.LocalClient()
	if err != nil {
		return
	}
	type counters struct{ rx, tx int64 }
	prev := map[string]counters{}
	const every = 10 * time.Second
	for range time.Tick(every) {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		st, err := lc.Status(ctx)
		cancel()
		if err != nil {
			continue
		}
		for key, p := range st.Peer {
			k := key.String()
			cur := counters{p.RxBytes, p.TxBytes}
			old := prev[k]
			prev[k] = cur
			moved := (cur.rx - old.rx) + (cur.tx - old.tx)
			if old == (counters{}) || moved < 256<<10 {
				continue
			}
			path := "none"
			switch {
			case p.CurAddr != "":
				path = "direct"
			case p.PeerRelay != "":
				path = "peer relay"
			case p.Relay != "":
				path = "DERP relay " + p.Relay
			}
			mbps := float64(moved) * 8 / every.Seconds() / 1e6
			log.Printf("tailscale: traffic path=%s rate=%.1f Mbit/s", path, mbps)
		}
	}
}

type funnelError string

func (e funnelError) Error() string { return string(e) }

const errNoDomains = funnelError("no HTTPS certificate domain: enable MagicDNS and HTTPS certificates in the Tailscale admin console")

func serveBridge(l net.Listener, target string) {
	for {
		c, err := l.Accept()
		if err != nil {
			log.Println("tailscale error: listener closed:", err)
			return
		}
		go bridge(c, target)
	}
}

var lastTLSLog atomic.Int64

// logTLSFailure reports failed handshakes, at most once every 10 seconds
// because anyone on the internet can open a connection to a Funnel port.
func logTLSFailure(err error) {
	now := time.Now().Unix()
	last := lastTLSLog.Load()
	if now-last >= 10 && lastTLSLog.CompareAndSwap(last, now) {
		log.Println("tailscale: TLS handshake failed:", err)
	}
}

func bridge(c net.Conn, target string) {
	defer c.Close()
	if tc, ok := c.(*tls.Conn); ok {
		tc.SetDeadline(time.Now().Add(20 * time.Second))
		if err := tc.Handshake(); err != nil {
			logTLSFailure(err)
			return
		}
		tc.SetDeadline(time.Time{})
	}
	b, err := net.DialTimeout("tcp", target, 5*time.Second)
	if err != nil {
		return
	}
	defer b.Close()

	done := make(chan struct{}, 2)
	pipe := func(dst, src net.Conn) {
		io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			cw.CloseWrite()
		}
		done <- struct{}{}
	}
	go pipe(b, c)
	go pipe(c, b)
	<-done
	select {
	case <-done:
	case <-time.After(30 * time.Second):
	}
}
