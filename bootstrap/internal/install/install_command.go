package install

import (
	"bytes"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"synesis/bootstrap/internal/bundlearchive"
	"synesis/bootstrap/internal/install/bundlecheck"
	"synesis/bootstrap/internal/install/installfs"
	"synesis/bootstrap/internal/install/layout"
	"synesis/bootstrap/internal/payload"
	"synesis/bootstrap/internal/releasemanifest"
)

// Values a local bundle's synthesized manifest carries in place of release metadata.
const (
	localChannel     = "local"
	localPublishedAt = "local"
	localArtifactURL = "local"
)

// Help texts of the flags install and repair share.
const (
	installDirUsage     = "installation root"
	skipPathUpdateUsage = "do not modify the user PATH (disposable acceptance only)"
	allowLinkUsage      = "add the Windows Firewall rule that lets other computers connect (asks for administrator approval)"
)

// OperationProgress reports completed backend boundaries without estimating time or bytes.
// A nil observer keeps command-line operation behavior unchanged.
type OperationProgress func(stage, status, detail string)

// verifiedRelease is a release whose manifest and archive passed the checks
// of the path that produced it, ready to prepare or activate.
type verifiedRelease struct {
	manifest     releasemanifest.Manifest
	manifestData []byte
	signature    []byte
	archive      []byte
}

// ReportOperation delivers one backend boundary to every non-nil observer.
func ReportOperation(observers []OperationProgress, stage, status, detail string) {
	for _, observer := range observers {
		if observer != nil {
			observer(stage, status, detail)
		}
	}
}

// RunInstall implements both "install" and "update": fetch and verify the
// manifest, resolve the platform-appropriate artifact, verify its checksum,
// and atomically activate it.
func RunInstall(operation string, args []string, observers ...OperationProgress) (err error) {
	flags := flag.NewFlagSet(operation, flag.ContinueOnError)
	manifestURL := flags.String("manifest", os.Getenv("SYNESIS_MANIFEST_URL"), "manifest URL")
	bundlePath := flags.String("bundle", "", "verified local bundle path")
	installDir := flags.String("install-dir", "", installDirUsage)
	prepare := flags.Bool("prepare", false, "prepare an immutable update plan")
	execute := flags.Bool("execute", false, "execute a prepared update plan")
	acceptance := flags.Bool("acceptance", false, "use the explicitly configured local acceptance trust root")
	skipPathUpdate := flags.Bool("skip-path-update", false, skipPathUpdateUsage)
	allowLink := flags.Bool("allow-link", false, allowLinkUsage)
	planID := flags.String("plan", "", "prepared update plan ID")
	rollback := flags.Bool("rollback", false, "roll back the last successful update")
	if err := flags.Parse(args); err != nil {
		return err
	}
	paths, err := layout.Resolve(*installDir)
	if err != nil {
		return err
	}
	// Install, update and rollback all change the active runtime, the program
	// the firewall rule must name, so each that succeeds ends with this step.
	defer func() {
		if err == nil && !*prepare {
			reportLinkFirewall(paths.Root, *allowLink)
		}
	}()
	if *rollback {
		return rollbackVersioned(paths)
	}
	if *execute {
		if *planID == "" {
			return errors.New("--execute requires --plan")
		}
		return executeUpdatePlan(paths, *planID)
	}
	if operation == "update" && !*prepare {
		return errors.New("update requires --prepare or --execute")
	}

	release, err := loadRelease(operation, *bundlePath, *manifestURL, *acceptance, observers)
	if err != nil {
		return err
	}
	if *prepare {
		id, err := prepareUpdatePlan(paths, release.manifest, release.manifestData, release.signature, release.archive, *acceptance)
		if err != nil {
			return err
		}
		fmt.Printf("UPDATE_RESULT=PREPARED\nPLAN_ID=%s\n", id)
		return nil
	}
	if err := activateVersioned(paths, release.manifest, release.manifestData, release.archive, operation, nil, !*skipPathUpdate, observers...); err != nil {
		return err
	}
	fmt.Printf("INSTALL_RESULT=SUCCESS\nVERSION=%s\nPLATFORM=%s\n", release.manifest.Version, releasemanifest.PlatformID())
	return nil
}

// RunRepair reinstalls the bundled application payload without invoking any
// provider lifecycle command or modifying project workspaces. Installation
// bookkeeping (the active payload pointer and integrity manifest) is updated
// because those records are required to activate the repaired binaries safely.
func RunRepair(args []string, observers ...OperationProgress) error {
	flags := flag.NewFlagSet("repair", flag.ContinueOnError)
	bundlePath := flags.String("bundle", "", "local bundle directory or archive")
	installDir := flags.String("install-dir", "", installDirUsage)
	skipPathUpdate := flags.Bool("skip-path-update", false, skipPathUpdateUsage)
	allowLink := flags.Bool("allow-link", false, allowLinkUsage)
	if err := flags.Parse(args); err != nil {
		return err
	}
	if *bundlePath == "" {
		var err error
		*bundlePath, err = bundlecheck.RunningRoot()
		if err != nil {
			return errors.New("repair requires --bundle when the installer is not inside a bundle")
		}
	}
	release, err := verifyLocalBundle(*bundlePath, "Verifying the local repair bundle", observers)
	if err != nil {
		return err
	}
	paths, err := layout.Resolve(*installDir)
	if err != nil {
		return err
	}
	if !installfs.FileExists(paths.Root) {
		return errors.New("no Synesis installation found to repair")
	}
	if err := activateVersioned(paths, release.manifest, release.manifestData, release.archive, "repair", nil, !*skipPathUpdate, observers...); err != nil {
		return err
	}
	fmt.Printf("REPAIR_RESULT=SUCCESS\nVERSION=%s\nPLATFORM=%s\n", release.manifest.Version, releasemanifest.PlatformID())
	reportLinkFirewall(paths.Root, *allowLink)
	return nil
}

