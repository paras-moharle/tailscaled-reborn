package bridge

import (
	"bytes"
	"os"
	"strings"
	"testing"
)

func TestFolder(t *testing.T) {
	for _, v := range []string{defaultFolder, "/storage/ABCD-1234/Other 名"} {
		if !folderOK(v) {
			t.Fatal(v)
		}
	}
	for _, v := range []string{"/storage/emulated/10/Other", "/storage/emulated/0/Android/data", downloads, "/storage/emulated/0/../private", defaultFolder + "\nother"} {
		if folderOK(v) {
			t.Fatal(v)
		}
	}
	dir := t.TempDir()
	var out bytes.Buffer
	if folder(dir, "set", strings.NewReader(defaultFolder), &out) != nil || !strings.Contains(out.String(), defaultFolder) {
		t.Fatal(out.String())
	}
	if folder(dir, "set", strings.NewReader(""), &out) == nil {
		t.Fatal("empty path accepted")
	}
	raw, _ := os.ReadFile(dir + "/taildrop.dir")
	if string(raw) != defaultFolder+"\n" {
		t.Fatal("lost prior folder")
	}
}

func TestFolderCompare(t *testing.T) {
	dir := t.TempDir()
	var out bytes.Buffer
	req := `{"Expected":"` + defaultFolder + `","Folder":"` + defaultFolder + `"}`
	if folder(dir, "compare", strings.NewReader(req), &out) != nil {
		t.Fatal("matching folder rejected")
	}
	newer := "/storage/emulated/0/Other"
	if err := os.WriteFile(dir+"/taildrop.dir", []byte(newer), 0600); err != nil {
		t.Fatal(err)
	}
	if folder(dir, "compare", strings.NewReader(req), &out) == nil {
		t.Fatal("stale folder accepted")
	}
	if b, _ := os.ReadFile(dir + "/taildrop.dir"); string(b) != newer {
		t.Fatal("concurrent edit overwritten")
	}
}
