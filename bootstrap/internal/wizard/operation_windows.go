//go:build windows

package wizard

import (
	"fmt"
	"strings"
	"time"
	"unsafe"

	"synesis/bootstrap/internal/install"
	"synesis/bootstrap/internal/install/installfs"
	"synesis/bootstrap/internal/install/layout"
	"synesis/bootstrap/internal/protocol"
	"synesis/bootstrap/internal/wizard/draw"
	"synesis/bootstrap/internal/wizard/win32"
)

// installerOperationSteps lists the steps the progress page shows for action.
func installerOperationSteps(action installerAction, metadata bool) []installerStep {
	if action == installerActionUninstall {
		metadataTitle := "Preserve metadata"
		if metadata {
			metadataTitle = "Remove metadata"
		}
		return []installerStep{
			{id: "shell", title: "Remove shell integration", status: "pending"},
			{id: "runtime", title: "Remove application files", status: "pending"},
			{id: "metadata", title: metadataTitle, status: "pending"},
			{id: "cleanup", title: "Clean obsolete installer files", status: "pending"},
		}
	}
	return []installerStep{
		{id: "verify", title: "Verify local bundle", status: "pending"},
		{id: "runtime", title: "Activate runtime files", status: "pending"},
		{id: "shell", title: "Update shell integration", status: "pending"},
		{id: "protocol", title: "Register synesis:// link handler", status: "pending"},
	}
}

// startOperation runs the chosen operation on a background goroutine and
// posts installerMessageDone to the window when it ends.
func (w *installerWizard) startOperation() {
	if w.busy {
		return
	}
	w.busy = true
	unpack := w.awaitBundle
	if w.action == installerActionUninstall {
		unpack = nil
	}
	steps := installerOperationSteps(w.action, w.metadata)
	if unpack != nil {
		steps = append([]installerStep{{id: "unpack", title: "Unpack the installer", status: "pending"}}, steps...)
	}
	w.mu.Lock()
	w.steps = steps
	w.logEntries = nil
	w.operationStatus = "Preparing the operation..."
	w.result = installerOperationResult{}
	w.mu.Unlock()
	w.logRendered = 0
	win32.SendMessage.Call(w.controls[controlProgressLog], lbResetContent, 0, 0)
	w.showPage(installerPageProgress)
	root := w.installRoot
	action := w.action
	metadata := w.metadata
	shortcut := w.shortcut && action == installerActionInstall
	allowLink := w.allowLink && action == installerActionInstall
	bundle := w.bundle
	execute := w.executeOperation
	if execute == nil {
		execute = executeInstallerOperation
	}
	go func() {
		var result installerOperationResult
		if unpack != nil {
			w.reportProgress("unpack", "working", "Unpacking the installer")
			if bundle, result.err = unpack(); result.err == nil {
				result.err = installRootOutsideBundle(bundle, root)
			}
			if result.err == nil {
				w.reportProgress("unpack", "done", "Installer unpacked")
			}
		}
		if result.err == nil {
			result = execute(root, bundle, action, metadata, w.reportProgress)
		}
		if result.err == nil && shortcut {
			if failure := addDesktopShortcut(root); failure != "" {
				result.warning = strings.TrimSpace(result.warning + " " + failure)
				w.reportProgress("protocol", "warning", failure)
			} else {
				w.reportProgress("protocol", "done", "Synesis UI shortcut added to the desktop")
			}
		}
		if result.err == nil && allowLink {
			w.reportProgress("protocol", "working", "Waiting for administrator approval of the firewall rule")
			if err := allowLinkSessions(root); err != nil {
				failure := "Other computers cannot connect yet; the firewall rule was not added: " + err.Error()
				result.warning = strings.TrimSpace(result.warning + " " + failure)
				w.reportProgress("protocol", "warning", failure)
			} else {
				w.reportProgress("protocol", "done", "Other computers can connect to this one")
			}
		}
		if result.err != nil {
			w.reportProgress("", "failed", result.err.Error())
		}
		w.mu.Lock()
		w.result = result
		w.mu.Unlock()
		win32.PostMessage.Call(w.hwnd, installerMessageDone, 0, 0)
	}()
}

// executeInstallerOperation runs install, repair or uninstall for root with
// the bundle, and on success registers the link handler and the options chosen.
func executeInstallerOperation(root, bundle string, action installerAction, metadata bool, observer install.OperationProgress) installerOperationResult {
	result := installerOperationResult{}
	paths, err := layout.Resolve(root)
	if err != nil {
		result.err = err
		return result
	}
	if action == installerActionUninstall {
		args := []string{"--install-dir", paths.Root}
		if metadata {
			args = append(args, "--remove-metadata")
		}
		result.err = install.RunUninstall(args, observer)
		return result
	}
	args := []string{"--bundle", bundle, "--install-dir", paths.Root}
	if installfs.FileExists(paths.Current) {
		result.err = install.RunRepair(args, observer)
	} else {
		result.err = install.RunInstall("install", args, observer)
	}
	if result.err == nil {
		install.ReportOperation([]install.OperationProgress{observer}, "protocol", "working", "Registering the owned synesis:// link handler")
		if registrationErr := protocol.Register(paths); registrationErr != nil {
			result.warning = "Windows could not register the synesis:// link handler: " + registrationErr.Error()
			install.ReportOperation([]install.OperationProgress{observer}, "protocol", "warning", result.warning)
		} else {
			install.ReportOperation([]install.OperationProgress{observer}, "protocol", "done", "The synesis:// link handler is registered")
		}
	}
	return result
}

