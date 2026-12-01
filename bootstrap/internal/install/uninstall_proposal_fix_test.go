package install

import (
	"os"
	"path/filepath"
	"testing"
)

// TestUninstallRefusesANamedFolderThatIsNotAnInstallation proves that a
// folder named with --install-dir is left alone, and no process is stopped,
// unless it holds a valid current.json.
func TestUninstallRefusesANamedFolderThatIsNotAnInstallation(t *testing.T) {
	withoutPathMutation(t)
	stops := 0
	stopInstalledProcesses = func(string) error {
		stops++
		return nil
	}
	for name, pointer := range map[string]string{"missing": "", "invalid": `{"schemaVersion":1,"version":"0.1.0","payloadDirectory":"../escape"}`} {
		root := filepath.Join(t.TempDir(), "data")
		keep := filepath.Join(root, "bin", "keep.txt")
		if err := os.MkdirAll(filepath.Dir(keep), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(keep, []byte("user data"), 0o644); err != nil {
			t.Fatal(err)
		}
		if pointer != "" {
			if err := os.WriteFile(filepath.Join(root, "current.json"), []byte(pointer), 0o644); err != nil {
				t.Fatal(err)
			}
		}
		if err := RunUninstall([]string{"--install-dir", root, "--remove-metadata"}); err == nil {
			t.Fatalf("%s current.json: uninstall ran on a folder that is not an installation", name)
		}
		if data, err := os.ReadFile(keep); err != nil || string(data) != "user data" {
			t.Fatalf("%s current.json: refused uninstall touched user data: %q, %v", name, data, err)
		}
	}
	if stops != 0 {
		t.Fatalf("a refused uninstall stopped processes %d times", stops)
	}
}
