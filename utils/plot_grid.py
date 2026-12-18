import csv
import math
import sys
from collections import defaultdict

import matplotlib.pyplot as plt
from matplotlib.ticker import FixedLocator, FuncFormatter, NullFormatter

# Czas H*x i H*H od rozmiaru N = 2^(3k) z dopasowaniem alfa * N^beta (compression.GridMain 1).
# Dopasowanie: najmniejsze kwadraty na logarytmach, punkty k = 2, 3, 4 (jak w poleceniu).
# k = 5 to punkt kontrolny: pusty znacznik, nie wchodzi do dopasowania na wykresie.
path = sys.argv[1] if len(sys.argv) > 1 else "test_data/grid/results.csv"
SHOWN = [("1", "#2a78d6", "o"), ("4", "#eb6834", "s"), ("16", "#1baf7a", "^")]


def fit(points):
    lx = [math.log(n) for n, _ in points]
    ly = [math.log(t) for _, t in points]
    mx, my = sum(lx) / len(lx), sum(ly) / len(ly)
    beta = sum((x - mx) * (y - my) for x, y in zip(lx, ly)) / sum((x - mx) ** 2 for x in lx)
    return math.exp(my - beta * mx), beta


rows = [r for r in csv.DictReader(open(path, encoding="utf-8")) if r["mem"] == "0"]  # wykresy: wersja z wykładu
series = defaultdict(list)  # (r, delta, kolumna) -> [(N, wartość)]
for r in rows:
    for col in ("vec_ns", "sq_ns", "sq_muls", "numbers", "dense_vec_ns", "dense_sq_ns", "sq_numbers"):
        if r[col]:
            series[(r["r"], float(r["delta"]), col)].append((int(r["n"]), float(r[col])))

print("beta (alfa) dla k = 2..4 | k = 2..max | ostatni krok")
for (r, d, col), pts in sorted(series.items(), key=lambda kv: (kv[0][2], kv[0][1], int(kv[0][0]))):
    a, b = fit(pts[:3])
    step = math.log(pts[-1][1] / pts[-2][1]) / math.log(pts[-1][0] / pts[-2][0])
    print(f"{col:13} r={r:>2} delta={d:<8g} {b:.3f} ({a:.3g}) | {fit(pts)[1]:.3f} | {step:.3f}")

for col, dense, ylabel, name in [("vec_ns", "dense_vec_ns", "czas H·x [ms]", "czas_wektor"),
                                 ("sq_ns", "dense_sq_ns", "czas H·H [ms]", "czas_kwadrat")]:
    fig, ax = plt.subplots(figsize=(7.2, 4.8))
    every = []
    for r, color, marker in SHOWN:
        pts = [(n, t / 1e6) for n, t in series[(r, 1e-6, col)]]
        every += [n for n, _ in pts]
        a, b = fit(pts[:3])
        ax.plot([p[0] for p in pts[:3]], [p[1] for p in pts[:3]], marker, color=color, markersize=7,
                label=f"r = {r}: ${a:.2g}".replace("e-0", r"\cdot 10^{-").replace("e-", r"\cdot 10^{-")
                      + (r"}" if "e-" in f"{a:.2g}" else "") + rf"\cdot N^{{{b:.2f}}}$")
        ax.plot([p[0] for p in pts[3:]], [p[1] for p in pts[3:]], marker, color=color, markersize=7, markerfacecolor="white")
        xs = [pts[0][0], pts[-1][0]]
        ax.plot(xs, [a * x ** b for x in xs], color=color, linewidth=1.5)
    pts = [(n, t / 1e6) for n, t in series[("1", 1e-6, dense)]]
    ax.plot([p[0] for p in pts], [p[1] for p in pts], color="#8a8984", linestyle="--", marker="D", markersize=5,
            linewidth=1.2, label="macierz gęsta")
    ax.set_xscale("log")
    ax.set_yscale("log")
    ax.xaxis.set_major_locator(FixedLocator(sorted(set(every))))
    ax.xaxis.set_major_formatter(FuncFormatter(lambda x, _: f"{x:.0f}\n(k = {round(math.log2(x) / 3)})"))
    ax.xaxis.set_minor_formatter(NullFormatter())
    ax.set_xlabel("rozmiar macierzy $N = 2^{3k}$")
    ax.set_ylabel(ylabel)
    ax.grid(True, color="#e4e3df", linewidth=0.6)
    for side in ("top", "right"):
        ax.spines[side].set_visible(False)
    ax.legend(frameon=False)
    fig.tight_layout()
    out = path.rsplit("/", 1)[0] + f"/{name}.png"
    fig.savefig(out, dpi=200)
    print(out)
