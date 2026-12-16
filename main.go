// Skwer: shared worlds for browser games. One process, one WebSocket per client.
package main

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"embed"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io/fs"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"regexp"
	"strings"
	"syscall"
	"time"
)

const version = "0.2.0"

//go:embed client/dist/skwer.js client/dist/skwer.d.ts docs examples
var files embed.FS

var topicRe = regexp.MustCompile(`^[A-Za-z0-9._/-]{1,128}$`)

func randHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func shortHash(b []byte) string {
	s := sha256.Sum256(b)
	return base64.RawURLEncoding.EncodeToString(s[:12])
}

// identify checks the proof in hello and returns the durable player id.
func identify(m inMsg, nonce, host string) (string, string) {
	if m.Pub == "" {
		if len(m.Guest) < 16 || len(m.Guest) > 128 {
			return "", "hello needs pub+sig, or guest with at least 16 characters"
		}
		return "g_" + shortHash([]byte(m.Guest)), ""
	}
	if !strings.EqualFold(m.Host, host) {
		return "", fmt.Sprintf("client signed host %q but this server is %q; behind a proxy set --host", m.Host, host)
	}
	pub, e1 := base64.RawURLEncoding.DecodeString(m.Pub)
	sig, e2 := base64.RawURLEncoding.DecodeString(m.Sig)
	msg := "skwer-v1\n" + nonce + "\n" + m.Host + "\n" + m.Topic
	if e1 != nil || e2 != nil || len(pub) != ed25519.PublicKeySize || !ed25519.Verify(pub, []byte(msg), sig) {
		return "", "bad signature"
	}
	return "p_" + shortHash(pub), ""
}

func (h *hub) originOK(o string) bool {
	if h.cfg.Origins == "*" || o == "" {
		return true
	}
	for _, x := range strings.Split(h.cfg.Origins, ",") {
		if strings.EqualFold(strings.TrimSpace(x), o) {
			return true
		}
	}
	return false
}

func (h *hub) serveWS(w http.ResponseWriter, r *http.Request) {
	if !h.originOK(r.Header.Get("Origin")) {
		http.Error(w, "origin not allowed, see --origins", http.StatusForbidden)
		return
	}
	ws, err := wsAccept(w, r, 4*h.cfg.MaxValue+4096, 15*time.Second)
	if err != nil {
		return
	}
	defer ws.c.Close()
	h.conns.Add(1)
	defer h.conns.Add(-1)

	refuse := func(code, msg string) {
		_ = ws.writeText(enc(errMsg{"err", code, msg}))
		ws.close(1008, code)
	}
	nonce := randHex(16)
	if ws.writeText(enc(map[string]any{"t": "challenge", "nonce": nonce})) != nil {
		return
	}
	ws.idle = 10 * time.Second
	raw, err := ws.read()
	if err != nil {
		return
	}
	ws.idle = 15 * time.Second
	var hello inMsg
	if json.Unmarshal(raw, &hello) != nil || hello.T != "hello" {
		refuse("bad_message", "expected hello")
		return
	}
	if hello.V != 1 {
		refuse("version", "this server speaks protocol version 1")
		return
	}
	if !topicRe.MatchString(hello.Topic) {
		refuse("bad_topic", "topic must be 1-128 characters from A-Z a-z 0-9 . _ / -")
		return
	}
	host := h.cfg.Host
	if host == "" {
		host = r.Host
	}
	player, why := identify(hello, nonce, host)
	if why != "" {
		refuse("auth", why)
		return
	}
	t, code := h.get(hello.Topic)
	if t == nil {
		refuse(code, "cannot open this topic now")
		return
	}
	defer h.release(t)

	cl := &client{ws: ws, out: make(chan []byte, 512)}
	stop := make(chan struct{})
	defer close(stop)
	go cl.writer(stop)

	var s *session
	joined := make(chan string)
	t.inbox <- func() {
		var e string
		s, e = t.attach(cl, player, hello.Resume, hello.Since)
		joined <- e
	}
	if e := <-joined; e != "" {
		refuse(e, "cannot join this topic now")
		return
	}
	clean := false
	for {
		raw, err := ws.read()
		if err != nil {
			clean = errors.Is(err, errCleanClose)
			break
		}
		var m inMsg
		if json.Unmarshal(raw, &m) != nil {
			refuse("bad_message", "not valid JSON")
			break
		}
		t.inbox <- func() { t.handle(s, cl, m) }
	}
	cl.drop()
	done := make(chan struct{})
	t.inbox <- func() { t.detach(s, cl, clean); close(done) }
	<-done
}

