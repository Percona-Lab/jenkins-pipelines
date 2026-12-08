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

func TestScanTarMissingRootDep(t *testing.T) {
	tb := makeTar(t, map[string]string{
		"usr/share/doc/percona-backup-mongodb/percona-backup-mongodb-2.17.0.cdx.json": missingRootDepSBOM,
	})
	findings, err := scanTar(context.Background(), tb)
	if err != nil {
		t.Fatalf("unexpected scan error: %v", err)
	}
	if len(findings) != 1 {
		t.Fatalf("expected 1 finding, got %d", len(findings))
	}
	if findings[0].path != "/usr/share/doc/percona-backup-mongodb/percona-backup-mongodb-2.17.0.cdx.json" {
		t.Fatalf("unexpected path: %s", findings[0].path)
	}
	if !strings.Contains(findings[0].err.Error(), "missing dependencies of root component") {
		t.Fatalf("unexpected error: %v", findings[0].err)
	}
}

func TestScanTarValidNonJavaSBOM(t *testing.T) {
	tb := makeTar(t, map[string]string{
		"usr/share/doc/percona-backup-mongodb/percona-backup-mongodb-2.17.0.cdx.json": validNonJavaSBOM,
	})
	findings, err := scanTar(context.Background(), tb)
	if err != nil {
		t.Fatalf("unexpected scan error: %v", err)
	}
	if len(findings) != 0 {
		t.Fatalf("expected 0 findings, got %v", findings)
	}
}

func TestScanTarNoSBOMs(t *testing.T) {
	tb := makeTar(t, map[string]string{
		"etc/os-release": "NAME=UBI\n",
	})
	findings, err := scanTar(context.Background(), tb)
	if err != nil {
		t.Fatalf("unexpected scan error: %v", err)
	}
	if len(findings) != 0 {
		t.Fatalf("expected 0 findings, got %v", findings)
	}
}

func TestScanTarEmptyStream(t *testing.T) {
	_, err := scanTar(context.Background(), bytes.NewReader(nil))
	if err == nil {
		t.Fatal("expected error for empty tar stream")
	}
}

func TestScanFilesUnrecognizedFilename(t *testing.T) {
	p := filepath.Join(t.TempDir(), "sbom.json")
	if err := os.WriteFile(p, []byte(missingRootDepSBOM), 0o644); err != nil {
		t.Fatal(err)
	}
	findings := scanFiles(context.Background(), []string{p})
	if len(findings) != 1 {
		t.Fatalf("expected 1 finding, got %d", len(findings))
	}
	if !strings.Contains(findings[0].err.Error(), "is not a CycloneDX filename") {
		t.Fatalf("unexpected error: %v", findings[0].err)
	}
}
