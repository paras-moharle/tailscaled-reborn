package bridge

import (
	"fmt"
	"io"
	"os"
	"os/exec"
	"sort"
	"strconv"
	"strings"
	"testing"
	"time"
)

// Synthetic host process + pipe cost only. No root, daemon or network.
func TestDriveHostProbe(t *testing.T) {
	if n, _ := strconv.Atoi(os.Getenv("REBORN_PROBE_BYTES")); n > 0 {
		b := make([]byte, 65536)
		for n > 0 {
			size := min(n, len(b))
			if _, err := os.Stdout.Write(b[:size]); err != nil {
				panic(err)
			}
			n -= size
		}
		return
	}
	if os.Getenv("REBORN_DRIVE_PROBE") != "1" {
		t.Skip("explicit performance run")
	}
	for _, w := range []struct {
		name         string
		bytes, calls int
	}{{"range8MiB", 524288, 16}, {"single8MiB", 8388608, 1}, {"seek4KiB", 4096, 1}} {
		var samples []time.Duration
		for i := 0; i < 21; i++ {
			start := time.Now()
			for j := 0; j < w.calls; j++ {
				c := exec.Command(os.Args[0], "-test.run=^TestDriveHostProbe$")
				c.Stdout = io.Discard
				c.Env = append(os.Environ(), fmt.Sprintf("REBORN_PROBE_BYTES=%d", w.bytes))
				if e := c.Run(); e != nil {
					t.Fatal(e)
				}
			}
			samples = append(samples, time.Since(start))
		}
		sort.Slice(samples, func(i, j int) bool { return samples[i] < samples[j] })
		t.Log(w.name, samples[10], samples[19])
	}
}

func BenchmarkDriveListing(b *testing.B) {
	var xml strings.Builder
	xml.WriteString(`<multistatus xmlns="DAV:">`)
	for i := 0; i <= 1000; i++ {
		p := "/root"
		if i > 0 {
			p += fmt.Sprint("/", i)
		}
		fmt.Fprintf(&xml, "<response><href>%s</href><propstat><prop><getcontentlength>4096</getcontentlength></prop><status>HTTP/1.1 200 OK</status></propstat></response>", p)
	}
	xml.WriteString("</multistatus>")
	raw := []byte(xml.String())
	b.ReportAllocs()
	for b.Loop() {
		if _, e := driveListing(raw, "/root", false); e != nil {
			b.Fatal(e)
		}
	}
}

func TestDriveMetadataProbe(t *testing.T) {
	if os.Getenv("REBORN_DRIVE_PROBE") != "1" {
		t.Skip("explicit performance run")
	}
	var xml strings.Builder
	xml.WriteString(`<multistatus xmlns="DAV:">`)
	for i := 0; i <= 1000; i++ {
		name := "/tree"
		if i > 0 {
			name += fmt.Sprintf("/item-%d", i)
		}
		fmt.Fprintf(&xml, "<response><href>%s</href><propstat><prop><getcontentlength>1024</getcontentlength></prop><status>HTTP/1.1 200 OK</status></propstat></response>", name)
	}
	xml.WriteString("</multistatus>")
	raw := []byte(xml.String())
	var samples []time.Duration
	for i := 0; i < 41; i++ {
		start := time.Now()
		if rows, e := driveListing(raw, "/tree", false); e != nil || len(rows) != 1000 {
			t.Fatal(e)
		}
		samples = append(samples, time.Since(start))
	}
	sort.Slice(samples, func(i, j int) bool { return samples[i] < samples[j] })
	t.Log("1000 rows", samples[20], samples[38])
}
