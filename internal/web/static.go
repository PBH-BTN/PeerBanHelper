package web

import (
	"embed"
	"io/fs"
	"net/http"
	"os"
	"path"
	"strings"
)

//go:embed static/*
var embeddedWebUI embed.FS

// spaHandler serves static WebUI assets (from an external dir if provided, otherwise embedded FS)
// and falls back to index.html for Vue Router history-mode deep links.
func spaHandler(externalDir string) http.Handler {
	var root fs.FS
	if externalDir != "" {
		if st, err := os.Stat(externalDir); err == nil && st.IsDir() {
			root = os.DirFS(externalDir)
		}
	}
	if root == nil {
		sub, err := fs.Sub(embeddedWebUI, "static")
		if err != nil {
			return http.NotFoundHandler()
		}
		root = sub
	}
	fileServer := http.FileServer(http.FS(root))

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		cleanPath := strings.TrimPrefix(path.Clean(r.URL.Path), "/")
		if cleanPath == "" || cleanPath == "." {
			cleanPath = "index.html"
		}
		if f, err := root.Open(cleanPath); err == nil {
			_ = f.Close()
			fileServer.ServeHTTP(w, r)
			return
		}
		// Vue Router history-mode fallback for non-API routes
		indexBytes, err := fs.ReadFile(root, "index.html")
		if err != nil {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write(indexBytes)
	})
}
