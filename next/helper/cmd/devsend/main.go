// Development-only compatibility entry point. No user-supplied arguments.
package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"os"
	"tailbridge/status/bridge"
	"time"
)

func main() {
	if len(os.Args) == 2 && os.Args[1] == "--check" && os.Geteuid() == 0 {
		if !probe("/data/adb/tailscale/tailscaled.sock") {
			os.Exit(3)
		}
		return
	}
	if len(os.Args) != 1 {
		os.Exit(2)
	}
	_, code := bridge.Dispatch([]string{"--reborn-send"})
	os.Exit(code)
}

// No status payload is returned to the caller. Do not follow redirects.
func probe(path string) bool {
	transport := &http.Transport{DisableKeepAlives: true, DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, "unix", path)
	}}
	client := http.Client{Transport: transport, Timeout: 4 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	resp, err := client.Get("http://local-tailscaled.sock/localapi/v0/status?peers=false")
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	_, err = io.Copy(io.Discard, io.LimitReader(resp.Body, 1))
	return err == nil && resp.StatusCode == http.StatusOK
}
