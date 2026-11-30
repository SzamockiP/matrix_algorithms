import csv
import sys

import matplotlib.pyplot as plt

# wykres wartości osobliwych całych kanałów H, S, V (CSV z compression.Main 1)
path = sys.argv[1] if len(sys.argv) > 1 else "test_data/compression/singular_values.csv"
with open(path) as f:
    rows = list(csv.DictReader(f))

k = [int(r["k"]) for r in rows]
for ch in ("H", "S", "V"):
    plt.semilogy(k, [max(float(r[ch]), 1e-12) for r in rows], label=ch)
plt.xlabel("k")
plt.ylabel("σ_k")
plt.legend()
plt.grid(True, which="both", alpha=0.3)
out = path.replace(".csv", ".png")
plt.savefig(out, dpi=150)
print(out)
