//go:build windows

package userpath

import (
	"errors"
	"strings"
	"testing"

	"synesis/bootstrap/internal/install/layout"
)

// TestReadWindowsUserPathReadsTheRegistryLosslessly reads the real user PATH,
// read-only, and checks it comes back whole with a known type: the reg.exe
// reader it replaced decoded the value through the console code page.
func TestReadWindowsUserPathReadsTheRegistryLosslessly(t *testing.T) {
	value, valueType, err := readWindowsUserPathImpl()
	if err != nil {
		t.Fatal(err)
	}
	if valueType != stringType && valueType != expandStringType {
		t.Fatalf("value type = %q", valueType)
	}
	if strings.ContainsRune(value, '\uFFFD') {
		t.Fatalf("user PATH holds a replacement character: %q", value)
	}
}

// TestWindowsUserPathReadFailureWritesNothing proves an unreadable user PATH
// stops the update instead of being replaced by the Synesis entry alone.
func TestWindowsUserPathReadFailureWritesNothing(t *testing.T) {
	previousRead, previousWrite := readWindowsUserPath, writeWindowsUserPath
	t.Cleanup(func() { readWindowsUserPath, writeWindowsUserPath = previousRead, previousWrite })
	readFailure := errors.New("registry unavailable")
	readWindowsUserPath = func() (string, string, error) { return "", "", readFailure }
	writeWindowsUserPath = func(string, string) error {
		t.Fatal("user PATH written after a failed read")
		return nil
	}
	if err := updateWindowsUserPath(layout.Paths{Bin: `C:\Synesis\bin`}, true); !errors.Is(err, readFailure) {
		t.Fatalf("update error = %v, want the read failure", err)
	}
}
