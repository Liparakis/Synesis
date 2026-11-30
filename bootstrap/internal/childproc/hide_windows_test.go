//go:build windows

package childproc

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// TestScriptRunsLauncherBelowAPathWithShellCharacters proves a launcher whose
// path holds cmd.exe syntax, as in a user profile named Tom&Jerry, runs as one
// command and receives its arguments.
func TestScriptRunsLauncherBelowAPathWithShellCharacters(t *testing.T) {
	directory := filepath.Join(t.TempDir(), "Tom&Jerry (x) ^y")
	if err := os.MkdirAll(directory, 0o755); err != nil {
		t.Fatal(err)
	}
	launcher := filepath.Join(directory, "synesis.cmd")
	if err := os.WriteFile(launcher, []byte("@echo RAN [%1] [%2]\r\n@exit /b 7\r\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	command, err := Script(context.Background(), launcher, "version", "--execute")
	if err != nil {
		t.Fatal(err)
	}
	output, err := command.CombinedOutput()
	if command.ProcessState == nil || command.ProcessState.ExitCode() != 7 {
		t.Fatalf("launcher exit = %v, want 7; output %q", err, output)
	}
	if got := strings.TrimSpace(string(output)); got != "RAN [version] [--execute]" {
		t.Fatalf("launcher output = %q", got)
	}
}

// TestScriptRefusesWhatCmdWouldInterpret proves an argument or launcher path
// cmd.exe would expand is refused instead of reaching the shell.
func TestScriptRefusesWhatCmdWouldInterpret(t *testing.T) {
	for _, arg := range []string{"a&b", "a b", `a"b`, "%PATH%", ""} {
		if _, err := Script(context.Background(), `C:\x\synesis.cmd`, arg); err == nil {
			t.Fatalf("argument %q was accepted", arg)
		}
	}
	if _, err := Script(context.Background(), `C:\%TEMP%\synesis.cmd`); err == nil {
		t.Fatal("launcher path with % was accepted")
	}
}
