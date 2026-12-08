package main

import (
	"archive/tar"
	"bytes"
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"strings"

	"github.com/quay/claircore/java/bom"
)

type finding struct {
	path string
	err  error
}

func checkBOM(ctx context.Context, name string, r io.Reader) error {
	format, err := bom.FormatFromName(name)
	if err != nil {
		return err
	}

	data, err := bom.ReadMax(r)
	if err != nil {
		return err
	}

	seq, err := bom.LoadCDX(ctx, bytes.NewReader(data), format)
	if errors.Is(err, bom.ErrNoProduct) {
		return nil
	}
	if err != nil {
		return err
	}
	for _, err := range seq {
		if err != nil {
			return err
		}
	}
	return nil
}

func scanTar(ctx context.Context, r io.Reader) ([]finding, error) {
	tr := tar.NewReader(r)
	var findings []finding
	entries := 0

	for {
		hdr, err := tr.Next()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return findings, fmt.Errorf("reading tar stream: %w", err)
		}
		entries++

		if hdr.Typeflag != tar.TypeReg && hdr.Typeflag != tar.TypeRegA {
			continue
		}
		if _, err := bom.FormatFromName(hdr.Name); err != nil {
			continue
		}

		p := "/" + strings.TrimPrefix(hdr.Name, "./")
		if err := checkBOM(ctx, hdr.Name, tr); err != nil {
			findings = append(findings, finding{path: p, err: err})
		}
	}

	if entries == 0 {
		return findings, errors.New("empty tar stream")
	}
	return findings, nil
}

func scanFiles(ctx context.Context, paths []string) []finding {
	var findings []finding
	for _, p := range paths {
		f, err := os.Open(p)
		if err != nil {
			findings = append(findings, finding{path: p, err: err})
			continue
		}
		err = checkBOM(ctx, p, f)
		f.Close()
		if err != nil {
			findings = append(findings, finding{path: p, err: err})
		}
	}
	return findings
}

func main() {
	tarMode := flag.Bool("tar", false, "read a tar stream (e.g. from docker export) on stdin")
	imageName := flag.String("image", "", "image reference to include in output")
	outFile := flag.String("out", "", "write failure report to this file (only created if failures occur)")
	flag.Parse()

	ctx := context.Background()
	var findings []finding
	var scanErr error

	if *tarMode {
		findings, scanErr = scanTar(ctx, os.Stdin)
	} else {
		if flag.NArg() == 0 {
			fmt.Fprintln(os.Stderr, "usage: check-claircore-bom [-tar] [-image name] [-out file] [files...]")
			os.Exit(2)
		}
		findings = scanFiles(ctx, flag.Args())
	}

	if scanErr == nil && len(findings) == 0 {
		return
	}

	var buf bytes.Buffer
	if *imageName != "" {
		fmt.Fprintln(&buf, *imageName)
	}
	if scanErr != nil {
		fmt.Fprintf(&buf, "  scan error: %v\n", scanErr)
	}
	for _, f := range findings {
		fmt.Fprintf(&buf, "  %s: %v\n", f.path, f.err)
	}

	fmt.Fprint(os.Stderr, buf.String())
	if *outFile != "" {
		if err := os.WriteFile(*outFile, buf.Bytes(), 0o644); err != nil {
			fmt.Fprintf(os.Stderr, "writing %s: %v\n", *outFile, err)
		}
	}
	os.Exit(1)
}
