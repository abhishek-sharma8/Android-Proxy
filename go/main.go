package main

import (
	"context"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"runtime"
	"runtime/debug"
	"strings"
	"syscall"
	"time"
)

// Hardcoded secret path. Change this to your own random value
// (letters, digits, - and _ only). The SECRET_PATH env var overrides it.
const secretPath = "placeholder-set-SECRET_PATH-env"

var (
	client *http.Client
	cgnat  = mustCIDR("100.64.0.0/10")

	// Hop-by-hop headers that must not be forwarded.
	hop = map[string]bool{
		"connection": true, "keep-alive": true, "proxy-authenticate": true,
		"proxy-authorization": true, "te": true, "trailer": true,
		"transfer-encoding": true, "upgrade": true,
	}

	// Optional host allowlist. Set ALLOW=host1,host2 ; leave unset to allow all.
	allow = func() map[string]bool {
		m := map[string]bool{}
		for _, h := range strings.Split(os.Getenv("ALLOW"), ",") {
			if h = strings.TrimSpace(h); h != "" {
				m[strings.ToLower(h)] = true
			}
		}
		return m
	}()

	// Max concurrent upstream requests, protects the phone from floods.
	sem = make(chan struct{}, 16)

	// Secret path prefix, e.g. "/a1b2c3...". Empty means any path is accepted.
	prefix string
)

func mustCIDR(s string) *net.IPNet {
	_, n, err := net.ParseCIDR(s)
	if err != nil {
		panic(err)
	}
	return n
}

// blocked returns true for addresses the proxy must never connect to:
// localhost, your home LAN, link-local, multicast and CGNAT/Tailscale ranges.
func blocked(ip net.IP) bool {
	return ip.IsLoopback() || ip.IsPrivate() || ip.IsUnspecified() ||
		ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() ||
		ip.IsMulticast() || cgnat.Contains(ip)
}

func skipReq(k string) bool {
	k = strings.ToLower(k)
	if hop[k] {
		return true
	}
	switch k {
	case "host", "origin", "referer", "cookie", "content-length",
		"forwarded", "x-real-ip", "cdn-loop":
		return true
	}
	return strings.HasPrefix(k, "cf-") ||
		strings.HasPrefix(k, "x-forwarded-") ||
		strings.HasPrefix(k, "sec-fetch")
}

func handle(w http.ResponseWriter, r *http.Request) {
	// Anything outside the secret path gets a bare 404 with no CORS headers,
	// so nothing about the service is revealed.
	if prefix != "" && r.URL.Path != prefix && !strings.HasPrefix(r.URL.Path, prefix+"/") {
		http.NotFound(w, r)
		return
	}

	h := w.Header()

	// CORS headers
	if o := r.Header.Get("Origin"); o != "" {
		h.Set("Access-Control-Allow-Origin", o)
		h.Set("Access-Control-Allow-Credentials", "true")
		h.Add("Vary", "Origin")
	} else {
		h.Set("Access-Control-Allow-Origin", "*")
	}
	h.Set("Access-Control-Allow-Methods", "GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS")
	if rh := r.Header.Get("Access-Control-Request-Headers"); rh != "" {
		h.Set("Access-Control-Allow-Headers", rh)
	} else {
		h.Set("Access-Control-Allow-Headers", "*")
	}
	h.Set("Access-Control-Expose-Headers", "*")
	h.Set("Access-Control-Max-Age", "86400")

	if r.Method == http.MethodOptions {
		w.WriteHeader(http.StatusNoContent)
		return
	}

	// Target URL comes from ?url=
	q := r.URL.Query()
	target, err := url.Parse(q.Get("url"))
	if err != nil || (target.Scheme != "http" && target.Scheme != "https") || target.Host == "" {
		http.Error(w, "bad or missing url parameter", http.StatusBadRequest)
		return
	}
	if len(allow) > 0 && !allow[strings.ToLower(target.Hostname())] {
		http.Error(w, "host not allowed", http.StatusForbidden)
		return
	}

	select {
	case sem <- struct{}{}:
		defer func() { <-sem }()
	default:
		http.Error(w, "busy", http.StatusServiceUnavailable)
		return
	}
	log.Printf("%s %s", r.Method, target.Host)

	var body io.Reader
	if r.Method != http.MethodGet && r.Method != http.MethodHead && r.ContentLength != 0 {
		body = http.MaxBytesReader(w, r.Body, 50<<20)
	}

	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Minute)
	defer cancel()

	req, err := http.NewRequestWithContext(ctx, r.Method, target.String(), body)
	if err != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	if body != nil {
		req.ContentLength = r.ContentLength
	}
	for k, vs := range r.Header {
		if skipReq(k) {
			continue
		}
		for _, v := range vs {
			req.Header.Add(k, v)
		}
	}

	resp, err := client.Do(req)
	if err != nil {
		http.Error(w, "upstream error: "+err.Error(), http.StatusBadGateway)
		return
	}
	defer resp.Body.Close()

	for k, vs := range resp.Header {
		lk := strings.ToLower(k)
		if hop[lk] || strings.HasPrefix(lk, "access-control-") ||
			lk == "set-cookie" || lk == "set-cookie2" {
			continue
		}
		for _, v := range vs {
			h.Add(k, v)
		}
	}
	w.WriteHeader(resp.StatusCode)

	// Flush as data arrives for streaming responses (server-sent events).
	if f, ok := w.(http.Flusher); ok && strings.Contains(resp.Header.Get("Content-Type"), "event-stream") {
		buf := make([]byte, 4096)
		for {
			n, err := resp.Body.Read(buf)
			if n > 0 {
				w.Write(buf[:n])
				f.Flush()
			}
			if err != nil {
				return
			}
		}
	}
	io.Copy(w, resp.Body)
}

