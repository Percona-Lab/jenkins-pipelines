package main

import (
	"archive/tar"
	"bytes"
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

const missingRootDepSBOM = `{
  "bomFormat": "CycloneDX",
  "specVersion": "1.5",
  "version": 1,
  "metadata": {
    "component": {
      "type": "application",
      "bom-ref": "pkg:rpm/percona-backup-mongodb@2.17.0",
      "name": "percona-backup-mongodb",
      "version": "2.17.0"
    }
  },
  "components": [
    {
      "type": "library",
      "bom-ref": "pkg:golang/example.com/foo@v1.0.0",
      "name": "foo",
      "version": "v1.0.0",
      "purl": "pkg:golang/example.com/foo@v1.0.0"
    }
  ],
  "dependencies": [
    {
      "ref": "pkg:golang/example.com/foo@v1.0.0"
    }
  ]
}`

const validNonJavaSBOM = `{
  "bomFormat": "CycloneDX",
  "specVersion": "1.5",
  "version": 1,
  "metadata": {
    "component": {
      "type": "application",
      "bom-ref": "pkg:rpm/percona-backup-mongodb@2.17.0",
      "name": "percona-backup-mongodb",
      "version": "2.17.0"
    }
  },
  "components": [
    {
      "type": "library",
      "bom-ref": "pkg:golang/example.com/foo@v1.0.0",
      "name": "foo",
      "version": "v1.0.0",
      "purl": "pkg:golang/example.com/foo@v1.0.0"
    }
  ],
  "dependencies": [
    {
      "ref": "pkg:rpm/percona-backup-mongodb@2.17.0",
      "dependsOn": ["pkg:golang/example.com/foo@v1.0.0"]
    }
  ]
}`

func makeTar(t *testing.T, files map[string]string) *bytes.Buffer {
	t.Helper()
	var buf bytes.Buffer
	tw := tar.NewWriter(&buf)
	for name, content := range files {
		hdr := &tar.Header{
			Name:     name,
			Mode:     0o644,
			Size:     int64(len(content)),
			Typeflag: tar.TypeReg,
		}
		if err := tw.WriteHeader(hdr); err != nil {
			t.Fatal(err)
		}
		if _, err := tw.Write([]byte(content)); err != nil {
			t.Fatal(err)
		}
	}
	if err := tw.Close(); err != nil {
		t.Fatal(err)
	}
	return &buf
}

// writeTarFile writes the files as an uncompressed tar and opens it for reading.
func writeTarFile(t *testing.T, files map[string]string) *os.File {
	t.Helper()
	p := filepath.Join(t.TempDir(), "layer.tar")
	if err := os.WriteFile(p, makeTar(t, files).Bytes(), 0o644); err != nil {
		t.Fatal(err)
	}
	f, err := os.Open(p)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { f.Close() })
	return f
}

const noComponentsSBOM = `{
  "bomFormat": "CycloneDX",
  "specVersion": "1.6",
  "version": 1,
  "metadata": {
    "component": {"type": "library", "bom-ref": "pkg:pypi/filelock@4.3.2", "name": "filelock", "version": "4.3.2"}
  },
  "components": []
}`

const sbomPath = "usr/share/doc/percona-backup-mongodb/percona-backup-mongodb-2.17.0.cdx.json"

func TestScanMissingRootDep(t *testing.T) {
	f := writeTarFile(t, map[string]string{sbomPath: missingRootDepSBOM})
	r, err := scanLayer(context.Background(), f)
	findings := r.scan
	if err != nil {
		t.Fatalf("unexpected scan error: %v", err)
	}
	if len(findings) != len(scanners) {
		t.Fatalf("expected %d findings, got %v", len(scanners), findings)
	}
	for _, fd := range findings {
		if !strings.Contains(fd.err.Error(), "missing dependencies of root component") {
			t.Fatalf("unexpected error from %s: %v", fd.scanner, fd.err)
		}
	}
}

func TestScanValidNonJavaSBOM(t *testing.T) {
	f := writeTarFile(t, map[string]string{sbomPath: validNonJavaSBOM})
	r, err := scanLayer(context.Background(), f)
	findings := r.scan
	if err != nil {
		t.Fatalf("unexpected scan error: %v", err)
	}
	if len(findings) != 0 {
		t.Fatalf("expected 0 findings, got %v", findings)
	}
}

// claircore v1.6.6+ skips SBOMs with no components instead of failing.
func TestScanNoComponentsSBOM(t *testing.T) {
	f := writeTarFile(t, map[string]string{
		"usr/lib/mysqlsh/lib/python3.11/site-packages/filelock-4.3.2.dist-info/sboms/filelock.cdx.json": noComponentsSBOM,
	})
	r, err := scanLayer(context.Background(), f)
	findings := r.scan
	if err != nil {
		t.Fatalf("unexpected scan error: %v", err)
	}
	if len(findings) != 0 {
		t.Fatalf("expected 0 findings, got %v", findings)
	}
}

func TestScanNoSBOMs(t *testing.T) {
	f := writeTarFile(t, map[string]string{"etc/os-release": "NAME=UBI\n"})
	r, err := scanLayer(context.Background(), f)
	findings := r.scan
	if err != nil {
		t.Fatalf("unexpected scan error: %v", err)
	}
	if len(findings) != 0 {
		t.Fatalf("expected 0 findings, got %v", findings)
	}
}

func TestScanEmptyTar(t *testing.T) {
	p := filepath.Join(t.TempDir(), "empty.tar")
	if err := os.WriteFile(p, nil, 0o644); err != nil {
		t.Fatal(err)
	}
	f, err := os.Open(p)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if _, err := scanLayer(context.Background(), f); err == nil {
		t.Fatal("expected error for empty tar stream")
	}
}

func TestScanListsEveryFailingFile(t *testing.T) {
	bad1 := "usr/share/doc/a/a.cdx.json"
	bad2 := "usr/share/doc/b/b.cdx.json"
	good := "usr/share/doc/c/c.cdx.json"
	f := writeTarFile(t, map[string]string{
		bad1: missingRootDepSBOM,
		bad2: missingRootDepSBOM,
		good: validNonJavaSBOM,
		"usr/lib/mysqlsh/lib/python3.11/site-packages/filelock-4.3.2.dist-info/sboms/filelock.cdx.json": noComponentsSBOM,
	})
	r, err := scanLayer(context.Background(), f)
	if err != nil {
		t.Fatalf("unexpected scan error: %v", err)
	}
	if len(r.scan) == 0 {
		t.Fatal("expected the whole-image scan to fail")
	}
	got := map[string]string{}
	for _, ff := range r.files {
		got[ff.path] = ff.err
	}
	if len(got) != 2 {
		t.Fatalf("expected exactly the 2 bad files, got %v", r.files)
	}
	for _, p := range []string{bad1, bad2} {
		msg, ok := got["/"+p]
		if !ok {
			t.Fatalf("missing /%s in %v", p, r.files)
		}
		if !strings.Contains(msg, "missing dependencies of root component") {
			t.Fatalf("unexpected error for /%s: %s", p, msg)
		}
		if strings.Contains(msg, ";") {
			t.Fatalf("identical scanner errors should be listed once, got %q", msg)
		}
	}
}

func TestScanPassingImageHasNoFileList(t *testing.T) {
	f := writeTarFile(t, map[string]string{sbomPath: validNonJavaSBOM})
	r, err := scanLayer(context.Background(), f)
	if err != nil {
		t.Fatalf("unexpected scan error: %v", err)
	}
	if len(r.scan) != 0 || len(r.files) != 0 {
		t.Fatalf("expected no findings, got %+v", r)
	}
}
