package androiddns

import "testing"

func TestReadOnly(t *testing.T) {
	for code, want := range map[int]string{-1: "unknown", 0: "matching redirect", 1: "not detected", 2: "unknown"} {
		got := inspect("fd7a:115c:a1e0::53", func(args ...string) int {
			if args[2] != "-C" || args[len(args)-1] != "[fd7a:115c:a1e0::53]:53" {
				t.Fatal(args)
			}
			return code
		})
		if got != want {
			t.Fatal(got)
		}
	}
}

func BenchmarkLegacySelectors(b *testing.B) {
	b.ReportAllocs()
	for i := 0; i < b.N; i++ {
		for _, target := range []string{"100.100.100.100", "fd7a:115c:a1e0::53"} {
			if inspect(target, func(...string) int { return 1 }) != "not detected" {
				b.Fatal(target)
			}
		}
	}
}