func static(path, ctype string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		b, err := files.ReadFile(path)
		if err != nil {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", ctype)
		w.Header().Set("Access-Control-Allow-Origin", "*")
		w.Header().Set("Cache-Control", "no-cache")
		_, _ = w.Write(b)
	}
}

func (h *hub) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/ws", h.serveWS)
	mux.HandleFunc("GET /{$}", static("docs/index.html", "text/html; charset=utf-8"))
	mux.HandleFunc("GET /skwer.js", static("client/dist/skwer.js", "text/javascript; charset=utf-8"))
	mux.HandleFunc("GET /skwer.d.ts", static("client/dist/skwer.d.ts", "text/plain; charset=utf-8"))
	mux.HandleFunc("GET /llms.txt", static("docs/llms.txt", "text/plain; charset=utf-8"))
	mux.HandleFunc("GET /docs/{name}", func(w http.ResponseWriter, r *http.Request) {
		static("docs/"+r.PathValue("name"), "text/plain; charset=utf-8")(w, r)
	})
	ex, _ := fs.Sub(files, "examples")
	exFiles := http.StripPrefix("/examples/", http.FileServerFS(ex))
	mux.HandleFunc("GET /examples/", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-cache")
		if p := strings.TrimPrefix(r.URL.Path, "/"); strings.HasSuffix(p, "/index.html") { // FileServer would redirect
			static(p, "text/html; charset=utf-8")(w, r)
			return
		}
		exFiles.ServeHTTP(w, r)
	})
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		h.mu.Lock()
		n := len(h.topics)
		h.mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(enc(map[string]any{"ok": true, "version": version, "saves": h.cfg.Data != "", "topics": n, "clients": h.conns.Load()}))
	})
	return mux
}

func serve(args []string) error {
	cfg, err := loadConfig(args)
	if errors.Is(err, flag.ErrHelp) {
		return nil
	}
	if err != nil {
		return err
	}
	if cfg.Data != "" {
		if err := os.MkdirAll(cfg.Data, 0o700); err != nil {
			return err
		}
	}
	h := newHub(cfg)
	ln, err := net.Listen("tcp", cfg.Addr)
	if err != nil {
		return err
	}
	srv := &http.Server{Handler: h.handler(), ReadHeaderTimeout: 10 * time.Second}
	log.Printf("skwer %s listening on %s", version, ln.Addr())
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		<-ctx.Done()
		h.shutdown()
		_ = srv.Close()
	}()
	if err := srv.Serve(ln); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	<-stopped
	if n := h.lost.Load(); n > 0 {
		return fmt.Errorf("stopped, but the last changes of %d worlds could not be saved", n)
	}
	log.Print("all worlds saved, bye")
	return nil
}

func main() {
	cmd := ""
	if len(os.Args) > 1 {
		cmd = os.Args[1]
	}
	switch cmd {
	case "serve":
		if err := serve(os.Args[2:]); err != nil {
			log.Fatal(err)
		}
	case "config-docs":
		writeConfigTable(os.Stdout)
	case "version":
		fmt.Println(version)
	default:
		fmt.Fprintln(os.Stderr, "usage: skwer serve [flags]   (skwer serve -h lists them)\n       skwer version")
		os.Exit(2)
	}
}