// loadRelease returns the release an install or update prepare acts on: the
// local bundle when one is named, otherwise the signed manifest's artifact.
func loadRelease(operation, bundlePath, manifestURL string, acceptance bool, observers []OperationProgress) (verifiedRelease, error) {
	if bundlePath != "" {
		if operation == "update" {
			return verifiedRelease{}, errors.New("local bundles support install or repair; use a signed manifest for update")
		}
		return verifyLocalBundle(bundlePath, "Verifying the local bundle", observers)
	}
	if manifestURL == "" {
		return verifiedRelease{}, errors.New("SYNESIS_MANIFEST_URL or --manifest is required")
	}
	return fetchSignedRelease(manifestURL, acceptance)
}

// fetchSignedRelease downloads the manifest at manifestURL, applies the trust
// policy to it, and downloads this platform's artifact, which must match the
// size and SHA-256 the manifest names.
func fetchSignedRelease(manifestURL string, acceptance bool) (verifiedRelease, error) {
	data, signature, err := releasemanifest.FetchManifest(manifestURL)
	if err != nil {
		return verifiedRelease{}, err
	}
	m, err := releasemanifest.Parse(data)
	if err != nil {
		return verifiedRelease{}, errors.New("manifest signature or contents invalid")
	}
	if err := verifyManifestAuthenticity(m, data, signature, acceptance); err != nil {
		return verifiedRelease{}, err
	}
	selected, ok := m.Artifacts[releasemanifest.PlatformID()]
	if !ok {
		return verifiedRelease{}, fmt.Errorf("unsupported platform: %s", releasemanifest.PlatformID())
	}
	archive, err := releasemanifest.Fetch(releasemanifest.ResolveArtifactURL(manifestURL, selected.URL))
	if err != nil {
		return verifiedRelease{}, err
	}
	if int64(len(archive)) != selected.Size || !releasemanifest.MatchesSHA256(archive, selected.SHA256) {
		return verifiedRelease{}, errors.New("artifact size or SHA-256 mismatch")
	}
	return verifiedRelease{manifest: m, manifestData: data, signature: signature, archive: archive}, nil
}

// verifyLocalBundle loads the local bundle at path, reporting the verify stage
// with the working detail given.
func verifyLocalBundle(path, working string, observers []OperationProgress) (verifiedRelease, error) {
	ReportOperation(observers, "verify", "working", working)
	release, err := loadLocalBundle(path)
	if err != nil {
		return verifiedRelease{}, err
	}
	ReportOperation(observers, "verify", "done", "Local bundle verified")
	return release, nil
}

// loadLocalBundle turns an extracted bundle or a downloaded bundle archive
// into the same verified input used by the signed-manifest installer. Local
// installation is intentionally self-contained: the archive is not fetched
// and no provider command is run.
func loadLocalBundle(path string) (verifiedRelease, error) {
	archive, err := readLocalArchive(path)
	if err != nil {
		return verifiedRelease{}, err
	}
	staging, err := os.MkdirTemp("", "synesis-local-bundle-")
	if err != nil {
		return verifiedRelease{}, err
	}
	defer os.RemoveAll(staging)
	if err := bundlearchive.Extract(bytes.NewReader(archive), staging); err != nil {
		return verifiedRelease{}, err
	}
	bundle := bundlearchive.Flatten(staging)
	versionData, err := os.ReadFile(filepath.Join(bundle, "VERSION"))
	if err != nil {
		return verifiedRelease{}, errors.New("local bundle missing VERSION")
	}
	version := strings.TrimSpace(string(versionData))
	if !releasemanifest.ValidVersion(version) {
		return verifiedRelease{}, errors.New("local bundle VERSION invalid")
	}
	if err := bundlecheck.ValidateVersion(bundle, version); err != nil {
		return verifiedRelease{}, err
	}
	m := releasemanifest.Manifest{
		SchemaVersion: releasemanifest.ManifestSchemaVersion,
		Channel:       localChannel,
		Version:       version,
		PublishedAt:   localPublishedAt,
		Artifacts: map[string]releasemanifest.Artifact{releasemanifest.PlatformID(): {
			URL:    localArtifactURL,
			SHA256: payload.Digest(archive),
			Size:   int64(len(archive)),
		}},
	}
	data, err := json.Marshal(m)
	if err != nil {
		return verifiedRelease{}, err
	}
	return verifiedRelease{manifest: m, manifestData: data, archive: archive}, nil
}

// readLocalArchive returns the bundle archive at path, zipping it first when
// path is an extracted bundle directory.
func readLocalArchive(path string) ([]byte, error) {
	info, err := os.Stat(path)
	if err != nil {
		return nil, err
	}
	var archive []byte
	if info.IsDir() {
		archive, err = bundlearchive.ZipDirectory(path)
	} else {
		archive, err = os.ReadFile(path)
	}
	if err != nil {
		return nil, err
	}
	if int64(len(archive)) > bundlearchive.MaxExtractedBytes {
		return nil, errors.New("bundle is too large")
	}
	return archive, nil
}
