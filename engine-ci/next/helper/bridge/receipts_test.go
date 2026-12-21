package bridge

import (
	"fmt"
	"io"
	"os"
	"strings"
	"testing"
)

func TestHistoryRetention(t *testing.T) {
	root := t.TempDir()
	path := root + "/api"
	for i := 0; i < 32; i++ {
		row := arrival{ID: fmt.Sprintf("%032x", i)}
		for j := 0; j < 2; j++ {
			if e := addArrival(root, row); e != nil {
				t.Fatal(e)
			}
		}
	}
	rows, e := readArrivals(root)
	if e != nil || len(rows) != 30 || rows[29].ID != fmt.Sprintf("%032x", 2) {
		t.Fatal(rows, e)
	}
	if e = os.WriteFile(root+"/user", []byte("keep"), 0600); e != nil {
		t.Fatal(e)
	}
	remove := func() error {
		return receiptHistory(path, true, strings.NewReader(fmt.Sprintf("[%q]", rows[0].ID)), io.Discard)
	}
	release, e := acquire(path, "receive-sweep", false)
	if e != nil {
		t.Fatal(e)
	}
	if remove() == nil {
		t.Fatal("ignored sweep")
	}
	release()
	if e = remove(); e != nil {
		t.Fatal(e)
	}
	after, e := readArrivals(root)
	if e != nil || len(after) != 29 || after[0] != rows[1] {
		t.Fatal(after, e)
	}
	verify(t, root, "user", "keep")
}

func TestInterruptedHistoryPromotion(t *testing.T) {
	root := t.TempDir()
	path := root + "/receipts-v1.json"
	row := arrival{ID: fmt.Sprintf("%032x", 42)}
	if e := writeArrivals(root, []arrival{row}); e != nil {
		t.Fatal(e)
	}
	if e := os.Rename(path, root+"/.receipts-v1.ready"); e != nil {
		t.Fatal(e)
	}
	if e := os.WriteFile(path, []byte("[]"), 0600); e != nil {
		t.Fatal(e)
	}
	if e := addArrival(root, row); e != nil {
		t.Fatal(e)
	}
	rows, e := readArrivals(root)
	if e != nil || len(rows) != 1 || rows[0] != row {
		t.Fatal(rows, e)
	}
	if e := os.WriteFile(root+"/.receipt-history-torn", []byte("["), 0600); e != nil {
		t.Fatal(e)
	}
	if e := addArrival(root, arrival{ID: fmt.Sprintf("%032x", 43)}); e != nil {
		t.Fatal(e)
	}
	rows, e = readArrivals(root)
	if e != nil || len(rows) != 2 || rows[1] != row {
		t.Fatal(rows, e)
	}
}
func TestPublicationDespiteHistoryFailure(t *testing.T) {
	src, dst, root := t.TempDir(), t.TempDir(), t.TempDir()
	file(t, src, "a", "verified")
	if e := os.WriteFile(root+"/receipts-v1.json", []byte("["), 0600); e != nil {
		t.Fatal(e)
	}
	g := receipt(root+"/api", "direct", "a")
	g.folder = dst
	name, e := publishFile(src, dst, "a", io.Copy, g)
	if name != "a" || e != nil {
		t.Fatal(name, e)
	}
	verify(t, dst, "a", "verified")
	if _, e = publishFile(src, dst, "a", io.Copy, g); e == nil {
		t.Fatal("redelivery")
	}
	entries, _ := os.ReadDir(dst)
	if len(entries) != 1 {
		t.Fatal(entries)
	}
}
