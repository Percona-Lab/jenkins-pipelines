// check-claircore-bom runs claircore's Java scanners on an image filesystem
// and fails if either of them returns an error.
//
// A scanner error fails the layer scan in Clair, which blocks Red Hat
// certification. The scanners decide which files they read and which errors
// they skip, so updating the claircore version in go.mod is enough to follow
// upstream behaviour changes.
package main

import (
	"archive/tar"
	"context"
	"crypto/sha256"
	"errors"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"

	"github.com/quay/claircore"
	"github.com/quay/claircore/java"
	"github.com/quay/claircore/java/jar"
)

type scanner struct {
	name string
	scan func(context.Context, *claircore.Layer) error
}

var scanners = []scanner{
	{"java package scanner", func(ctx context.Context, l *claircore.Layer) error {
		_, err := (&java.Scanner{}).Scan(ctx, l)
		return err
	}},
	{"java repository detector", func(ctx context.Context, l *claircore.Layer) error {
		_, err := (&java.Detector{}).Scan(ctx, l)
		return err
	}},
}

type finding struct {
	scanner string
	err     error
}

// fileFinding is a file that fails the scanners when it is scanned on its own.
type fileFinding struct {
	path string
	err  string
}

type report struct {
	// scan holds the errors of the scan of the whole image. It alone decides
	// whether the image passes.
	scan []finding
	// files lists every file that fails on its own. It is filled only when
	// the whole-image scan fails, and only adds detail: the scanners stop at
	// the first error, so the whole-image scan names one problem at most.
	files []fileFinding
}

// openLayer opens the uncompressed tar in f as a claircore layer.
func openLayer(ctx context.Context, f *os.File) (*claircore.Layer, error) {
	if _, err := f.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	h := sha256.New()
	size, err := io.Copy(h, f)
	if err != nil {
		return nil, fmt.Errorf("reading tar: %w", err)
	}
	if size == 0 {
		return nil, errors.New("empty tar stream")
	}

	l := &claircore.Layer{}
	if err := l.Init(ctx, &claircore.LayerDescription{
		Digest:    fmt.Sprintf("sha256:%x", h.Sum(nil)),
		MediaType: "application/vnd.oci.image.layer.v1.tar",
	}, f); err != nil {
		return nil, fmt.Errorf("opening layer: %w", err)
	}
	return l, nil
}

func runScanners(ctx context.Context, l *claircore.Layer) []finding {
	var findings []finding
	for _, s := range scanners {
		if err := s.scan(ctx, l); err != nil {
			findings = append(findings, finding{scanner: s.name, err: err})
		}
	}
	return findings
}

// scanLayer scans the uncompressed tar in f with every scanner and, if that
// fails, looks for every file that fails on its own.
// A non-nil error means the layer could not be opened at all.
func scanLayer(ctx context.Context, f *os.File) (report, error) {
	l, err := openLayer(ctx, f)
	if err != nil {
		return report{}, err
	}
	defer l.Close()

	r := report{scan: runScanners(ctx, l)}
	if len(r.scan) == 0 {
		return r, nil
	}
	files, err := findFailingFiles(ctx, l)
	if err != nil {
		// The whole-image result stands; only the detail is missing.
		files = append(files, fileFinding{path: "(listing failing files)", err: err.Error()})
	}
	r.files = files
	return r, nil
}

// isCandidate reports whether the Java scanners read the file at p. It mirrors
// walkInteresting in claircore's java/common.go. If it ever misses a file
// type, the whole-image error is still reported, only without its path.
func isCandidate(p string, d fs.DirEntry) bool {
	n := path.Base(p)
	if strings.HasPrefix(n, ".wh.") {
		return false
	}
	for _, suffix := range []string{".cdx.json", ".cdx.json.gz", ".cdx.xml", ".cdx.xml.gz"} {
		if strings.HasSuffix(n, suffix) {
			return true
		}
	}
	if !jar.ValidExt(n) {
		return false
	}
	fi, err := d.Info()
	return err == nil && fi.Size() >= jar.MinSize
}

// findFailingFiles scans every candidate file of l alone, in a layer of its
// own, with the same scanners.
func findFailingFiles(ctx context.Context, l *claircore.Layer) ([]fileFinding, error) {
	sys, err := l.FS()
	if err != nil {
		return nil, err
	}
	var candidates []string
	err = fs.WalkDir(sys, ".", func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.Type().IsRegular() && isCandidate(p, d) {
			candidates = append(candidates, p)
		}
		return nil
	})
	if err != nil {
		return nil, fmt.Errorf("walking layer: %w", err)
	}

	dir, err := os.MkdirTemp("", "check-claircore-bom-files-*")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(dir)

	var out []fileFinding
	for i, p := range candidates {
		tarPath := filepath.Join(dir, fmt.Sprintf("%d.tar", i))
		if err := writeSingleFileTar(sys, p, tarPath); err != nil {
			out = append(out, fileFinding{path: "/" + p, err: "copying file: " + err.Error()})
			continue
		}
		msg, err := scanTarFile(ctx, tarPath)
		os.Remove(tarPath)
		if err != nil {
			out = append(out, fileFinding{path: "/" + p, err: "scanning file: " + err.Error()})
			continue
		}
		if msg != "" {
			out = append(out, fileFinding{path: "/" + p, err: msg})
		}
	}
	return out, nil
}

