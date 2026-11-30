package bundlearchive

import (
	"archive/zip"
	"bytes"
	"hash/crc32"
	"testing"
)

// TestZipEntryWithAWrongChecksumIsRejected proves extraction reads each entry
// to its end, where the ZIP reader checks the CRC-32: copying exactly the
// declared size stopped short of that check.
func TestZipEntryWithAWrongChecksumIsRejected(t *testing.T) {
	data := []byte("launcher")
	buffer := new(bytes.Buffer)
	writer := zip.NewWriter(buffer)
	entry, err := writer.CreateRaw(&zip.FileHeader{
		Name:               "bin/synesis",
		Method:             zip.Store,
		CRC32:              crc32.ChecksumIEEE(data) ^ 1,
		CompressedSize64:   uint64(len(data)),
		UncompressedSize64: uint64(len(data)),
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, err := entry.Write(data); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	if err := Extract(bytes.NewReader(buffer.Bytes()), t.TempDir()); err == nil {
		t.Fatal("ZIP entry with a wrong CRC-32 accepted")
	}
}
