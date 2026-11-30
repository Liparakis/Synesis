// Package bundlearchive reads and writes the bundle archives the installer handles.
// Archives are untrusted input: extraction rejects traversal, links, special
// files, and archives that expand beyond fixed bounds.
package bundlearchive

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
)

// MaxExtractedBytes bounds both the archive read into memory and the total
// size of the files it declares.
const MaxExtractedBytes = int64(512 << 20)

// maxArchiveFiles is the upper bound on entries; it guards against archive bombs.
const maxArchiveFiles = 10000

// zipMagic is the leading signature of a ZIP local file header.
const zipMagic = "PK\x03\x04"

// File modes extraction writes; no other mode bit of an archive entry reaches disk.
const (
	directoryMode  = os.FileMode(0o755)
	executableMode = os.FileMode(0o755)
	regularMode    = os.FileMode(0o644)
	executableBits = os.FileMode(0o111)
)

// Extract dispatches to the ZIP or tar.gz extractor based on the leading
// bytes, after capping the total decoded size read into memory.
func Extract(data io.Reader, destination string) error {
	bytesData, err := io.ReadAll(io.LimitReader(data, MaxExtractedBytes+1))
	if err != nil || int64(len(bytesData)) > MaxExtractedBytes {
		return errors.New("archive is too large")
	}
	if bytes.HasPrefix(bytesData, []byte(zipMagic)) {
		return extractZip(bytesData, destination)
	}
	return extractTarGz(bytesData, destination)
}

// ZipDirectory archives the regular files below root. Anything that is not a
// regular file, symlinks included, is refused.
func ZipDirectory(root string) ([]byte, error) {
	buffer := new(bytes.Buffer)
	writer := zip.NewWriter(buffer)
	if err := filepath.Walk(root, func(path string, info os.FileInfo, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		if info.IsDir() {
			return nil
		}
		if !info.Mode().IsRegular() {
			return errors.New("local bundle contains unsupported entry")
		}
		return addZipFile(writer, root, path, info)
	}); err != nil {
		_ = writer.Close()
		return nil, err
	}
	if err := writer.Close(); err != nil {
		return nil, err
	}
	return buffer.Bytes(), nil
}

// Flatten unwraps a single top-level directory some archive formats add (for
// example "synesis-0.2.0/..."), so the bundle root is the same however the
// archive was packaged.
func Flatten(staging string) string {
	entries, _ := os.ReadDir(staging)
	if len(entries) == 1 && entries[0].IsDir() {
		return filepath.Join(staging, entries[0].Name())
	}
	return staging
}

// SafeName rejects absolute paths and "../" traversal in an archive entry
// name, and normalizes it to the host's path separator.
func SafeName(name string) (string, error) {
	name = filepath.FromSlash(name)
	if name == "" || filepath.IsAbs(name) || filepath.VolumeName(name) != "" {
		return "", errors.New("absolute archive path")
	}
	clean := filepath.Clean(name)
	if clean == "." || clean == ".." || strings.HasPrefix(clean, ".."+string(filepath.Separator)) {
		return "", errors.New("archive traversal")
	}
	return clean, nil
}

// addZipFile deflates the regular file at path into writer under its
// slash-separated name relative to root.
func addZipFile(writer *zip.Writer, root, path string, info os.FileInfo) error {
	relative, err := filepath.Rel(root, path)
	if err != nil {
		return err
	}
	header, err := zip.FileInfoHeader(info)
	if err != nil {
		return err
	}
	header.Name = filepath.ToSlash(relative)
	header.Method = zip.Deflate
	entry, err := writer.CreateHeader(header)
	if err != nil {
		return err
	}
	input, err := os.Open(path)
	if err != nil {
		return err
	}
	defer input.Close()
	_, err = io.Copy(entry, input)
	return err
}