// writeSingleFileTar writes the file at p of sys into a new tar at dst,
// under the same path.
func writeSingleFileTar(sys fs.FS, p, dst string) error {
	src, err := sys.Open(p)
	if err != nil {
		return err
	}
	defer src.Close()
	fi, err := src.Stat()
	if err != nil {
		return err
	}

	out, err := os.Create(dst)
	if err != nil {
		return err
	}
	tw := tar.NewWriter(out)
	err = tw.WriteHeader(&tar.Header{
		Name:     p,
		Mode:     0o644,
		Size:     fi.Size(),
		Typeflag: tar.TypeReg,
	})
	if err == nil {
		_, err = io.Copy(tw, src)
	}
	if err == nil {
		err = tw.Close()
	}
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	return err
}

// scanTarFile runs the scanners on the tar at p. It returns the distinct
// scanner errors joined into one message, or "" if the file passes.
func scanTarFile(ctx context.Context, p string) (string, error) {
	f, err := os.Open(p)
	if err != nil {
		return "", err
	}
	defer f.Close()
	l, err := openLayer(ctx, f)
	if err != nil {
		return "", err
	}
	defer l.Close()

	var msgs []string
	for _, fd := range runScanners(ctx, l) {
		if m := fd.err.Error(); !slices.Contains(msgs, m) {
			msgs = append(msgs, m)
		}
	}
	return strings.Join(msgs, "; "), nil
}

// openInput returns the tar to scan. claircore needs random access, so stdin
// is copied to a temporary file first.
func openInput(tarMode bool, args []string) (*os.File, func(), error) {
	if !tarMode {
		if len(args) != 1 {
			return nil, nil, errors.New("expected exactly one tar file")
		}
		f, err := os.Open(args[0])
		if err != nil {
			return nil, nil, err
		}
		return f, func() { f.Close() }, nil
	}

	f, err := os.CreateTemp("", "check-claircore-bom-*.tar")
	if err != nil {
		return nil, nil, err
	}
	cleanup := func() {
		f.Close()
		os.Remove(f.Name())
	}
	if _, err := io.Copy(f, os.Stdin); err != nil {
		cleanup()
		return nil, nil, fmt.Errorf("reading stdin: %w", err)
	}
	return f, cleanup, nil
}

func main() {
	tarMode := flag.Bool("tar", false, "read the tar stream (e.g. from docker export) from stdin")
	imageName := flag.String("image", "", "image reference to include in output")
	outFile := flag.String("out", "", "write failure report to this file (only created if failures occur)")
	flag.Parse()

	if !*tarMode && flag.NArg() != 1 {
		fmt.Fprintln(os.Stderr, "usage: check-claircore-bom [-image name] [-out file] (-tar < image.tar | image.tar)")
		os.Exit(2)
	}

	ctx := context.Background()
	var r report
	f, cleanup, scanErr := openInput(*tarMode, flag.Args())
	if scanErr == nil {
		r, scanErr = scanLayer(ctx, f)
		cleanup()
	}

	if scanErr == nil && len(r.scan) == 0 {
		return
	}

	var buf []byte
	if *imageName != "" {
		buf = fmt.Appendf(buf, "%s\n", *imageName)
	}
	if scanErr != nil {
		buf = fmt.Appendf(buf, "  scan error: %v\n", scanErr)
	}
	for _, fd := range r.scan {
		buf = fmt.Appendf(buf, "  %s: %v\n", fd.scanner, fd.err)
	}
	if len(r.scan) > 0 {
		if len(r.files) == 0 {
			buf = fmt.Appendf(buf, "  failing files: none found when scanning files one by one\n")
		} else {
			buf = fmt.Appendf(buf, "  failing files (%d):\n", len(r.files))
			for _, ff := range r.files {
				buf = fmt.Appendf(buf, "    %s: %s\n", ff.path, ff.err)
			}
		}
	}

	os.Stderr.Write(buf)
	if *outFile != "" {
		if err := os.WriteFile(*outFile, buf, 0o644); err != nil {
			fmt.Fprintf(os.Stderr, "writing %s: %v\n", *outFile, err)
		}
	}
	os.Exit(1)
}
