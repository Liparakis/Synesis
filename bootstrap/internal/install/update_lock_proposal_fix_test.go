package install

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"testing"

	"synesis/bootstrap/internal/install/layout"
)

// TestUpdateLockOfAGoneProcessIsReclaimed proves a lock left by a crashed
// process no longer blocks every later update, while a lock whose owner still
// runs, or that cannot be read, still does.
func TestUpdateLockOfAGoneProcessIsReclaimed(t *testing.T) {
	paths, err := layout.Resolve(filepath.Join(t.TempDir(), "Synesis"))
	if err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(paths.Admin, 0o755); err != nil {
		t.Fatal(err)
	}
	gone := exitedProcessID(t)
	for name, record := range map[string]string{
		"live owner": fmt.Sprintf(`{"schemaVersion":1,"pid":%d,"nonce":"live"}`, os.Getpid()),
		"torn":       "",
	} {
		if err := os.WriteFile(paths.Lock, []byte(record), 0o600); err != nil {
			t.Fatal(err)
		}
		if _, err := acquireUpdateLock(paths, "repair"); err == nil || err.Error() != "update execution busy" {
			t.Fatalf("%s lock was taken over: %v", name, err)
		}
	}

	if err := os.WriteFile(paths.Lock, []byte(fmt.Sprintf(`{"schemaVersion":1,"pid":%d,"nonce":"crashed"}`, gone)), 0o600); err != nil {
		t.Fatal(err)
	}
	unlock, err := acquireUpdateLock(paths, "repair")
	if err != nil {
		t.Fatalf("lock of a gone process was not reclaimed: %v", err)
	}
	if _, err := acquireUpdateLock(paths, "repair"); err == nil {
		t.Fatal("a reclaimed lock was not held")
	}
	unlock()
	if _, err := os.Stat(paths.Lock); !os.IsNotExist(err) {
		t.Fatalf("released lock remains: %v", err)
	}
}

// exitedProcessID starts this test binary with no tests to run, waits for it
// to exit, and returns its process identifier.
func exitedProcessID(t *testing.T) int {
	t.Helper()
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	command := exec.Command(executable, "-test.run=^$")
	if err := command.Run(); err != nil {
		t.Fatal(err)
	}
	return command.Process.Pid
}
