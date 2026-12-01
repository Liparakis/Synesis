package releasemanifest

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// TestFetchCutsOffAStalledServerButNotASlowDownload proves a server that stops
// sending fails the download instead of hanging it for good, before and after
// the headers, while a body that keeps arriving may take longer than either
// limit in total.
func TestFetchCutsOffAStalledServerButNotASlowDownload(t *testing.T) {
	previousConnect, previousIdle := connectTimeout, idleReadTimeout
	connectTimeout, idleReadTimeout = 300*time.Millisecond, 300*time.Millisecond
	t.Cleanup(func() { connectTimeout, idleReadTimeout = previousConnect, previousIdle })
	release := make(chan struct{})
	server := httptest.NewTLSServer(http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		flusher := writer.(http.Flusher)
		switch request.URL.Path {
		case "/headers":
			<-release
		case "/body":
			writer.Write([]byte("start"))
			flusher.Flush()
			<-release
		case "/slow":
			for range 8 {
				writer.Write([]byte("chunk"))
				flusher.Flush()
				time.Sleep(75 * time.Millisecond)
			}
		}
	}))
	defer server.Close()
	defer close(release)
	useTestTransport(t, server)

	for _, path := range []string{"/headers", "/body"} {
		if _, err := Fetch(server.URL + path); err == nil || !strings.Contains(err.Error(), "stalled") {
			t.Fatalf("%s: a stalled download was not cut off: %v", path, err)
		}
	}
	data, err := Fetch(server.URL + "/slow")
	if err != nil || !bytes.Equal(data, bytes.Repeat([]byte("chunk"), 8)) {
		t.Fatalf("a download that kept arriving was cut off: %q, %v", data, err)
	}
}
