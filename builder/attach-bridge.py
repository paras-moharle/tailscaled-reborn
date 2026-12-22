"""Attach Reborn subcommands only to the disposable upstream build tree."""
from pathlib import Path
import shutil
import sys

root = Path(sys.argv[1]).resolve()
source = Path(__file__).resolve().parents[1] / "next/helper/bridge"
entry = root / "cmd/tailscaled/tailscaled.go"
target = root / "cmd/tailscaled/rebornbridge"
text = entry.read_text()
anchor = "func main() {\n"
imports = '\t"tailscale.com/cmd/tailscaled/childproc"'
cli = "\t\tbeCLI()\n"
if text.count(cli) != 1 or text.count(anchor) != 1 or text.count(imports) != 1 or target.exists():
    raise SystemExit("Unexpected upstream entry point. Review integration before building.")
target.mkdir()
for item in source.glob("*.go"):
    if not item.name.endswith("_test.go"):
        shutil.copyfile(item, target / item.name)
entry.write_text(text.replace(cli, "\t\tbridge.RunCLI(beCLI)\n").replace(imports, imports+'\n\tbridge "tailscale.com/cmd/tailscaled/rebornbridge"\n\t"tailbridge/status/update"')
                 .replace(anchor, anchor + """\tif len(os.Args) > 1 && os.Args[1] == "--reborn-update" { os.Exit(update.Main(os.Args[2:])) }\n\tif handled, code := bridge.Dispatch(os.Args[1:]); handled {
\t\tos.Exit(code)
\t}
"""))

# Insert only in the pinned local-IP receive and TCP dispatch paths.
def attach_adb(root):
    path = root / "wgengine/netstack/netstack.go"
    code = path.read_text()
    for anchor, insert in [
        ('\t"tailscale.com/net/tsaddr"', '\tbridge "tailscale.com/cmd/tailscaled/rebornbridge"\n'),
        ('\t\tif ns.lb.ShouldInterceptTCPPort(dport) {', '\t\tif bridge.ADBIntercept(dport) { return true }\n'),
        ('\tif ns.GetTCPHandlerForFlow != nil {', '''\tif ns.isLocalIP(dstAddrPort.Addr()) && bridge.ADBIntercept(dstAddrPort.Port()) {
        if c := getConnOrReset(); c != nil {
            go bridge.ADBRelay(c, clientRemoteAddrPort.Addr(), dstAddrPort.Addr())
        }
        return
    }
''')]:
        if code.count(anchor) != 1:
            raise SystemExit("Review pinned netstack ADB integration")
        code = code.replace(anchor, insert + anchor)
    path.write_text(code)

attach_adb(root)