// extractZip writes the directories and regular files of a ZIP archive below destination.
func extractZip(data []byte, destination string) error {
	archive, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return err
	}
	if len(archive.File) > maxArchiveFiles {
		return errors.New("too many archive entries")
	}
	var total int64
	for _, entry := range archive.File {
		// Only plain files and directories: a link could point outside destination
		mode := entry.Mode()
		name, err := SafeName(entry.Name)
		if err != nil || (!mode.IsDir() && !mode.IsRegular()) {
			return errors.New("unsafe ZIP entry")
		}
		if err := reserveExtractedBytes(&total, int64(entry.UncompressedSize64)); err != nil {
			return err
		}
		target := filepath.Join(destination, name)
		if mode.IsDir() {
			if err := os.MkdirAll(target, directoryMode); err != nil {
				return err
			}
			continue
		}
		if err := extractZipFile(entry, target); err != nil {
			return err
		}
	}
	return nil
}

// extractZipFile writes one ZIP file entry to target. Reading it to the end
// lets the ZIP reader check the declared size and the CRC-32.
func extractZipFile(entry *zip.File, target string) error {
	input, err := entry.Open()
	if err != nil {
		return err
	}
	defer input.Close()
	return writeExtractedFile(target, entry.Mode(), input)
}

// extractTarGz writes the directories and regular files of a gzip-compressed
// tar archive below destination.
func extractTarGz(data []byte, destination string) error {
	reader, err := gzip.NewReader(bytes.NewReader(data))
	if err != nil {
		return err
	}
	defer reader.Close()
	tarReader := tar.NewReader(reader)
	var count int
	var total int64
	for {
		header, err := tarReader.Next()
		if errors.Is(err, io.EOF) {
			return nil
		}
		if err != nil {
			return err
		}
		count++
		if count > maxArchiveFiles || header.Size < 0 {
			return errors.New("unsafe TAR bounds")
		}
		name, err := SafeName(header.Name)
		if err != nil || header.Typeflag == tar.TypeSymlink || header.Typeflag == tar.TypeLink {
			return errors.New("unsafe TAR entry")
		}
		if err := reserveExtractedBytes(&total, header.Size); err != nil {
			return err
		}
		target := filepath.Join(destination, name)
		if header.Typeflag == tar.TypeDir {
			if err := os.MkdirAll(target, directoryMode); err != nil {
				return err
			}
			continue
		}
		if header.Typeflag != tar.TypeReg && header.Typeflag != tar.TypeRegA {
			return errors.New("unsupported TAR entry")
		}
		if err := writeExtractedFile(target, os.FileMode(header.Mode), tarReader); err != nil {
			return err
		}
	}
}

// reserveExtractedBytes is the shared zip/tar-bomb defense: it accounts an
// entry's declared size against the running total and rejects the archive
// if the cumulative extracted size would exceed MaxExtractedBytes.
func reserveExtractedBytes(total *int64, size int64) error {
	if size > MaxExtractedBytes-*total {
		return errors.New("archive expands beyond limit")
	}
	*total += size
	return nil
}

// writeExtractedFile creates (truncating) target with the safe form of
// archiveMode, creating parent directories as needed, and copies source into
// it. A failed write or close fails the extraction.
func writeExtractedFile(target string, archiveMode os.FileMode, source io.Reader) error {
	mode := safeFileMode(archiveMode)
	if err := os.MkdirAll(filepath.Dir(target), directoryMode); err != nil {
		return err
	}
	output, err := os.OpenFile(target, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, mode)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(output, source)
	closeErr := output.Close()
	if copyErr != nil {
		return copyErr
	}
	if closeErr != nil {
		return closeErr
	}
	// The umask may have narrowed the mode OpenFile applied
	_ = os.Chmod(target, mode)
	return nil
}

// safeFileMode collapses an archive entry's mode down to one of two known
// values, so no bit from an untrusted archive (e.g. setuid) ever reaches disk.
func safeFileMode(mode os.FileMode) os.FileMode {
	if mode&executableBits != 0 {
		return executableMode
	}
	return regularMode
}
