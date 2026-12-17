"""Convert the selected PE as data. Never load or execute the DLL."""
import json
from pathlib import Path
import sys
import numpy as np
from scripts import convert_dlss5_weights as c

root = Path.cwd()
chip = sys.argv[1]
c.discover_qnn_sdk = lambda _: None
c.RES_SPECS["320"] = (128, 64, 128, 64)
sys.argv = ["export", "--skip-dep-check", "--weights", str(root / "nvngx_dlssnr.dll"),
            "--preset", "preset-a", "--resolutions", "320", "--export-only",
            "--output", str(root / "model")]
c.main()
model = root / "model"
session = json.loads((model / "session.json").read_text())
session["graph_options"]["opt_level"] = 3
session["graph_options"]["vtcm_mb"] = 4 if chip == "v73" else 8
session["graphs"][0]["graph_options"]["opt_level"] = 3
(model / "session.json").write_text(json.dumps(session))
tensors = (model / "graphs/g_320/tensors.txt").read_text().splitlines()
ends = [s for s in tensors if s and s.split()[1] in ("1", "2")]
if len(ends) != 2:
    raise ValueError("Expected two endpoints")
(model / "tensors.txt").write_text("\n".join(ends) + "\n")

