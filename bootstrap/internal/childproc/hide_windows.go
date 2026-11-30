//go:build windows

// Package childproc holds how the installer starts console helpers.
package childproc

import (
	"context"
	"fmt"
	"os/exec"
	"strings"
	"syscall"

	"golang.org/x/sys/windows"
)

// commandInterpreter is the program that runs a batch launcher.
const commandInterpreter = "cmd.exe"

// Hide keeps a console child, and anything it starts, from opening a console
// window. The Windows installer is a windowless program: without this, Windows
// gives every console helper it runs a visible console of its own. Redirected
// output still reaches the caller.
func Hide(command *exec.Cmd) {
	command.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: windows.CREATE_NO_WINDOW}
}

// Script returns a hidden command that runs the batch launcher with args.
//
// A batch file only runs through cmd.exe, which reads its command line as
// shell syntax: a launcher path such as C:\Users\Tom&Jerry\... would end the
// command at the ampersand and run the rest as a second command. The launcher
// is therefore quoted, and an argument or path cmd.exe would interpret even so
// is refused rather than passed on.
func Script(ctx context.Context, launcher string, args ...string) (*exec.Cmd, error) {
	if strings.ContainsAny(launcher, `"%!`) {
		return nil, fmt.Errorf("launcher path %q contains a character cmd.exe expands; expected a plain path", launcher)
	}
	for _, arg := range args {
		if arg == "" || strings.IndexFunc(arg, unsafeArgumentRune) >= 0 {
			return nil, fmt.Errorf("launcher argument %q is not a plain token; expected letters, digits, '.', '_' or '-'", arg)
		}
	}
	command := exec.CommandContext(ctx, commandInterpreter)
	Hide(command)
	// With /s, cmd.exe drops only the outermost pair of quotes and runs the rest as written.
	command.SysProcAttr.CmdLine = commandInterpreter + ` /d /s /c ""` + launcher + `" ` + strings.Join(args, " ") + `"`
	return command, nil
}

// unsafeArgumentRune reports whether r may not appear in a launcher argument,
// which cmd.exe receives unquoted.
func unsafeArgumentRune(r rune) bool {
	return !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || strings.ContainsRune("._-", r))
}
