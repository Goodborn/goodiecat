package dynacat

import (
	"encoding/json"
	"net/http/httptest"
	"testing"
)

func TestGoodiecatHello(t *testing.T) {
	a := &application{}
	a.Config.Goodiecat.AppToken = "secret-token"
	ask := func(query string) map[string]any {
		w := httptest.NewRecorder()
		a.handleGoodiecatHello(w, httptest.NewRequest("GET", "/api/goodiecat/hello"+query, nil))
		var out map[string]any
		if err := json.Unmarshal(w.Body.Bytes(), &out); err != nil {
			t.Fatal(err)
		}
		return out
	}
	if out := ask(""); out["goodiecat"] != true || out["proof"] != nil {
		t.Fatalf("without a nonce: %v", out)
	}
	nonce := "0123456789abcdef"
	if out := ask("?nonce=" + nonce); out["proof"] != goodiecatProof("secret-token", nonce) || out["proof"] == goodiecatProof("other", nonce) {
		t.Fatalf("proof: %v", out)
	}
	if out := ask("?nonce=short"); out["proof"] != nil {
		t.Fatal("a short nonce was answered")
	}
	// behind a login, the computer's name stays private
	a.RequiresAuth = true
	if out := ask(""); out["name"] != nil {
		t.Fatalf("name shown behind a login: %v", out)
	}
	a.Config.Goodiecat.AppToken = ""
	if out := ask("?nonce=" + nonce); out["proof"] != nil {
		t.Fatal("proof without a token")
	}
}

func TestGoodiecatConnectLink(t *testing.T) {
	for in, want := range map[string]string{
		"192.0.2.7:8080":             "http://192.0.2.7:8080/connect#t=a%2Bb",
		"http://192.0.2.7:8080/":     "http://192.0.2.7:8080/connect#t=a%2Bb",
		"https://cat.example.com/go": "https://cat.example.com/go/connect#t=a%2Bb",
	} {
		if got, err := goodiecatConnectLink(in, "a+b"); err != nil || got != want {
			t.Errorf("%s: %s %v", in, got, err)
		}
	}
	if _, err := goodiecatConnectLink("ftp://x", ""); err == nil {
		t.Error("ftp accepted")
	}
}
