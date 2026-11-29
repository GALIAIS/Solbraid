package gui

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"slices"
	"strings"
	"syscall"
	"time"

	"github.com/yetone/magpie/internal/filememo"
	"github.com/yetone/magpie/internal/gateway"
	"github.com/yetone/magpie/internal/netproxy"
	"github.com/yetone/magpie/internal/plugin"
	"github.com/yetone/magpie/internal/pluginrt"
	"github.com/yetone/magpie/internal/provider"
)

// 管理凭据和推理凭据只经父进程管道交付，Android 其他应用也能连接回环地址。
func RunProviderService() error {
	ready := os.NewFile(3, "provider-ready")
	if ready == nil {
		return errors.New("缺少父进程通信管道")
	}
	defer ready.Close()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return err
	}
	defer ln.Close()
	secret := func() (string, error) {
		b := make([]byte, 32)
		_, err := rand.Read(b)
		return base64.RawURLEncoding.EncodeToString(b), err
	}
	admin, err := secret()
	if err != nil {
		return err
	}
	client, err := secret()
	if err != nil {
		return err
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	// 父进程异常退出时 stdin 随之关闭。
	go func() { _, _ = io.Copy(io.Discard, os.Stdin); stop() }()
	gw := gateway.New()
	defer plugin.EndHosts()
	netproxy.Install()
	refreshPlugins := func() {
		if _, err := pluginrt.Refresh(); err != nil {
			log.Printf("刷新服务商插件失败: %v", err)
		}
	}
	refreshPlugins()
	stopGroups := provider.GateGroups(refreshPlugins)
	defer stopGroups()
	go plugin.KeepNoticing(ctx, filememo.OthersEvery)
	go provider.KeepPluginsSignedIn(ctx)
	go provider.KeepLoginsAlive(ctx)
	go provider.KeepAccountsListed(ctx)
	go provider.KeepPluginsListed(ctx)
	go provider.KeepListsFresh(ctx)
	panel := Handler(webHost{quit: stop}, gw)
	providerActions := http.NewServeMux()
	providerRoutes(providerActions, webHost{quit: stop})
	proxyRoutes(providerActions)
	modelPriceRoutes(providerActions)
	importRoutes(providerActions)
	inference := gw.Handler()
	equal := func(a, b string) bool { return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1 }
	mux := http.NewServeMux()
	mux.HandleFunc("/inference/", func(w http.ResponseWriter, r *http.Request) {
		if !equal(r.Header.Get("X-Solbraid-Client"), client) {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		r.Header.Del("X-Solbraid-Client")
		r.URL.Path = strings.TrimPrefix(r.URL.Path, "/inference")
		if r.URL.RawPath != "" {
			r.URL.RawPath = strings.TrimPrefix(r.URL.RawPath, "/inference")
		}
		if !slices.Contains([]string{"/v1/models", "/v1/responses", "/v1/responses/compact",
			"/v1/chat/completions", "/v1/messages", "/v1/messages/count_tokens"}, r.URL.Path) &&
			!strings.HasPrefix(r.URL.Path, "/v1beta/models/") {
			http.NotFound(w, r)
			return
		}
		inference.ServeHTTP(w, r)
	})
	mux.HandleFunc("GET /catalog", func(w http.ResponseWriter, r *http.Request) {
		if !equal(r.Header.Get("X-Solbraid-Client"), client) {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		type entry struct {
			ID, Name, Source, Label string
			Efforts                 []string
			Context                 int
		}
		out := make([]entry, 0)
		for _, e := range provider.Catalog() {
			if e.Group != "" {
				out = append(out, entry{e.ID, e.Group, "group", e.Name, e.Efforts, e.Context})
			} else if e.Provider != nil && !e.Provider.Off {
				out = append(out, entry{e.ID, e.Provider.Name, e.Provider.ID, e.Name, e.Efforts, e.Context})
			}
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(out)
	})
	shell, err := fs.ReadFile(staticFS(), "index.html")
	if err != nil {
		return err
	}
	style := "<style>#nav [data-view]:not([data-view=providers]):not([data-view=groups]):not([data-view=plugins]),#settingsBtn,#updatePill{display:none!important}</style>"
	page := strings.Replace(string(shell), "</head>", style+"</head>", 1)
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		u, pass, ok := r.BasicAuth()
		if !ok || u != "mobile" || !equal(pass, admin) {
			w.Header().Set("WWW-Authenticate", `Basic realm="Solbraid Providers"`)
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		if r.Method != http.MethodGet && r.Method != http.MethodHead {
			if origin := r.Header.Get("Origin"); origin != "" {
				o, err := url.Parse(origin)
				if err != nil || o.Scheme != "http" || o.Host != r.Host {
					http.Error(w, "origin denied", http.StatusForbidden)
					return
				}
			}
			_, pattern := providerActions.Handler(r)
			pageAction := r.URL.Path == "/api/page-away" || r.URL.Path == "/api/sync"
			if r.Header.Get("Sec-Fetch-Site") == "cross-site" || (pattern == "" && !pageAction) ||
				strings.HasPrefix(r.URL.Path, "/api/codex/app/") || strings.HasPrefix(r.URL.Path, "/api/codex/daemon/") {
				http.Error(w, "unavailable", http.StatusForbidden)
				return
			}
		}
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("X-Frame-Options", "DENY")
		r.Header.Del("Authorization")
		if r.URL.Path == "/" && r.Method == http.MethodGet {
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = io.WriteString(w, page)
			return
		}
		panel.ServeHTTP(w, r)
	})
	server := &http.Server{Handler: mux, ReadHeaderTimeout: 10 * time.Second, IdleTimeout: 90 * time.Second, MaxHeaderBytes: 64 << 10}
	done := make(chan error, 1)
	go func() { done <- server.Serve(ln) }()
	info := map[string]any{"port": ln.Addr().(*net.TCPAddr).Port, "admin": admin, "client": client}
	if err = json.NewEncoder(ready).Encode(info); err != nil {
		_ = server.Close()
		return err
	}
	select {
	case err = <-done:
		if !errors.Is(err, http.ErrServerClosed) {
			return err
		}
	case <-ctx.Done():
		gw.Drain(5 * time.Second)
		shutdown, cancel := context.WithTimeout(context.Background(), 6*time.Second)
		defer cancel()
		if err = server.Shutdown(shutdown); err != nil {
			_ = server.Close()
			return fmt.Errorf("关闭服务商组件: %w", err)
		}
	}
	return nil
}
