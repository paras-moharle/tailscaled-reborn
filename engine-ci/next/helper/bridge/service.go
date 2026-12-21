package bridge

import (
	"strings"
)

// A daemon answering LocalAPI may still require login or lack connectivity.
func serviceHealth(path string) bool {
	var s struct{ BackendState string }
	return readLocal(path, "status?peers=false", &s) == nil && strings.TrimSpace(s.BackendState) != ""
}
