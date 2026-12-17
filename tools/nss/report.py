"""Build the offline comparison viewer and figures from replay results."""

import argparse
import base64
import csv
import io
import json
from pathlib import Path

import matplotlib.pyplot as plt
import numpy as np
from PIL import Image
from scipy.ndimage import map_coordinates

HERE = Path(__file__).resolve().parent
SCENES = {
    "v": ("V", 668, 228),
    "cafe": ("Café", 796, 391),
    "ozob": ("Ozob", 621, 279),
    "fixed": ("V · fixed phase", 668, 228),
}
COLORS = ["#a9b7cc", "#53e2c2", "#ffb269", "#bdadff"]
LABELS = ["Bicubic", "Hexagon INT8", "Adreno FP16", "Host FP32"]


def encode(image):
    data = io.BytesIO()
    image.save(data, format="PNG")
    return "data:image/png;base64," + base64.b64encode(data.getvalue()).decode()


def bicubic(source, phase):
    pixels = np.asarray(source) / 255.0
    linear = np.where(
        pixels <= 0.04045, pixels / 12.92, ((pixels + 0.055) / 1.055) ** 2.4
    )
    h, w = linear.shape[:2]
    grid = (np.indices((h * 2, w * 2)) - phase) / 2
    rgb = np.stack(
        [
            map_coordinates(c, grid, order=3, mode="nearest")
            for c in linear.transpose(2, 0, 1)
        ],
        axis=2,
    ).clip(0, 1)
    rgb = np.where(rgb <= 0.0031308, rgb * 12.92, 1.055 * rgb ** (1 / 2.4) - 0.055)
    return Image.fromarray(np.rint(rgb * 255).astype(np.uint8))


def psnr(image, ref):
    mse = np.mean((np.asarray(image, dtype=float) - np.asarray(ref)) ** 2)
    return round(float(10 * np.log10(255**2 / mse)), 2) if mse else None


def chart(out, large=False):
    with Path("high/timings.csv" if large else "v/timings.csv").open() as f:
        rows = list(csv.DictReader(f))
    fig, (ax, trace) = plt.subplots(1, 2, figsize=(12, 3.5), width_ratios=[1, 1.5])
    stats = {}
    for i, key in enumerate(["Htp", "Gpu"]):
        a = (
            np.array(
                [
                    int(r["execute_us"])
                    for r in rows
                    if r["backend"] == key and int(r["run"]) >= 10
                ]
            )
            / 1000
        )
        if len(a) != 200:
            raise ValueError("Incomplete timing trace")
        med, p95 = np.percentile(a, [50, 95])
        stats[LABELS[i + 1]] = f"{med:.2f} ms median · {p95:.2f} ms p95"
        ax.barh(1 - i, med, height=0.19, color=COLORS[i + 1])
        ax.text(0, 1.21 - i, LABELS[i + 1], color=COLORS[i + 1], weight="bold")
        ax.text(0, 0.72 - i, stats[LABELS[i + 1]], fontsize=10)
        trace.plot(np.arange(1, 201), a, color=COLORS[i + 1], lw=1.5)
    ax.set(ylim=(-0.55, 1.65), xlim=(0, ax.get_xlim()[1]))
    ax.axis("off")
    trace.axvline(100.5, color="#8899aa", ls="--", lw=1)
    trace.set(
        xlim=(1, 200),
        xlabel="Execution   /   reset input 1–100   ·   history input 101–200",
        ylabel="Graph execution (ms)",
    )
    trace.grid(axis="y", alpha=0.15)
    fig.suptitle(
        "Odin 3 Portal    /    Arm NSS High    /    "
        + ("960 × 540 input" if large else "640 × 360 input"),
        weight="bold",
    )
    fig.tight_layout(pad=1.6)
    fig.savefig(out / ("latency1080.png" if large else "latency.png"), dpi=145)
    plt.close(fig)
    return stats


def report(out, hexen):
    out.mkdir(exist_ok=True)
    stats = chart(out)
    if Path("high/timings.csv").exists():
        chart(out, large=True)
    scenes = {}
    scores = []
    for key, (title, cx, cy) in SCENES.items():
        ref = Image.open(f"{key}/reference.png")
        base = bicubic(Image.open(f"{key}/input.png"), int(key != "fixed"))
        images = [
            base,
            Image.open(f"{key}-Htp/nss.png"),
            Image.open(f"{key}-Gpu/nss.png"),
            Image.open(f"{key}/nss.png"),
        ]
        if any(i.size != ref.size for i in images):
            raise ValueError("Mismatched replay resolutions")
        values = [psnr(im, ref) for im in images]
        scores.append([title, *values])
        variants = images + [ref]
        if hexen:
            source = "v" if key == "fixed" else key
            variants.append(
                Image.open(hexen / f"{source}-100.webp")
                .convert("RGB")
                .resize(ref.size, Image.Resampling.LANCZOS)
            )
        scenes[title] = {"images": [encode(im) for im in variants], "values": values}
        panels = images[:3] + variants[4:]
        names = LABELS[:3] + ["Reference"] + (["HexEn 100%"] if hexen else [])
        fig, axes = plt.subplots(1, len(panels), figsize=(3.5 * len(panels), 4))
        for ax, im, label, color in zip(axes, panels, names, COLORS + ["#f4c9d6"]):
            ax.imshow(
                im.crop((cx - 135, cy - 135, cx + 135, cy + 135)),
                interpolation="nearest",
            )
            ax.set_title(label, color=color, weight="bold", pad=10)
            ax.axis("off")
        fig.tight_layout(pad=1.1)
        fig.savefig(out / f"{key}.png", dpi=140)
        plt.close(fig)
    with (out / "quality.csv").open("w", newline="") as f:
        writer = csv.writer(f)
        writer.writerow(["scene", *LABELS])
        writer.writerows(scores)
    fig, ax = plt.subplots(figsize=(11, 4))
    for i, row in enumerate(scores):
        for j, value in enumerate(row[1:]):
            pos = i + (j - 1.5) * 0.185
            ax.bar(
                pos,
                value,
                width=0.16,
                color=COLORS[j],
                label=LABELS[j] if not i else None,
            )
            ax.text(pos, value + 0.65, f"{value:.1f}", ha="center", fontsize=9)
    ax.set_xticks(range(len(scores)), [r[0] for r in scores])
    ax.set(ylabel="PSNR (dB)  ·  higher is closer", ylim=(0, 44))
    ax.legend(ncols=4, frameon=False, loc="upper center")
    ax.set_title("Reconstruction after four frames   /   1280 × 720", weight="bold")
    fig.tight_layout()
    fig.savefig(out / "quality.png", dpi=145)
    plt.close(fig)
    html = (HERE / "viewer.html").read_text()
    Path("compare.html").write_text(
        html.replace(
            "/*DATA*/null",
            json.dumps(
                {
                    "scenes": scenes,
                    "labels": LABELS
                    + ["Reference"]
                    + (["HexEn 100%"] if hexen else []),
                    "stats": stats,
                }
            ),
        )
    )


if __name__ == "__main__":
    plt.style.use("dark_background")
    plt.rcParams.update(
        {
            "figure.facecolor": "#101825",
            "axes.facecolor": "#101825",
            "axes.edgecolor": "#405063",
            "text.color": "#edf5ff",
        }
    )
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--hexen", type=Path, help="Folder with original 100% relighting replays"
    )
    report(Path("figures"), parser.parse_args().hexen)
