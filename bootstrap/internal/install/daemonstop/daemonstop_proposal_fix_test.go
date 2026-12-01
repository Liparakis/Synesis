package daemonstop

import (
	"path/filepath"
	"testing"
)

// TestOnlyProgramsInVersionsAndBinRunFromTheInstallation proves uninstall
// ends only processes started from the installation's program directories,
// never one a user runs from elsewhere below the same root.
func TestOnlyProgramsInVersionsAndBinRunFromTheInstallation(t *testing.T) {
	root := t.TempDir()
	for image, want := range map[string]bool{
		filepath.Join(root, "versions", "0.1.0", "runtime", "bin", "java.exe"): true,
		filepath.Join(root, "bin", "synesis-mcp.exe"):                          true,
		filepath.Join(root, "projects", "tool.exe"):                            false,
		filepath.Join(root, "runtime", "bin", "java.exe"):                      false,
		filepath.Join(root, "tool.exe"):                                        false,
		filepath.Join(root+"-other", "bin", "tool.exe"):                        false,
	} {
		if got := runsFromInstallation(root, image); got != want {
			t.Errorf("runsFromInstallation(%s) = %v, want %v", image, got, want)
		}
	}
}