func main() {
	if os.Getenv("APP_MODE") == "1" {
		go func() { io.Copy(io.Discard, os.Stdin); os.Exit(0) }()
	}

	// Keep memory and CPU use low without needing environment variables.
	debug.SetGCPercent(50)
	debug.SetMemoryLimit(48 << 20)
	runtime.GOMAXPROCS(2)

	sp := strings.Trim(os.Getenv("SECRET_PATH"), "/")
	if sp == "" {
		sp = secretPath
	}
	if sp != "" {
		for _, c := range sp {
			if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_') {
				log.Fatal("SECRET_PATH may only contain letters, digits, - and _")
			}
		}
		prefix = "/" + sp
		log.Println("secret path enabled")
	} else {
		log.Println("WARNING: SECRET_PATH not set, every path is accepted")
	}

	d := &net.Dialer{
		Timeout:   10 * time.Second,
		KeepAlive: 30 * time.Second,
		// Runs after DNS resolution, so hostnames pointing at private
		// addresses (and redirects into them) are blocked too.
		Control: func(network, address string, _ syscall.RawConn) error {
			host, _, err := net.SplitHostPort(address)
			if err != nil {
				return err
			}
			ip := net.ParseIP(host)
			if ip == nil || blocked(ip) {
				return errors.New("blocked address")
			}
			return nil
		},
	}

	// If DNS lookups fail on Android, start with DNS=1.1.1.1:53
	if dns := os.Getenv("DNS"); dns != "" {
		d.Resolver = &net.Resolver{
			PreferGo: true,
			Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
				var dd net.Dialer
				return dd.DialContext(ctx, network, dns)
			},
		}
	}

	client = &http.Client{
		Transport: &http.Transport{
			DialContext:           d.DialContext,
			ForceAttemptHTTP2:     true,
			MaxIdleConns:          64,
			MaxIdleConnsPerHost:   4,
			IdleConnTimeout:       45 * time.Second,
			TLSHandshakeTimeout:   10 * time.Second,
			ResponseHeaderTimeout: 30 * time.Second,
			DisableCompression:    true,
		},
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) >= 8 {
				return errors.New("too many redirects")
			}
			return nil
		},
	}

	addr := os.Getenv("ADDR")
	if addr == "" {
		addr = "127.0.0.1:8080"
	}
	srv := &http.Server{
		Addr:              addr,
		Handler:           http.HandlerFunc(handle),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}
	log.Println("listening on", addr)
	log.Fatal(srv.ListenAndServe())
}
