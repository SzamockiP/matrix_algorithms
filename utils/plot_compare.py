import csv
import math
import sys
from collections import defaultdict

import matplotlib.pyplot as plt
from matplotlib.ticker import FixedLocator, FuncFormatter, NullFormatter

# Rozmiar a jakość dla CSV z compression.Main 3; im bardziej w lewo i w górę, tym lepiej.
# Wynik 1 (<csv>_methods.png): wiersz = metoda, kolumna = przestrzeń barw x r,
#   krzywa = parametry metody (kolor = zestaw podziałów, przerywana z kwadratami = mem=1).
# Wynik 2 (<csv>_best.png): najlepsze parametry każdej metody na wspólnym wykresie.
# Zestawy podziałów brane z pliku; opcjonalny filtr:
#   python utils/plot_compare.py test_data/compression/compare.csv "2x2;4x4;1x2+2x1"
path = sys.argv[1] if len(sys.argv) > 1 else "test_data/compression/compare.csv"
only = set(sys.argv[2].split(";")) if len(sys.argv) > 2 else None

METHOD_COLORS = ["#2a78d6", "#eb6834", "#1baf7a", "#eda100"]  # sprawdzone pod kątem daltonizmu
METHOD_MARKERS = ["o", "s", "^", "D"]


def method_of(r):
    if r["svd"] == "JACOBI":
        return "Jacobi SVD"
    if "+" not in r["splits"]:
        return "stały podział"  # jeden podział: EXACT = GREEDY
    return f"adaptacyjny {r['search']}"


def param_of(r):
    return r["splits"] + (" mem" if r["mem"] == "1" else "")


rows = [r for r in csv.DictReader(open(path, encoding="utf-8"))
        if r["channel"] == "all" and (not only or r["splits"] in only)]
points = defaultdict(list)    # (metoda, parametry, color, r) -> [(rozmiar %, psnr)]
sizes = defaultdict(list)     # (metoda, parametry) -> ratio wszystkich punktów, także bezstratnych
psnrs = defaultdict(list)
skipped = 0
for r in rows:
    m, p = method_of(r), param_of(r)
    sizes[(m, p)].append(float(r["ratio"]))
    if not math.isfinite(float(r["psnr"])):  # bezstratne (rmse = 0) nie mieszczą się na osi PSNR
        skipped += 1
        continue
    psnrs[(m, p)].append(float(r["psnr"]))
    points[(m, p, r["color"], int(r["r"]))].append((100 * float(r["ratio"]), float(r["psnr"])))
if skipped:
    print(f"pominięto {skipped} punktów z PSNR = inf", file=sys.stderr)

ORDER = ["stały podział", "adaptacyjny EXACT", "adaptacyjny GREEDY", "Jacobi SVD"]
methods = sorted({m for m, _ in sizes}, key=lambda m: ORDER.index(m) if m in ORDER else len(ORDER))
params = {m: sorted({p for mm, p in sizes if mm == m}) for m in methods}
panels = sorted({(c, r) for _, _, c, r in points})
splits_all = sorted({p.split()[0] for _, p in sizes})
cmap = plt.get_cmap("tab10" if len(splits_all) <= 10 else "tab20")

# Najlepsze parametry metody: δ jest wspólne dla wszystkich konfiguracji, a PSNR prawie od niego
# zależy, więc wygrywa najmniejsza średnia geometryczna rozmiaru po wszystkich punktach,
# remis rozstrzyga wyższa średnia PSNR.
# shortcut: jedno kryterium globalne dla wszystkich paneli; gdyby najlepsze parametry różniły się
# między RGB/HSV albo r, trzeba wybierać osobno w każdym panelu.
def score(key):
    gm = math.exp(sum(math.log(x) for x in sizes[key]) / len(sizes[key]))
    return gm, -(sum(psnrs[key]) / len(psnrs[key]) if psnrs[key] else 0)


best = {m: min(((m, p) for p in params[m]), key=score)[1] for m in methods}
print("ranking parametrów (średnia geometryczna ratio, mniej = lepiej):")
for m in methods:
    print(f"  {m}:")
    for p in sorted(params[m], key=lambda p: score((m, p))):
        print(f"    {'*' if p == best[m] else ' '} {p:22} {score((m, p))[0]:.4f}")


def style_axis(ax, title):
    ax.set_xscale("log")
    # stałe podziałki zamiast domyślnych pośrednich, które nachodzą na siebie
    ax.xaxis.set_major_locator(FixedLocator([0.5, 1, 2, 5, 10, 20, 50, 100]))
    ax.xaxis.set_major_formatter(FuncFormatter(lambda x, _: f"{x:g}"))
    ax.xaxis.set_minor_formatter(NullFormatter())
    ax.set_title(title, fontsize=10)
    ax.grid(True, which="both", color="#e4e3df", linewidth=0.6)
    for side in ("top", "right"):
        ax.spines[side].set_visible(False)


def draw(ax, key, color, marker, label):
    pts = sorted(points.get(key, []))
    if pts:
        ax.plot([p[0] for p in pts], [p[1] for p in pts], color=color, marker=marker,
                linestyle="--" if label.endswith("mem") else "-", markersize=5, linewidth=1.6, label=label)


# 1. siatka: metoda x panel
fig, axes = plt.subplots(len(methods), len(panels), figsize=(4.2 * len(panels), 3.4 * len(methods)),
                         sharex=True, sharey=True, squeeze=False)
for row, m in enumerate(methods):
    for ax, (c, r) in zip(axes[row], panels):
        for p in params[m]:
            draw(ax, (m, p, c, r), cmap(splits_all.index(p.split()[0])), "s" if p.endswith("mem") else "o", p)
        style_axis(ax, f"{m} · {c}, r = {r}")
    axes[row][0].set_ylabel("PSNR [dB]")
    axes[row][-1].legend(frameon=False, fontsize=8, loc="center left", bbox_to_anchor=(1.02, 0.5))
for ax in axes[-1]:
    ax.set_xlabel("rozmiar [% liczb oryginału]")
fig.tight_layout()
out = path.replace(".csv", "_methods.png")
fig.savefig(out, dpi=150, bbox_inches="tight")
print(out)

# 2. najlepsze parametry każdej metody razem
fig, axes = plt.subplots(1, len(panels), figsize=(4.2 * len(panels), 4), sharey=True, squeeze=False)
for ax, (c, r) in zip(axes[0], panels):
    for i, m in enumerate(methods):
        draw(ax, (m, best[m], c, r), METHOD_COLORS[i % 4], METHOD_MARKERS[i % 4], f"{m}: {best[m]}")
    style_axis(ax, f"{c}, r = {r}")
    ax.set_xlabel("rozmiar [% liczb oryginału]")
axes[0][0].set_ylabel("PSNR [dB]")
axes[0][0].legend(frameon=False, fontsize=8)
fig.tight_layout()
out = path.replace(".csv", "_best.png")
fig.savefig(out, dpi=150, bbox_inches="tight")
print(out)
