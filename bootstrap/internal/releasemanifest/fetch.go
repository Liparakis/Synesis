package releasemanifest

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

// maxManifestBytes bounds the manifest and its signature: both are small text documents.
const maxManifestBytes = int64(1 << 20)

// MaxDownloadBytes bounds any single download.
const MaxDownloadBytes = int64(512 << 20)

// signatureSuffix names the detached signature beside a manifest URL.
const signatureSuffix = ".sig"

// URL schemes Fetch accepts.
const (
	fileScheme  = "file"
	httpsScheme = "https"
)

// connectTimeout bounds connecting, the TLS handshake and the wait for the
// response headers.
var connectTimeout = 30 * time.Second

// idleReadTimeout bounds the wait for each further part of a response body. It
// limits a stall, not the download, so a large bundle on a slow link completes.
var idleReadTimeout = 60 * time.Second

// httpsOnlyClient follows redirects only while they stay on HTTPS, so a
// release server cannot hand a download over to plain HTTP.
var httpsOnlyClient = &http.Client{CheckRedirect: func(request *http.Request, _ []*http.Request) error {
	if request.URL.Scheme != httpsScheme {
		return fmt.Errorf("redirect to %s refused: downloads require HTTPS", request.URL.Redacted())
	}
	return nil
}}

// FetchManifest downloads the manifest and its detached signature. A missing
// or empty signature is only usable when the manifest was loaded from a local
// file:// URL and self-declares developmentOnly; otherwise this is a hard
// failure. The actual accept/reject decision is made by Verify, not here.
func FetchManifest(raw string) ([]byte, []byte, error) {
	data, err := fetchLimited(raw, maxManifestBytes)
	if err != nil {
		return nil, nil, errors.New("manifest download failed or is too large")
	}
	signature, err := fetchLimited(raw+signatureSuffix, maxManifestBytes)
	signature = bytes.TrimSpace(signature)
	if err != nil || len(signature) == 0 {
		if unsignedAllowed(raw, data) {
			return data, nil, nil
		}
		return nil, nil, errors.New("manifest signature download failed")
	}
	decoded, err := base64.StdEncoding.DecodeString(string(signature))
	if err != nil || len(decoded) != ed25519.SignatureSize {
		return nil, nil, errors.New("manifest signature encoding invalid")
	}
	return data, decoded, nil
}

// Fetch retrieves at most MaxDownloadBytes from a file:// or https:// URL. Any
// other scheme, including plain http://, is rejected.
func Fetch(raw string) ([]byte, error) {
	return fetchLimited(raw, MaxDownloadBytes)
}

// ResolveArtifactURL turns a manifest artifact URL, which may be relative,
// into an absolute URL resolved against the manifest's own location.
func ResolveArtifactURL(manifestURL, raw string) string {
	u, err := url.Parse(raw)
	if err == nil && u.IsAbs() {
		return raw
	}
	base, err := url.Parse(manifestURL)
	if err != nil {
		return raw
	}
	base.Path = filepath.ToSlash(filepath.Join(filepath.Dir(base.Path), raw))
	return base.String()
}

// unsignedAllowed reports whether a manifest without a signature may go on to
// Verify: only one read from a local file that declares itself developmentOnly.
func unsignedAllowed(raw string, data []byte) bool {
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != fileScheme {
		return false
	}
	m, err := Parse(data)
	return err == nil && m.DevelopmentOnly
}

// fetchLimited retrieves raw like Fetch and fails when it holds more than limit bytes.
func fetchLimited(raw string, limit int64) ([]byte, error) {
	u, err := url.Parse(raw)
	if err != nil {
		return nil, err
	}
	var body io.ReadCloser
	switch u.Scheme {
	case fileScheme:
		body, err = os.Open(localPath(u))
	case httpsScheme:
		body, err = httpsBody(raw)
	default:
		return nil, errors.New("manifest and artifacts require HTTPS (file URLs are test-only)")
	}
	if err != nil {
		return nil, err
	}
	defer body.Close()
	data, err := io.ReadAll(io.LimitReader(body, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > limit {
		return nil, fmt.Errorf("download %s exceeds %d bytes", u.Redacted(), limit)
	}
	return data, nil
}

// localPath turns a file:// URL into a host path. On Windows the URL path
// /C:/x names the drive path C:/x.
func localPath(u *url.URL) string {
	path := u.Path
	if runtime.GOOS == "windows" && strings.HasPrefix(path, "/") && len(path) > 2 && path[2] == ':' {
		path = path[1:]
	}
	return filepath.FromSlash(path)
}

// httpsBody opens the body of a successful HTTPS GET of raw. The response
// headers must arrive within connectTimeout and each later part of the body
// within idleReadTimeout; the download as a whole has no deadline.
func httpsBody(raw string) (io.ReadCloser, error) {
	ctx, cancel := context.WithCancelCause(context.Background())
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, raw, nil) // #nosec G107 -- URL is an explicit release endpoint or local test server.
	if err != nil {
		cancel(nil)
		return nil, err
	}
	stalled := fmt.Errorf("download %s stalled: no data arrived in time", request.URL.Redacted())
	stall := time.AfterFunc(connectTimeout, func() { cancel(stalled) })
	stop := func() {
		stall.Stop()
		cancel(nil)
	}
	response, err := httpsOnlyClient.Do(request)
	if err != nil {
		err = stalledOr(ctx, err)
		stop()
		return nil, err
	}
	if response.StatusCode != http.StatusOK {
		response.Body.Close()
		stop()
		return nil, fmt.Errorf("download returned %s", response.Status)
	}
	stall.Reset(idleReadTimeout)
	return &stallGuardedBody{ReadCloser: response.Body, ctx: ctx, stall: stall, stop: stop}, nil
}

// stalledOr returns why ctx ended when it did, so a stalled download says so
// instead of reporting a bare cancellation, and err otherwise.
func stalledOr(ctx context.Context, err error) error {
	if cause := context.Cause(ctx); cause != nil {
		return cause
	}
	return err
}

// stallGuardedBody is a response body that is cut off when no data arrives
// for idleReadTimeout.
type stallGuardedBody struct {
	io.ReadCloser
	ctx   context.Context
	stall *time.Timer
	stop  func()
}

// Read reads from the body and, when data arrived, restarts the stall timer.
func (body *stallGuardedBody) Read(buffer []byte) (int, error) {
	count, err := body.ReadCloser.Read(buffer)
	if count > 0 {
		body.stall.Reset(idleReadTimeout)
	}
	if err != nil && err != io.EOF {
		err = stalledOr(body.ctx, err)
	}
	return count, err
}

// Close stops the stall timer and closes the body.
func (body *stallGuardedBody) Close() error {
	body.stop()
	return body.ReadCloser.Close()
}