// reportProgress runs on the worker; the posted message is the only UI boundary.
func (w *installerWizard) reportProgress(stage, status, detail string) {
	// Bound retained diagnostics, including untrusted filesystem/error text.
	detail = strings.Map(func(r rune) rune {
		if r < 32 {
			return ' '
		}
		return r
	}, detail)
	if len([]rune(detail)) > 512 {
		detail = string([]rune(detail)[:509]) + "..."
	}
	w.mu.Lock()
	for i := range w.steps {
		if w.steps[i].id == stage || (stage == "" && status == "failed" && w.steps[i].status == "working") {
			w.steps[i].status, w.steps[i].detail = status, detail
		}
	}
	w.operationStatus = detail
	w.logEntries = append(w.logEntries, installerLogEntry{status: status, detail: detail})
	if len(w.logEntries) > 200 {
		w.logEntries = append([]installerLogEntry(nil), w.logEntries[len(w.logEntries)-200:]...)
	}
	w.mu.Unlock()
	win32.PostMessage.Call(w.hwnd, installerMessageProgress, 0, 0)
}

// refreshProgress shows the latest status, steps and log on the progress page.
func (w *installerWizard) refreshProgress() {
	w.mu.Lock()
	status := w.operationStatus
	entries := append([]installerLogEntry(nil), w.logEntries...)
	steps := append([]installerStep(nil), w.steps...)
	w.mu.Unlock()
	win32.SetText(w.controls[controlProgressStatus], status)
	count := fmt.Sprintf("%d of %d", completedInstallerSteps(steps), len(steps))
	if len(steps) > 0 {
		w.progressMotion.SetTarget(float64(completedInstallerSteps(steps))/float64(len(steps)), time.Now())
	}
	win32.SetText(w.controls[controlProgressCount], count)
	win32.SetText(w.controls[controlProgressBar], count+" steps complete")
	win32.InvalidateRect.Call(w.controls[controlProgressBar], 0, 0)
	var accessible []string
	for _, step := range steps {
		accessible = append(accessible, step.title+": "+step.status)
	}
	win32.SetText(w.controls[controlProgressSteps], strings.Join(accessible, "; "))
	list := w.controls[controlProgressLog]
	top, _, _ := win32.SendMessage.Call(list, lbGetTopIndex, 0, 0)
	followTail := int(top)+installerLogRows >= w.logRendered
	win32.SendMessage.Call(list, lbResetContent, 0, 0)
	for _, entry := range entries {
		text := "[" + entry.status + "] " + entry.detail
		win32.SendMessage.Call(list, lbAddString, 0, uintptr(unsafe.Pointer(win32.MustUTF16(text))))
	}
	w.logRendered = len(entries)
	if followTail && len(entries) > installerLogRows {
		top = uintptr(len(entries) - installerLogRows)
	}
	win32.SendMessage.Call(list, lbSetTopIndex, top, 0)
	win32.InvalidateRect.Call(w.controls[controlProgressSteps], 0, 0)
	win32.InvalidateRect.Call(list, 0, 1)
}

// installerLogRows is how many log lines the progress page shows at once.
const installerLogRows = 4

// List box messages.
const (
	lbAddString     = 0x0180
	lbResetContent  = 0x0184
	lbGetTopIndex   = 0x018e
	lbSetTopIndex   = 0x0197
	lbSetItemHeight = 0x01a0
)

// handleDone shows the result page once the operation has ended and the
// progress bar has reached its end.
func (w *installerWizard) handleDone() {
	w.mu.Lock()
	w.mu.Unlock() // acquire the worker's final result before presenting it
	w.refreshProgress()
	if w.result.err == nil && w.progressMotion.Target == 1 && w.progressTimer != 0 {
		// Let the final verified step reach the end before showing the result.
		w.progressComplete = time.Now().Add(draw.ProgressEase + 80*time.Millisecond)
		return
	}
	w.busy = false
	w.showPage(installerPageResult)
}

// closeOrWarn closes the window, or explains why not while an operation runs.
func (w *installerWizard) closeOrWarn() {
	if w.busy {
		win32.ShowMessage(w.hwnd, "Synesis Setup", "The current operation is still running. Please wait for it to finish.", win32.MbIconInformation)
		return
	}
	win32.DestroyWindow.Call(w.hwnd)
}

// completedInstallerSteps counts the steps that finished successfully.
// Count only completed stages; no estimate of bytes, elapsed time or partial
// work is implied by the bar. Warnings and failed steps are not successes.
func completedInstallerSteps(steps []installerStep) int {
	completed := 0
	for _, step := range steps {
		if step.status == "done" {
			completed++
		}
	}
	return completed
}
