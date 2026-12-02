//go:build plan_b

package main

// Plan B only (built with -tags plan_b): embeds fallback TLS root certificates
// so HTTPS works even if the OS provides none.
import _ "golang.org/x/crypto/x509roots/fallback"
