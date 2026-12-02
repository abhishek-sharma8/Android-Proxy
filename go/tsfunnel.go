package main

import (
	"context"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"runtime/debug"
	"sync"
	"time"

	"tailscale.com/envknob"
	// Interface discovery and DNS for raw binaries inside the Android app sandbox.
	_ "tailscale.com/feature/androidbin"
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
	// main() lowers the memory limit for the bare proxies; tsnet needs more.
	time.Sleep(time.Second)
	debug.SetMemoryLimit(192 << 20)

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

	corsAddr := os.Getenv("ADDR")
	if corsAddr == "" {
		corsAddr = "127.0.0.1:8080"
	}
	l, err := srv.ListenFunnel("tcp", ":443")
	if err != nil {
		return err
	}
	go serveBridge(l, corsAddr)
	log.Println("tailscale funnel ready:", domains[0])

	fwdAddr := os.Getenv("FWD_ADDR")
	if fwdAddr != "" && os.Getenv("FWD_USER") != "" && os.Getenv("FWD_PASS") != "" {
		fl, err := srv.ListenFunnel("tcp", ":8443")
		if err != nil {
			log.Println("tailscale error: forward proxy port 8443:", err)
		} else {
			go serveBridge(fl, fwdAddr)
			log.Println("tailscale funnel forward ready:", domains[0]+":8443")
		}
	}
	return nil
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

func bridge(c net.Conn, target string) {
	defer c.Close()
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
