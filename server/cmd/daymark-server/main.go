// Command daymark-server stores one end-to-end encrypted snapshot per account so that a user's devices can sync
// through the user's own server. All settings come from environment variables (see docs/DEPLOY.md).
package main

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	"github.com/FunnyHell/daymark/server/internal/api"
	"github.com/FunnyHell/daymark/server/internal/store"
)

// Set at build time: -ldflags "-X main.version=..."
var version = "dev"

func env(name, fallback string) string {
	if v := os.Getenv(name); v != "" {
		return v
	}
	return fallback
}

func envInt(name string, fallback int) int {
	if v := os.Getenv(name); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			return n
		}
	}
	return fallback
}

func main() {
	log := slog.New(slog.NewTextHandler(os.Stdout, nil))
	st, err := store.Open(env("DATA_DIR", "/data"), envInt("MAX_ACCOUNTS", 20), envInt("MAX_SNAPSHOT_BYTES", 32<<20))
	if err != nil {
		log.Error("cannot open data dir", "err", err)
		os.Exit(1)
	}
	srv := api.New(api.Config{
		Version:         version,
		RegistrationKey: os.Getenv("REGISTRATION_KEY"),
		MaxBytes:        envInt("MAX_SNAPSHOT_BYTES", 32<<20),
		TrustProxy:      env("TRUST_PROXY", "false") == "true",
	}, st, log)
	httpServer := &http.Server{
		Addr:              env("LISTEN", ":8080"),
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       2 * time.Minute,
		WriteTimeout:      2 * time.Minute,
		IdleTimeout:       2 * time.Minute,
	}
	if os.Getenv("REGISTRATION_KEY") == "" {
		log.Warn("REGISTRATION_KEY is not set: anyone who reaches this server can create an account (limited by MAX_ACCOUNTS)")
	}
	log.Info("daymark-server starting", "version", version, "listen", httpServer.Addr, "store", st.Stats())

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGINT, syscall.SIGTERM)
	go func() {
		<-stop
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		httpServer.Shutdown(ctx)
	}()
	if err := httpServer.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
		log.Error("server stopped", "err", err)
		os.Exit(1)
	}
}
