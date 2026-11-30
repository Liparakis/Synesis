package releasemanifest

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

// developmentManifest returns an unsigned developmentOnly manifest document.
func developmentManifest(t *testing.T) []byte {
	t.Helper()
	data, err := json.Marshal(Manifest{SchemaVersion: 1, Version: "0.1.0-dev.1", DevelopmentOnly: true, Artifacts: map[string]Artifact{"windows-x64": {URL: "x.zip", Size: 3, SHA256: hex.EncodeToString(make([]byte, sha256.Size))}}})
	if err != nil {
		t.Fatal(err)
	}
	return data
}

// TestEmptySignatureIsUnsignedOnlyForLocalFiles proves an empty .sig counts as
// no signature, which only a local developmentOnly manifest may have: before,
// an HTTPS server could serve an empty .sig and skip the signature.
func TestEmptySignatureIsUnsignedOnlyForLocalFiles(t *testing.T) {
	data := developmentManifest(t)
	path := filepath.Join(t.TempDir(), "manifest.json")
	if err := os.WriteFile(path, data, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path+signatureSuffix, []byte("\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, signature, err := FetchManifest(fileURL(path)); err != nil || len(signature) != 0 {
		t.Fatalf("local development manifest with an empty signature: %v", err)
	}

	server := httptest.NewTLSServer(http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		if request.URL.Path == "/manifest.json" {
			_, _ = writer.Write(data)
		}
	}))
	defer server.Close()
	useTestTransport(t, server)
	if _, _, err := FetchManifest(server.URL + "/manifest.json"); err == nil {
		t.Fatal("HTTPS development manifest with an empty signature accepted unsigned")
	}
}

// TestFetchRefusesARedirectToPlainHTTP proves an HTTPS download cannot be
// handed over to an unencrypted location.
func TestFetchRefusesARedirectToPlainHTTP(t *testing.T) {
	plain := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
		_, _ = writer.Write([]byte("artifact"))
	}))
	defer plain.Close()
	server := httptest.NewTLSServer(http.RedirectHandler(plain.URL+"/artifact", http.StatusFound))
	defer server.Close()
	useTestTransport(t, server)
	if _, err := Fetch(server.URL + "/artifact"); err == nil {
		t.Fatal("redirect to plain HTTP followed")
	}
}

// TestFetchManifestRefusesAnOversizedManifest proves the manifest bound is
// enforced while reading, not after reading up to the artifact bound.
func TestFetchManifestRefusesAnOversizedManifest(t *testing.T) {
	path := filepath.Join(t.TempDir(), "manifest.json")
	if err := os.WriteFile(path, bytes.Repeat([]byte(" "), int(maxManifestBytes)+1), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, _, err := FetchManifest(fileURL(path)); err == nil {
		t.Fatal("oversized manifest accepted")
	}
}

// useTestTransport makes the HTTPS client trust server's certificate for the test.
func useTestTransport(t *testing.T, server *httptest.Server) {
	t.Helper()
	previous := httpsOnlyClient.Transport
	httpsOnlyClient.Transport = server.Client().Transport
	t.Cleanup(func() { httpsOnlyClient.Transport = previous })
}
