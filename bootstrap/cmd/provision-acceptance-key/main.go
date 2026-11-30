// Command provision-acceptance-key creates a user-scoped Ed25519 key for the
// explicit local Synesis acceptance signing profile.
package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"flag"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"runtime"

	"synesis/bootstrap/internal/releasemanifest"
)

// main provisions the acceptance key at --path, or the default user location.
func main() {
	path := flag.String("path", "", "private-key path")
	flag.Parse()
	if err := provision(*path); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

// provision creates a new acceptance signing key at explicit, or below
// LOCALAPPDATA when it is empty, and prints where it is and its public key.
// An existing key is never replaced.
func provision(explicit string) error {
	path := explicit
	if path == "" {
		base := os.Getenv("LOCALAPPDATA")
		if base == "" {
			return fmt.Errorf("LOCALAPPDATA is required on %s", runtime.GOOS)
		}
		path = filepath.Join(base, "Synesis", "secrets", "acceptance-manifest-signing.key")
	}
	path, err := filepath.Abs(path)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	public, private, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	// O_EXCL, not a prior Stat, so a key created meanwhile is never overwritten
	file, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if errors.Is(err, fs.ErrExist) {
		return fmt.Errorf("acceptance key already exists: %s", path)
	}
	if err != nil {
		return err
	}
	_, writeErr := file.WriteString(base64.StdEncoding.EncodeToString(private) + "\n")
	if closeErr := file.Close(); writeErr == nil {
		writeErr = closeErr
	}
	if writeErr != nil {
		_ = os.Remove(path)
		return writeErr
	}
	fmt.Printf("ACCEPTANCE_KEY_PATH=%s\nPUBLIC_KEY_B64=%s\nPUBLIC_KEY_ID=%s\n", path, base64.StdEncoding.EncodeToString(public), releasemanifest.AcceptanceKeyID(public))
	return nil
}
