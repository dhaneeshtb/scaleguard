// The load agent for applications in any language: runs beside the application, passes requests on to it and adds how busy
// the container or machine is to every response, where ScaleGuard reads it. See docs/LOAD_REPORTING.md.
package main

import (
	"context"
	"flag"
	"log"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"os/signal"
	"sync/atomic"
	"syscall"
	"time"
)

const header = "Endpoint-Load-Metrics"

// proxy forwards to app and adds load() to the responses, unless the application reports its own.
func proxy(app *url.URL, load func() string) http.Handler {
	t := http.DefaultTransport.(*http.Transport).Clone()
	t.Proxy = nil
	t.DisableCompression = true // pass bodies on as they are
	t.MaxIdleConns, t.MaxIdleConnsPerHost = 0, 1024
	t.IdleConnTimeout = 1500 * time.Millisecond // before the application closes it: Gunicorn does after 2 seconds, Node after 5
	return &httputil.ReverseProxy{
		Transport:     t,
		FlushInterval: -1, // streams and server-sent events must not wait
		Rewrite: func(r *httputil.ProxyRequest) {
			r.SetURL(app)
			r.Out.Host = r.In.Host
			r.Out.URL.RawQuery = r.In.URL.RawQuery // Go drops what it can't parse, such as ?a=1;2
			// ScaleGuard set these; the application must see them unchanged
			for _, h := range []string{"Forwarded", "X-Forwarded-For", "X-Forwarded-Host", "X-Forwarded-Proto"} {
				if v, ok := r.In.Header[h]; ok {
					r.Out.Header[h] = v
				}
			}
		},
		ModifyResponse: func(r *http.Response) error {
			if v := load(); v != "" && r.Header.Get(header) == "" {
				r.Header.Set(header, v)
			}
			return nil
		},
	}
}

func main() {
	listen := flag.String("listen", ":9000", "address ScaleGuard connects to")
	app := flag.String("app", "http://127.0.0.1:8080", "address of the application")
	flag.Parse()
	log.SetFlags(0)
	log.SetPrefix("scaleguard-proxy-agent: ")
	target, err := url.Parse(*app)
	if err != nil || target.Scheme != "http" && target.Scheme != "https" || target.Host == "" {
		log.Fatalf("-app must be an address like http://127.0.0.1:8080, not %q", *app)
	}

	var report atomic.Value
	report.Store("")
	go func() {
		s := newSampler("/")
		for {
			time.Sleep(500 * time.Millisecond)
			report.Store(s.report())
		}
	}()

	server := &http.Server{Addr: *listen, Handler: proxy(target, func() string { return report.Load().(string) }), ReadHeaderTimeout: time.Minute}
	stopped := make(chan struct{})
	go func() {
		stop := make(chan os.Signal, 1)
		signal.Notify(stop, os.Interrupt, syscall.SIGTERM)
		<-stop
		ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
		defer cancel()
		server.Shutdown(ctx) // requests under way are finished first
		close(stopped)
	}()
	log.Printf("listening on %s for %s", *listen, target)
	if err := server.ListenAndServe(); err != http.ErrServerClosed {
		log.Fatal(err)
	}
	<-stopped
}
