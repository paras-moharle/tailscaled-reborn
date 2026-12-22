package bridge

import (
	"bytes"
	"strings"
	"testing"
)

func TestIncoming(t *testing.T) {
	for _, tc := range []struct {
		raw, want string
		ok        bool
	}{
		{`{"State":1}
{"IncomingFiles":[{"Name":"private","DeclaredSize":9,"Received":4},{"DeclaredSize":6,"Received":1}]}
{"IncomingFiles":[]}`, "2 5 15\n", true},
		{`{"IncomingFiles":[{"DeclaredSize":-1,"Received":2}]}
{"FilesWaiting":{}}`, "1 2 -1\n", true},
		{`{"IncomingFiles":[{"Done":true}]}`, "", true},
		{`{"IncomingFiles":[{"Received":-1}]}`, "", false},
		{`{"State":2}`, "", false},
	} {
		var out bytes.Buffer
		e := scanIncoming(strings.NewReader(tc.raw), &out)
		if (e == nil) != tc.ok || out.String() != tc.want {
			t.Fatal(tc, e, out.String())
		}
	}
}
