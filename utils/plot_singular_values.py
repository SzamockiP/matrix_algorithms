import csv
import sys

import matplotlib.pyplot as plt

# wykres wartości osobliwych całych kanałów (H, S, V albo R, G, B) z singular_values.csv (compression.Main 1)
path = sys.argv[1] if len(sys.argv) > 1 else "test_data/compression/hsv_2x2_random/singular_values.csv"
with open(path) as f:
    reader = csv.DictReader(f)
    channels = [c for c in reader.fieldnames if c != "k"]
    rows = list(reader)

k = [int(r["k"]) for r in rows]
for ch in channels:
    plt.semilogy(k, [max(float(r[ch]), 1e-12) for r in rows], label=ch)
plt.xlabel("k")
plt.ylabel("σ_k")
plt.legend()
plt.grid(True, which="both", alpha=0.3)
out = path.replace(".csv", ".png")
plt.savefig(out, dpi=150)
print(out)
