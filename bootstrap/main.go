// Command synesis-bootstrap is the self-updating installer for the Synesis
// CLI. It downloads a signed release manifest, verifies and extracts the
// platform-specific artifact, and manages one stable installation root.
package main

import (
	"crypto/ed25519"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"runtime"

	"synesis/bootstrap/internal/install"
	"synesis/bootstrap/internal/install/embedded"
	"synesis/bootstrap/internal/install/linkfirewall"
	"synesis/bootstrap/internal/protocol"
	"synesis/bootstrap/internal/releasemanifest"
	"synesis/bootstrap/internal/wizard"
)

// bootstrapVersion is the installer's own version, printed by the version command.
const bootstrapVersion = "0.1.0-dev.local"

// Exit codes besides a child's own.
const (
	exitFailure = 1
	exitUsage   = 2
)

// commands maps each command name to what runs it with the arguments after it.
// The version command and the activation hand-over are dispatched by main.
var commands = map[string]func(args []string) error{
	"install":             func(args []string) error { return install.RunInstall("install", args) },
	"update":              func(args []string) error { return install.RunInstall("update", args) },
	"repair":              func(args []string) error { return install.RunRepair(args) },
	"uninstall":           func(args []string) error { return install.RunUninstall(args) },
	"register-protocol":   protocol.RunRegister,
	"unregister-protocol": protocol.RunUnregister,
	"doctor":              install.RunDoctor,
}

// main pins the release trust root and dispatches the command named by the
// first argument; with none, it opens the setup wizard.
func main() {
	install.SetTrustRoot(ed25519.PublicKey(mustHex(manifestPublicKeyHex)))
	// The installer starts itself elevated with this command. It needs nothing
	// from the bundle, so it runs here and not after an unpacking hand-over.
	if len(os.Args) >= 2 && os.Args[1] == "link-firewall" {
		exitOnError(linkfirewall.RunElevated(os.Args[2:]))
		return
	}
	// The Windows wizard hosts an appended bundle itself, so its window opens
	// before the bundle is unpacked. Every other start unpacks first and hands
	// over to the installer inside the bundle.
	hostsBundle := runtime.GOOS == "windows" && len(os.Args) < 2
	if embedded.HasBundle() && !hostsBundle {
		exitWithChild(embedded.RunCommand(os.Args[1:]))
		return
	}
	if len(os.Args) < 2 {
		exitOnError(wizard.Run())
		return
	}

	name, args := os.Args[1], os.Args[2:]
	switch name {
	case "version":
		fmt.Printf("SYNESIS_BOOTSTRAP_VERSION=%s\n", bootstrapVersion)
	case "activate":
		exitWithChild(protocol.RunActivation(args))
	default:
		command, ok := commands[name]
		if !ok {
			usage()
			os.Exit(exitUsage)
		}
		exitOnError(command(args))
	}
}

// exitOnError reports err and exits with exitFailure; a nil err does nothing.
func exitOnError(err error) {
	if err == nil {
		return
	}
	fmt.Fprintln(os.Stderr, "ERROR="+err.Error())
	os.Exit(exitFailure)
}

// exitWithChild is exitOnError for a command that hands over to a child
// process: a child that exited unsuccessfully passes its exit code on.
func exitWithChild(err error) {
	var exitError *exec.ExitError
	if errors.As(err, &exitError) {
		os.Exit(exitError.ExitCode())
	}
	exitOnError(err)
}

// usage prints the commands the installer accepts.
func usage() {
	fmt.Println("synesis-installer [install|repair|uninstall|register-protocol|unregister-protocol|doctor|version]")
}

// mustHex decodes a hex constant compiled into the installer, panicking on a
// build mistake.
func mustHex(value string) []byte {
	result, err := hex.DecodeString(value)
	if err != nil {
		panic(err)
	}
	return result
}

// manifestPublicKeyHex is the release trust root, hex. It is the development
// placeholder until the owner pins the project release public key
// (docs/installation/packages.md). While the placeholder is pinned the
// unsigned developmentOnly file:// path still works; with any other key every
// manifest must be signed. No private key belongs here.
var manifestPublicKeyHex = releasemanifest.PlaceholderTrustRootHex
