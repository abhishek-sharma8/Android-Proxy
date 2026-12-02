package main

// Forward (HTTP/HTTPS CONNECT) proxy that runs alongside the CORS proxy.
// Drop this file next to main.go. No change to main.go is needed.
//
// Enable with environment variables:
//   FWD_ADDR=127.0.0.1:3128   listen address (keep it on 127.0.0.1)
//   FWD_USER=...  FWD_PASS=... required Basic auth (it refuses to start without them)
//   DNS=1.1.1.1:53            optional, same variable the CORS proxy uses

import (
	"context"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"strings"
	"syscall"
	"time"
)

var fwdDialer = &net.Dialer{
	Timeout:   10 * time.Second,
	KeepAlive: 30 * time.Second,
	// Same protection as the CORS proxy: never reach localhost, the home LAN,
	// link-local or CGNAT/Tailscale ranges. Runs after DNS resolution.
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

var fwdTransport = &http.Transport{
	DialContext:           fwdDialer.DialContext,
	MaxIdleConns:          32,
	MaxIdleConnsPerHost:   4,
	IdleConnTimeout:       45 * time.Second,
	TLSHandshakeTimeout:   10 * time.Second,
	ResponseHeaderTimeout: 30 * time.Second,
	DisableCompression:    true,
}

func fwdAuthOK(r *http.Request, user, pass string) bool {
	h := r.Header.Get("Proxy-Authorization")
	if !strings.HasPrefix(h, "Basic ") {
		return false
	}
	b, err := base64.StdEncoding.DecodeString(h[6:])
	if err != nil {
		return false
	}
	u, p, ok := strings.Cut(string(b), ":")
	if !ok {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(u), []byte(user))&
		subtle.ConstantTimeCompare([]byte(p), []byte(pass)) == 1
}

func fwdHandler(user, pass string) http.Handler {
	sem := make(chan struct{}, 64) // max concurrent connections
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !fwdAuthOK(r, user, pass) {
			w.Header().Set("Proxy-Authenticate", `Basic realm="proxy"`)
			http.Error(w, "proxy authentication required", http.StatusProxyAuthRequired)
			return
		}
		select {
		case sem <- struct{}{}:
			defer func() { <-sem }()
		default:
			http.Error(w, "busy", http.StatusServiceUnavailable)
			return
		}
		if r.Method == http.MethodConnect {
			fwdConnect(w, r)
			return
		}
		fwdPlain(w, r)
	})
}

// HTTPS: tunnel raw bytes after a CONNECT.
func fwdConnect(w http.ResponseWriter, r *http.Request) {
	dst, err := fwdDialer.Dial("tcp", r.Host)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}
	hj, ok := w.(http.Hijacker)
	if !ok {
		dst.Close()
		http.Error(w, "hijack unsupported", http.StatusInternalServerError)
		return
	}
	src, rw, err := hj.Hijack()
	if err != nil {
		dst.Close()
		return
	}
	src.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))
	log.Printf("CONNECT %s", r.Host)

	done := make(chan struct{}, 2)
	go func() { io.Copy(dst, rw.Reader); done <- struct{}{} }()
	go func() { io.Copy(src, dst); done <- struct{}{} }()
	<-done
	src.Close()
	dst.Close()
	<-done
}

// Plain http:// requests sent in absolute-URI form.
func fwdPlain(w http.ResponseWriter, r *http.Request) {
	if r.URL.Host == "" || r.URL.Scheme != "http" {
		http.Error(w, "unsupported request", http.StatusBadRequest)
		return
	}
	log.Printf("%s %s", r.Method, r.URL.Host)
	out := r.Clone(r.Context())
	out.RequestURI = ""
	for k := range out.Header {
		lk := strings.ToLower(k)
		if hop[lk] || strings.HasPrefix(lk, "proxy-") {
			out.Header.Del(k)
		}
	}
	resp, err := fwdTransport.RoundTrip(out)
	if err != nil {
		http.Error(w, "upstream error: "+err.Error(), http.StatusBadGateway)
		return
	}
	defer resp.Body.Close()
	for k, vs := range resp.Header {
		if hop[strings.ToLower(k)] {
			continue
		}
		for _, v := range vs {
			w.Header().Add(k, v)
		}
	}
	w.WriteHeader(resp.StatusCode)
	io.Copy(w, resp.Body)
}

func init() {
	addr := os.Getenv("FWD_ADDR")
	if addr == "" {
		return
	}
	user, pass := os.Getenv("FWD_USER"), os.Getenv("FWD_PASS")
	if user == "" || pass == "" {
		log.Println("forward proxy NOT started: set FWD_USER and FWD_PASS")
		return
	}
	if dns := os.Getenv("DNS"); dns != "" {
		fwdDialer.Resolver = &net.Resolver{
			PreferGo: true,
			Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
				var dd net.Dialer
				return dd.DialContext(ctx, network, dns)
			},
		}
	}
	go func() {
		srv := &http.Server{
			Addr:              addr,
			Handler:           fwdHandler(user, pass),
			ReadHeaderTimeout: 10 * time.Second,
			IdleTimeout:       120 * time.Second,
		}
		log.Println("forward proxy listening on", addr)
		log.Println(srv.ListenAndServe())
	}()
}
