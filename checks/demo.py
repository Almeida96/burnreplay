"""Build both public pages from the packaged synthetic example."""

import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

package = Path(sys.argv[1]).resolve()
site = Path(sys.argv[2])
site.mkdir(parents=True, exist_ok=True)
(site / ".nojekyll").touch()
for policy, page, alternate, link in (
    ("policy", "index.html", "revised.html", "View revised policy"),
    ("revised", "revised.html", "index.html", "View first proposal"),
):
    with TemporaryDirectory() as root:
        dest = Path(root) / "replay"
        subprocess.run([
            "java", "-jar", package / "lib/burnreplay-0.1.0.jar", "replay",
            "--csv", package / "examples/minutes.csv", "--config", package / f"examples/{policy}.json",
            "--out", dest,
        ], check=True)
        html = (dest / "report.html").read_text(encoding="utf-8")
        nav = f"""<nav class="flex" aria-label="Demo links">
        <b>Synthetic example</b>
        <a style="color:var(--green)" href="{alternate}">{link}</a>
        <a style="color:var(--green)" href="https://github.com/Almeida96/burnreplay">GitHub</a>
        </nav>"""
        html = html.replace('<button id="print">', nav+'<button id="print">')
        (site / page).write_text(html, encoding="utf-8", newline="\n")
