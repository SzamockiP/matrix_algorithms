import csv
import math
import sys
from collections import defaultdict

import matplotlib.pyplot as plt
from matplotlib.ticker import FixedLocator, FuncFormatter, NullFormatter

# Rozmiar a jakość dla zestawów podziałów (CSV z compression.Main 3).
# Każdy zestaw to krzywa przez wszystkie progi delta: im bardziej w lewo i w górę, tym lepiej.
# Panele: przestrzeń barw x r. Użycie:
#   python utils/plot_compare.py test_data/compression/greedy.csv "2x2;4x4;1x2+2x1;2x2+3x3"
path = sys.argv[1] if len(sys.argv) > 1 else "test_data/compression/compare.csv"
sets = sys.argv[2].split(";") if len(sys.argv) > 2 else ["2x2", "4x4", "1x2+2x1", "2x2+3x3"]
if len(sets) > 4:
    sys.exit("najwyżej 4 zestawy na wykresie (więcej linii przestaje być czytelne)")

# kolory kategoryczne w stałej kolejności (sprawdzone pod kątem daltonizmu)
COLORS = ["#2a78d6", "#eb6834", "#1baf7a", "#eda100"]
MARKERS = ["o", "s", "^", "D"]

points = defaultdict(list)
for r in csv.DictReader(open(path, encoding="utf-8")):
    if r["channel"] != "all" or not math.isfinite(float(r["psnr"])):
        continue
    points[(r["color"], int(r["r"]), r["splits"])].append((100 * float(r["ratio"]), float(r["psnr"])))

panels = sorted({(c, r) for c, r, _ in points})
fig, axes = plt.subplots(1, len(panels), figsize=(4.2 * len(panels), 4), sharey=True, squeeze=False)
for ax, (color, r) in zip(axes[0], panels):
    for i, s in enumerate(sets):
        pts = sorted(points.get((color, r, s), []))
        if not pts:
            continue
        ax.plot([p[0] for p in pts], [p[1] for p in pts], color=COLORS[i], marker=MARKERS[i],
                markersize=5, linewidth=2, label=s)
    ax.set_xscale("log")
    # stałe podziałki zamiast domyślnych pośrednich, które nachodzą na siebie
    ax.xaxis.set_major_locator(FixedLocator([1, 2, 5, 10, 20, 50, 100]))
    ax.xaxis.set_major_formatter(FuncFormatter(lambda x, _: f"{x:g}"))
    ax.xaxis.set_minor_formatter(NullFormatter())
    ax.set_title(f"{color}, r = {r}", fontsize=11)
    ax.set_xlabel("rozmiar [% liczb oryginału]")
    ax.grid(True, which="both", color="#e4e3df", linewidth=0.6)
    for side in ("top", "right"):
        ax.spines[side].set_visible(False)
axes[0][0].set_ylabel("PSNR [dB]")
axes[0][0].legend(frameon=False, fontsize=9)
fig.tight_layout()
out = path.replace(".csv", "_rd.png")
fig.savefig(out, dpi=150)
print(out)
