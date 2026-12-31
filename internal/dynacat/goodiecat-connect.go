package dynacat

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"

	qrcode "github.com/skip2/go-qrcode"
)

// Connecting the phone app without typing: the app looks for Goodiecat on the
// home network by itself, and the installer shows a code to scan that carries
// the address and the app token.

// GET /api/goodiecat/hello?nonce=…: says this is Goodiecat, so the app can
// find it on the network, and again after the router gave the computer a new
// address. It never needs a login and tells nothing private.
//
// Before sending its token to an address it only just found, the app checks
// that the token is known there: `proof` is an HMAC of the app's own random
// nonce under the token, which only the real server can make.
func (a *application) handleGoodiecatHello(w http.ResponseWriter, r *http.Request) {
	out := map[string]any{"goodiecat": true}
	if !a.RequiresAuth {
		if name := goodiecatHostName(); name != "" {
			out["name"] = name
		}
	}
	nonce := r.URL.Query().Get("nonce")
	if token := a.Config.Goodiecat.AppToken; token != "" && len(nonce) >= 16 && len(nonce) <= 128 {
		out["proof"] = goodiecatProof(token, nonce)
	}
	writeGoodiecatJSON(w, http.StatusOK, out)
}

func goodiecatProof(token, nonce string) string {
	mac := hmac.New(sha256.New, []byte(token))
	mac.Write([]byte("goodiecat-hello:" + nonce))
	return hex.EncodeToString(mac.Sum(nil))
}

// the computer's name rather than the container's
func goodiecatHostName() string {
	if etc := os.Getenv("HOST_ETC"); etc != "" {
		if name, err := os.ReadFile(filepath.Join(etc, "hostname")); err == nil {
			return strings.TrimSpace(string(name))
		}
	}
	if name, err := os.Hostname(); err == nil && !shortContainerID.MatchString(name) {
		return name
	}
	return ""
}

// GET /connect: the page a phone lands on after scanning the code. The token
// is behind the # of the link, which browsers never send anywhere.
func (a *application) handleGoodiecatConnect(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Write([]byte(goodiecatConnectPage)) //nolint:errcheck
}

// `connect:code <address>`: the code to scan, drawn in the terminal.
func cliGoodiecatConnectCode(address, token string) int {
	link, err := goodiecatConnectLink(address, token)
	if err != nil {
		fmt.Println(err)
		return 1
	}
	qr, err := qrcode.New(link, qrcode.Low)
	if err != nil {
		fmt.Println(err)
		return 1
	}
	fmt.Print(qr.ToSmallString(false))
	return 0
}

func goodiecatConnectLink(address, token string) (string, error) {
	if !strings.Contains(address, "://") {
		address = "http://" + address
	}
	u, err := url.Parse(address)
	if err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") {
		return "", fmt.Errorf("not an address: %s", address)
	}
	if _, _, err := net.SplitHostPort(u.Host); err != nil && u.Scheme == "http" && !strings.Contains(u.Host, ".") {
		return "", fmt.Errorf("not an address: %s", address)
	}
	link := strings.TrimRight(u.String(), "/") + "/connect"
	if token != "" {
		link += "#t=" + url.QueryEscape(token)
	}
	return link, nil
}

const goodiecatConnectPage = `<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="robots" content="noindex"><title>Connect Goodiecat</title>
<style>
*{box-sizing:border-box}
body{margin:0;min-height:100vh;display:grid;place-items:center;padding:28px 22px;color:#eef0f5;text-align:center;
font:16px/1.5 Inter,system-ui,-apple-system,"Segoe UI",sans-serif;background:radial-gradient(560px 320px at 50% -8%,rgb(167 139 250/.2),transparent 70%),#0f1014}
main{max-width:380px;width:100%}svg{width:92px;height:92px}
h1{margin:14px 0 6px;font-size:27px;letter-spacing:-.02em}p{margin:0;color:#9aa0b0}
a{display:block;margin-top:14px;padding:15px;border-radius:16px;font-weight:650;text-decoration:none;color:#eef0f5;border:1px solid #2a2e3a;background:#15171e}
a.go{margin-top:28px;color:#160f2b;background:#a78bfa;border-color:#a78bfa}a.plain{border:0;background:none;color:#9aa0b0;font-weight:500}
small{display:block;margin-top:6px;color:#7b8192}
</style></head><body><main>
<svg viewBox="0 0 512 512" fill="none" aria-hidden="true"><defs><linearGradient id="f" x1="96" y1="60" x2="420" y2="470" gradientUnits="userSpaceOnUse"><stop stop-color="#9B6BFF"/><stop offset="1" stop-color="#FF6FB5"/></linearGradient></defs><path d="M78 236 C62 150 70 84 96 58 C112 44 168 82 214 124 C238 118 274 118 298 124 C344 82 400 44 416 58 C442 84 450 150 434 236 C462 278 470 330 450 372 C418 440 342 470 256 470 C170 470 94 440 62 372 C42 330 50 278 78 236 Z" fill="url(#f)"/><path d="M150 300 C166 276 198 276 214 300 M298 300 C314 276 346 276 362 300" stroke="#2A1840" stroke-width="20" stroke-linecap="round"/><path d="M240 336 H272 C276 336 278 340 275 343 L260 357 C258 359 254 359 252 357 L237 343 C234 340 236 336 240 336 Z" fill="#2A1840"/></svg>
<h1>Your phone found it</h1><p>One more tap and Goodiecat is connected.</p>
<a class="go" id="go" href="#">Open the Goodiecat app</a>
<a href="https://github.com/Goodborn/goodiecat/releases/latest/download/Goodiecat.apk">Get the app first</a>
<small>For Android. Once it's installed, come back here and tap the first button.</small>
<a class="plain" href="./">Just open it in the browser</a>
</main><script>
var t = new URLSearchParams(location.hash.slice(1)).get('t') || '';
document.getElementById('go').href = 'goodiecat://connect?address=' + encodeURIComponent(location.origin + location.pathname.replace(/\/connect\/?$/, ''))
  + (t ? '&token=' + encodeURIComponent(t) : '');
</script></body></html>
`
